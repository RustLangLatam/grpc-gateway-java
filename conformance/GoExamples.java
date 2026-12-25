import com.google.api.AnnotationsProto;
import com.google.api.HttpRule;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.ExtensionRegistry;
import com.google.protobuf.util.JsonFormat;
import com.sun.net.httpserver.HttpServer;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.github.rustlanglatam.grpcgateway.JdkHttpHandler;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Exercises, over real HTTP, every binding of the Go grpc-gateway example services that Go's own
 * integration suite does not cover (Go has no server for them). An echo server built from the
 * descriptors answers every method: the request itself when the response has the same type,
 * otherwise a response with the request's same-named fields. Arg: the examples descriptor set.
 */
public class GoExamples {
  static final String PKG = "grpc.gateway.examples.internal.proto.examplepb.";
  /** Services covered by Go's integration suite (run.sh); everything else in the set is checked here. */
  static final Set<String> COVERED_BY_GO_SUITE = Set.of(PKG + "EchoService", PKG + "UnannotatedEchoService",
      PKG + "StreamService", PKG + "ABitOfEverythingService", PKG + "FlowCombination", PKG + "ExcessBodyService",
      PKG + "NonStandardService", PKG + "ResponseBodyService");
  static final Pattern VARIABLE = Pattern.compile("\\{([^}=]+)(=([^}]*))?}");
  static final HttpClient HTTP = HttpClient.newHttpClient();

  static JsonFormat.TypeRegistry types;
  static int checks;
  static final List<String> failures = new ArrayList<>();

  public static void main(String[] args) throws Exception {
    byte[] set = Files.readAllBytes(Path.of(args[0]));
    List<ServiceDescriptor> services = load(set);
    Server server = echoServer(services).build().start();
    ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", server.getPort()).usePlaintext().build();
    int bindings = 0;
    int checked = 0;
    for (ServiceDescriptor service : services) {
      if (COVERED_BY_GO_SUITE.contains(service.getFullName())) {
        continue;
      }
      checked++;
      // One gateway per service: FooService and Foo2Service bind the same path, as two Go muxes would.
      GrpcGateway gateway = GrpcGateway.builder().channel(channel).addDescriptorSet(new ByteArrayInputStream(set))
          .serviceFilter(service.getFullName()::equals)
          .unboundMethods(service.getName().equals("GenerateUnboundMethodsEchoService")).build();
      HttpServer http = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
      http.createContext("/", new JdkHttpHandler(gateway));
      http.start();
      String base = "http://localhost:" + http.getAddress().getPort();
      try {
        boolean unbound = service.getName().equals("GenerateUnboundMethodsEchoService");
        for (MethodDescriptor m : service.getMethods()) {
          // Bodies of wrapper types are not objects: WrappersService has value-level checks below.
          if (m.getInputType().getFullName().startsWith("google.protobuf.")) {
            continue;
          }
          for (HttpRule rule : rules(m, unbound)) {
            bindings++;
            checkBinding(base, m, rule);
          }
        }
        specificChecks(base, service.getName());
      } finally {
        http.stop(0);
      }
    }
    channel.shutdownNow();
    server.shutdownNow();
    System.out.printf("go examples: %d bindings of %d services, %d checks, %d failures%n", bindings, checked,
        checks, failures.size());
    failures.forEach(f -> System.out.println("  FAIL " + f));
    System.exit(failures.isEmpty() ? 0 : 1);
  }

  // ------------------------------------------------------------------ generic binding check

  /** Sends a request built from the binding's template and checks status and echoed path values. */
  static void checkBinding(String base, MethodDescriptor m, HttpRule rule) throws Exception {
    String verb = rule.getPatternCase() == HttpRule.PatternCase.CUSTOM ? rule.getCustom().getKind()
        : rule.getPatternCase() == HttpRule.PatternCase.PATTERN_NOT_SET ? "POST" : rule.getPatternCase().name();
    String template = switch (rule.getPatternCase()) {
      case GET -> rule.getGet();
      case POST -> rule.getPost();
      case PUT -> rule.getPut();
      case PATCH -> rule.getPatch();
      case DELETE -> rule.getDelete();
      case CUSTOM -> rule.getCustom().getPath();
      default -> "/" + m.getService().getFullName() + "/" + m.getName();
    };
    Map<String, String> sent = new LinkedHashMap<>();
    Matcher v = VARIABLE.matcher(template);
    StringBuilder path = new StringBuilder();
    while (v.find()) {
      String value = sample(m.getInputType(), v.group(1), v.group(3));
      sent.put(v.group(1), value);
      v.appendReplacement(path, Matcher.quoteReplacement(value));
    }
    v.appendTail(path);
    boolean hasBody = !rule.getBody().isEmpty() || rule.getPatternCase() == HttpRule.PatternCase.PATTERN_NOT_SET;
    String where = m.getFullName() + " " + verb + " " + template;
    Descriptor bodyType = rule.getBody().isEmpty() || rule.getBody().equals("*") ? m.getInputType()
        : m.getInputType().findFieldByName(rule.getBody()).getMessageType();
    HttpResponse<String> r = send(base, verb, path.toString(), hasBody ? minimal(bodyType).toString() : null);
    expect(where + " -> 200", r.statusCode() == 200, r);
    if (r.statusCode() != 200 || m.isServerStreaming() || !m.getOutputType().equals(m.getInputType())
        || !rule.getResponseBody().isEmpty()) {
      return;
    }
    JsonObject echoed = JsonParser.parseString(r.body()).getAsJsonObject();
    for (Map.Entry<String, String> e : sent.entrySet()) {
      JsonElement got = at(echoed, m.getInputType(), e.getKey());
      expect(where + " echoes " + e.getKey(), got != null && got.getAsString().equals(e.getValue()), r);
    }
  }

  /** A JSON object with every proto2 {@code required} field set, recursively. */
  static JsonObject minimal(Descriptor type) {
    JsonObject o = new JsonObject();
    for (FieldDescriptor f : type.getFields()) {
      if (!f.isRequired()) {
        continue;
      }
      if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
        o.add(f.getJsonName(), minimal(f.getMessageType()));
      } else {
        o.addProperty(f.getJsonName(), sample(type, f.getName(), null));
      }
    }
    return o;
  }

  /** A path value for a field: enum names, numbers and booleans by type, segments for '**'. */
  static String sample(Descriptor type, String fieldPath, String pattern) {
    FieldDescriptor f = null;
    Descriptor current = type;
    for (String name : fieldPath.split("\\.")) {
      f = current.findFieldByName(name);
      current = f.getJavaType() == FieldDescriptor.JavaType.MESSAGE ? f.getMessageType() : null;
    }
    if (current != null && current.getFullName().startsWith("google.protobuf.") && current.findFieldByName("value") != null) {
      f = current.findFieldByName("value"); // wrapper types bind like the value they wrap
    }
    return switch (f.getJavaType()) {
      case BYTE_STRING -> "aGk=";
      case ENUM -> f.getEnumType().getValues().get(f.getEnumType().getValues().size() - 1).getName();
      case INT, LONG -> "7";
      case FLOAT, DOUBLE -> "1.5";
      case BOOLEAN -> "true";
      default -> pattern != null && pattern.contains("/") ? pattern.replace("**", "a/b").replace("*", "x") : "x1";
    };
  }

  static JsonElement at(JsonObject root, Descriptor type, String fieldPath) {
    JsonElement node = root;
    Descriptor current = type;
    for (String name : fieldPath.split("\\.")) {
      FieldDescriptor f = current.findFieldByName(name);
      if (node == null || !node.isJsonObject()) {
        return null;
      }
      node = node.getAsJsonObject().get(f.getJsonName());
      current = f.getJavaType() == FieldDescriptor.JavaType.MESSAGE ? f.getMessageType() : null;
    }
    return node;
  }

  // ----------------------------------------------------------------- value-level checks

  static void specificChecks(String base, String service) throws Exception {
    switch (service) {
      case "WrappersService" -> {
        String all = "{\"stringValue\":\"s\",\"int32Value\":-1,\"int64Value\":\"-2\",\"floatValue\":1.5,"
            + "\"doubleValue\":2.5,\"boolValue\":true,\"uint32Value\":3,\"uint64Value\":\"4\",\"bytesValue\":\"aGk=\"}";
        sameJson("wrappers echo every type", send(base, "POST", "/v1/example/wrappers", all), all);
        // As Go's protojson EmitUnpopulated: unset message fields, wrappers included, print as null.
        sameJson("wrappers left empty print as null", send(base, "POST", "/v1/example/wrappers", "{}"),
            "{\"stringValue\":null,\"int32Value\":null,\"int64Value\":null,\"floatValue\":null,\"doubleValue\":null,\"boolValue\":null,\"uint32Value\":null,\"uint64Value\":null,\"bytesValue\":null}");
        sameJson("StringValue body", send(base, "POST", "/v1/testString", "\"foo\""), "\"foo\"");
        sameJson("Int32Value body", send(base, "POST", "/v1/testInt32", "-5"), "-5");
        sameJson("Int64Value as string", send(base, "POST", "/v1/testInt64", "\"9007199254740993\""),
            "\"9007199254740993\"");
        sameJson("Int64Value as number", send(base, "POST", "/v1/testInt64", "5"), "\"5\"");
        sameJson("FloatValue body", send(base, "POST", "/v1/testFloat", "1.5"), "1.5");
        sameJson("DoubleValue body", send(base, "POST", "/v1/testDouble", "2.25"), "2.25");
        sameJson("BoolValue body", send(base, "POST", "/v1/testBool", "true"), "true");
        sameJson("UInt32Value body", send(base, "POST", "/v1/testUint32", "4294967295"), "4294967295");
        sameJson("UInt64Value body", send(base, "POST", "/v1/testUint64", "\"18446744073709551615\""),
            "\"18446744073709551615\"");
        sameJson("BytesValue body", send(base, "POST", "/v1/testBytes", "\"aGk=\""), "\"aGk=\"");
        sameJson("Empty body", send(base, "POST", "/v1/testEmpty", "{}"), "{}");
        HttpResponse<String> bad = send(base, "POST", "/v1/testInt32", "\"x\"");
        expect("Int32Value rejects a non-number -> 400", bad.statusCode() == 400, bad);
      }
      case "OpaqueEcommerceService" -> {
        HttpResponse<String> update = send(base, "PATCH", "/v1/products/p1",
            "{\"name\":\"Lamp\",\"basePrice\":{\"amount\":9.5,\"currencyCode\":\"EUR\"}}");
        JsonObject product = json(update).getAsJsonObject("product");
        expect("opaque PATCH binds product.product_id", "p1".equals(str(product, "productId")), update);
        expect("opaque PATCH merges the body", "Lamp".equals(str(product, "name")), update);
        HttpResponse<String> field = send(base, "POST", "/v1/productsField", "{\"productId\":\"p2\"}");
        expect("opaque body field", "p2".equals(str(json(field).getAsJsonObject("product"), "productId")), field);
        sameJson("opaque custom verb, body field of a foreign proto2 message",
            send(base, "POST", "/v1/notes:echo", "{\"value\":\"hi\"}"), "{\"note\":{\"value\":\"hi\"}}");
        HttpResponse<String> missing = send(base, "POST", "/v1/notes:echo", "{}");
        expect("missing proto2 required field -> 400 like Go", missing.statusCode() == 400, missing);
        HttpResponse<String> search = send(base, "GET",
            "/v1/products/search?query=lamp&min_price.amount=1&min_price.currency_code=EUR", null);
        expect("opaque server stream", search.statusCode() == 200 && search.body().startsWith("{\"result\":"), search);
        HttpResponse<String> orders = send(base, "POST", "/v1/orders/process",
            "{\"order\":{\"orderId\":\"o1\"}}\n{\"order\":{\"orderId\":\"o2\"}}");
        expect("opaque client stream", orders.statusCode() == 200, orders);
        HttpResponse<String> activity = send(base, "POST", "/v1/customer/activity",
            "{\"customerId\":\"c1\"} {\"customerId\":\"c2\"}");
        expect("opaque bidi stream gets one line per message",
            activity.statusCode() == 200 && activity.body().lines().count() == 2, activity);
      }
      case "Greeter" -> {
        String[][] cases = {
            {"strval", "s", "strVal", "\"s\""}, {"floatval", "1.5", "floatVal", "1.5"},
            {"doubleval", "2.5", "doubleVal", "2.5"}, {"boolval", "true", "boolVal", "true"},
            {"bytesval", "aGk=", "bytesVal", "\"aGk=\""}, {"bytesval", "aGk", "bytesVal", "\"aGk=\""},
            {"int32val", "-3", "int32Val", "-3"}, {"uint32val", "3", "uint32Val", "3"},
            {"int64val", "-4", "int64Val", "\"-4\""}, {"uint64val", "4", "uint64Val", "\"4\""}};
        for (String[] c : cases) {
          HttpResponse<String> r = send(base, "GET", "/say/" + c[0] + "/" + c[1], null);
          JsonElement got = r.statusCode() == 200
              ? JsonParser.parseString(str(json(r), "message")).getAsJsonObject().get(c[2]) : null;
          expect("helloworld wrapper path variable " + c[2] + "=" + c[1],
              got != null && got.equals(JsonParser.parseString(c[3])), r);
        }
        HttpResponse<String> invalid = send(base, "GET", "/say/int32val/x", null);
        expect("helloworld invalid wrapper value is 400", invalid.statusCode() == 400, invalid);
      }
      case "Camel_Case_service" -> {
        HttpResponse<String> r = send(base, "POST", "/v1/camel_case/books", "{\"title\":\"t\"}");
        expect("camel case body field echoed", "t".equals(str(json(r).getAsJsonObject("book"), "title")), r);
        HttpResponse<String> state = send(base, "GET", "/v1/camel_case/CAMEL_STATUS_PENDING", null);
        expect("enum path variable by name", "CAMEL_STATUS_PENDING".equals(str(json(state), "state")), state);
        HttpResponse<String> number = send(base, "GET", "/v1/camel_case/1", null);
        expect("enum path variable by number", "CAMEL_STATUS_AVAILABLE".equals(str(json(number), "state")), number);
        HttpResponse<String> unknown = send(base, "GET", "/v1/camel_case/NOPE", null);
        expect("unknown enum name in the path -> 400 like Go", unknown.statusCode() == 400, unknown);
      }
      case "GenerateUnboundMethodsEchoService" -> {
        String msg = "{\"id\":\"x\",\"num\":\"3\",\"duration\":\"1.500s\"}";
        sameJson("unbound method echo", send(base, "POST", "/" + PKG + service + "/Echo", msg), msg);
      }
      case "VisibilityRuleEchoService" -> {
        HttpResponse<String> r = send(base, "POST", "/v1/example/echo/i1", null);
        expect("visibility rule path id echoed", "i1".equals(str(json(r), "id")), r);
        HttpResponse<String> q = send(base, "GET", "/v1/example/echo_internal?id=q1&internal_field=secret", null);
        expect("visibility restrictions do not hide fields at runtime",
            "secret".equals(str(json(q), "internalField")), q);
      }
      case "EnumWithSingleValueService" -> {
        HttpResponse<String> r = send(base, "POST", "/v1/example/enum-with-single-value/echo",
            "{\"value\":\"ENUM_WITH_SINGLE_VALUE_UNSPECIFIED\"}");
        expect("single-value enum accepted", r.statusCode() == 200, r);
      }
      case "LoginService" -> {
        HttpResponse<String> r = send(base, "POST", "/v1/example/login", "{\"username\":\"u\",\"password\":\"p\"}");
        sameJson("login reply prints unpopulated fields", r, "{\"message\":\"\",\"access\":false}");
      }
      default -> { }
    }
  }

  static void sameJson(String what, HttpResponse<String> r, String expected) {
    boolean same = r.statusCode() == 200 && JsonParser.parseString(r.body()).equals(JsonParser.parseString(expected));
    expect(what + " = " + expected, same, r);
  }

  static void expect(String what, boolean ok, HttpResponse<String> r) {
    checks++;
    if (!ok) {
      failures.add(what + "  (got " + r.statusCode() + " " + r.body() + ")");
    }
  }

  static JsonObject json(HttpResponse<String> r) {
    try {
      JsonElement e = JsonParser.parseString(r.body());
      return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
    } catch (RuntimeException notJson) {
      return new JsonObject();
    }
  }

  static String str(JsonObject o, String key) {
    return o != null && o.has(key) ? o.get(key).getAsString() : null;
  }

  static HttpResponse<String> send(String base, String method, String path, String body) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
    b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  // ------------------------------------------------------------- descriptors and echo server

  static List<HttpRule> rules(MethodDescriptor m, boolean unbound) {
    List<HttpRule> out = new ArrayList<>();
    if (!m.getOptions().hasExtension(AnnotationsProto.http)) {
      if (unbound) {
        out.add(HttpRule.getDefaultInstance()); // POST /pkg.Service/Method with body "*"
      }
      return out;
    }
    HttpRule rule = m.getOptions().getExtension(AnnotationsProto.http);
    out.add(rule);
    out.addAll(rule.getAdditionalBindingsList());
    return out;
  }

  static List<ServiceDescriptor> load(byte[] set) throws Exception {
    ExtensionRegistry extensions = ExtensionRegistry.newInstance();
    AnnotationsProto.registerAllExtensions(extensions);
    Map<String, FileDescriptor> built = new HashMap<>();
    List<ServiceDescriptor> services = new ArrayList<>();
    JsonFormat.TypeRegistry.Builder registry = JsonFormat.TypeRegistry.newBuilder();
    for (FileDescriptorProto proto : FileDescriptorSet.parseFrom(set, extensions).getFileList()) {
      FileDescriptor[] deps = proto.getDependencyList().stream().map(built::get).toArray(FileDescriptor[]::new);
      FileDescriptor file = FileDescriptor.buildFrom(proto, deps);
      built.put(proto.getName(), file);
      registry.add(file.getMessageTypes());
      if (proto.getName().contains("examples/internal/")) {
        services.addAll(file.getServices());
      }
    }
    types = registry.build();
    return services;
  }

  static ServerBuilder<?> echoServer(List<ServiceDescriptor> services) {
    ServerBuilder<?> builder = ServerBuilder.forPort(0);
    for (ServiceDescriptor s : services) {
      ServerServiceDefinition.Builder def = ServerServiceDefinition.builder(s.getFullName());
      for (MethodDescriptor m : s.getMethods()) {
        Descriptor out = m.getOutputType();
        var method = io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
            .setType(m.isClientStreaming() && m.isServerStreaming() ? io.grpc.MethodDescriptor.MethodType.BIDI_STREAMING
                : m.isClientStreaming() ? io.grpc.MethodDescriptor.MethodType.CLIENT_STREAMING
                : m.isServerStreaming() ? io.grpc.MethodDescriptor.MethodType.SERVER_STREAMING
                : io.grpc.MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(s.getFullName() + "/" + m.getName())
            .setRequestMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(m.getInputType())))
            .setResponseMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(out)))
            .build();
        if (m.isClientStreaming()) {
          def.addMethod(method, m.isServerStreaming()
              ? ServerCalls.asyncBidiStreamingCall(o -> relay(o, out, true))
              : ServerCalls.asyncClientStreamingCall(o -> relay(o, out, false)));
        } else if (m.isServerStreaming()) {
          def.addMethod(method, ServerCalls.asyncServerStreamingCall((req, o) -> {
            o.onNext(convert(req, out));
            o.onNext(convert(req, out));
            o.onCompleted();
          }));
        } else {
          def.addMethod(method, ServerCalls.asyncUnaryCall((req, o) -> {
            o.onNext(convert(req, out));
            o.onCompleted();
          }));
        }
      }
      builder.addService(def.build());
    }
    return builder;
  }

  /** Echoes each message (bidi) or answers the last one when the client half-closes. */
  static StreamObserver<DynamicMessage> relay(StreamObserver<DynamicMessage> o, Descriptor out, boolean each) {
    return new StreamObserver<>() {
      DynamicMessage last = DynamicMessage.getDefaultInstance(out);

      @Override
      public void onNext(DynamicMessage m) {
        last = convert(m, out);
        if (each) {
          o.onNext(last);
        }
      }

      @Override
      public void onError(Throwable t) {
        // the client went away; nothing to release
      }

      @Override
      public void onCompleted() {
        if (!each) {
          o.onNext(last);
        }
        o.onCompleted();
      }
    };
  }

  static DynamicMessage convert(DynamicMessage in, Descriptor out) {
    if (in.getDescriptorForType().equals(out)) {
      return in;
    }
    try {
      DynamicMessage.Builder b = DynamicMessage.newBuilder(out);
      if (out.getFullName().equals("grpc.gateway.examples.internal.helloworld.HelloReply")) {
        // Greeter replies with a string: put the request it received there, so the HTTP side can check it.
        return b.setField(out.findFieldByName("message"),
            JsonFormat.printer().usingTypeRegistry(types).omittingInsignificantWhitespace().print(in)).build();
      }
      JsonFormat.parser().ignoringUnknownFields().usingTypeRegistry(types)
          .merge(JsonFormat.printer().usingTypeRegistry(types).print(in), b);
      return b.build();
    } catch (Exception e) {
      return DynamicMessage.getDefaultInstance(out);
    }
  }
}
