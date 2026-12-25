package io.github.rustlanglatam.grpcgateway;

import com.google.api.HttpRule;
import com.google.gson.JsonParseException;
import com.google.gson.JsonStreamParser;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.TypeRegistry;
import com.google.protobuf.util.JsonFormat;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.protobuf.ProtoServiceDescriptorSupplier;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PushbackReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * HTTP/JSON to gRPC reverse proxy driven by {@code google.api.http} annotations read from the
 * service descriptors at runtime. Framework-neutral: adapters call {@link #handle(GatewayExchange)}.
 * Instances are immutable and thread-safe.
 */
public final class GrpcGateway {

  private static final System.Logger LOG = System.getLogger(GrpcGateway.class.getName());
  private static final String FORM = "application/x-www-form-urlencoded";
  private static final byte[] STREAM_DELIMITER = {'\n'};
  private static final Metadata.Key<String> X_HTTP_CODE = Metadata.Key.of("x-http-code", Metadata.ASCII_STRING_MARSHALLER);

  private final List<Route> routes;
  private final Transcoder transcoder;
  private final Function<String, Optional<String>> headerMapper;
  private final long maxRequestBytes;
  private final Duration defaultTimeout;
  private final Duration maxTimeout;

  private GrpcGateway(Builder builder, List<Route> routes, Transcoder transcoder) {
    this.routes = List.copyOf(routes);
    this.transcoder = transcoder;
    this.headerMapper = builder.headerMapper;
    this.maxRequestBytes = builder.maxRequestBytes;
    this.defaultTimeout = builder.defaultTimeout;
    this.maxTimeout = builder.maxTimeout;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Registered bindings as {@code "METHOD /template"}, in match order. */
  public List<String> bindings() {
    return routes.stream().map(r -> r.httpMethod() + " " + r.template()).toList();
  }

  /**
   * Handles the exchange if its path matches a binding.
   *
   * @return {@code false} if no binding matches the path (nothing was written), so the caller may
   *     fall through to other handlers or call {@link #sendNotFound(GatewayExchange)}
   */
  public boolean handle(GatewayExchange exchange) {
    // Go's path-length fallback: a form POST may stand in for a GET whose query string is too long.
    String contentType = exchange.header("content-type");
    boolean formFallback = exchange.method().equals("POST") && contentType != null
        && contentType.toLowerCase(Locale.ROOT).startsWith(FORM);
    String override = exchange.header("x-http-method-override");
    String method = formFallback && override != null ? override.toUpperCase(Locale.ROOT) : exchange.method();
    Route fallback = null;
    Map<String, String> fallbackVariables = null;
    Set<String> allowed = new LinkedHashSet<>();
    boolean malformedPath = false;
    for (Route route : routes) {
      Optional<Map<String, String>> variables;
      try {
        variables = route.template().match(exchange.rawPath());
      } catch (IllegalArgumentException e) {
        malformedPath = true;
        continue;
      }
      if (variables.isEmpty()) {
        continue;
      }
      if (route.httpMethod().equals(method)) {
        invoke(route, variables.get(), exchange, override != null && formFallback ? formQuery(exchange) : exchange.rawQuery());
        return true;
      }
      if (formFallback && fallback == null && route.httpMethod().equals("GET")) {
        fallback = route;
        fallbackVariables = variables.get();
      }
      allowed.add(route.httpMethod());
    }
    if (fallback != null) {
      invoke(fallback, fallbackVariables, exchange, formQuery(exchange));
      return true;
    }
    if (!allowed.isEmpty()) {
      // Same as Go: Unimplemented (501); Allow lists the methods the path does support.
      exchange.setHeader("Allow", String.join(", ", allowed));
      sendError(exchange, new GatewayException(Status.UNIMPLEMENTED.withDescription("Method Not Allowed")));
      return true;
    }
    if (malformedPath) {
      sendError(exchange, GatewayException.invalidArgument("malformed path", null));
      return true;
    }
    return false;
  }

  /** URL query plus the form-encoded body, for the form POST fallback. */
  private String formQuery(GatewayExchange exchange) {
    String form;
    try {
      // Not closed: the body stays open (and now empty) for the request transcoding that follows.
      form = new String(new LimitedInputStream(exchange.requestBody(), maxRequestBytes).readAllBytes(),
          StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw GatewayException.invalidArgument("failed to read form body", e);
    }
    String query = exchange.rawQuery();
    return query == null || query.isEmpty() ? form : form.isEmpty() ? query : query + "&" + form;
  }

  /** Writes a 404 response with a {@code google.rpc.Status} JSON body. */
  public void sendNotFound(GatewayExchange exchange) {
    sendError(exchange, new GatewayException(Status.NOT_FOUND.withDescription("Not Found")));
  }

  // ---------------------------------------------------------------- invocation

  private sealed interface CallEvent permits HeadersReceived, MessageReceived, CallClosed {}

  private record HeadersReceived(Metadata headers) implements CallEvent {}

  private record MessageReceived(DynamicMessage message) implements CallEvent {}

  private record CallClosed(Status status, Metadata trailers) implements CallEvent {}

  /** Queues call events so the request thread consumes them in order. */
  private static final class QueueingListener extends ClientCall.Listener<DynamicMessage> {
    private final BlockingQueue<CallEvent> events = new LinkedBlockingQueue<>();
    private boolean closed;

    @Override
    public void onHeaders(Metadata headers) {
      events.add(new HeadersReceived(headers));
    }

    @Override
    public void onMessage(DynamicMessage message) {
      events.add(new MessageReceived(message));
    }

    @Override
    public void onClose(Status status, Metadata trailers) {
      events.add(new CallClosed(status, trailers));
    }

    // ponytail: blocking take(); a client that disconnects while upstream is idle is only noticed
    // on the next write or when the deadline fires, so configure maxTimeout for public endpoints.
    CallEvent next() {
      try {
        CallEvent event = events.take();
        closed |= event instanceof CallClosed;
        return event;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new GatewayException(Status.CANCELLED.withDescription("request interrupted"));
      }
    }

    boolean isClosed() {
      return closed;
    }
  }

  private void invoke(Route route, Map<String, String> variables, GatewayExchange exchange, String rawQuery) {
    ClientCall<DynamicMessage, DynamicMessage> call = null;
    QueueingListener listener = new QueueingListener();
    try {
      Metadata metadata = HeaderMapping.toMetadata(exchange, headerMapper);
      call = route.channel().newCall(route.grpcMethod(), callOptions(exchange));
      ClientCall<DynamicMessage, DynamicMessage> started = call;
      exchange.onClientDisconnect(() -> started.cancel("HTTP client disconnected", null));
      call.start(listener, metadata);
      call.request(1);
      sendRequest(route, variables, exchange, call, rawQuery);
      call.halfClose();
      if (route.method().isServerStreaming()) {
        writeStream(route, exchange, call, listener);
      } else {
        writeUnary(route, exchange, listener);
      }
    } catch (GatewayException e) {
      sendError(exchange, e);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.ERROR, "gateway failure on " + route.method().getFullName(), e);
      sendError(exchange, new GatewayException(Status.INTERNAL.withDescription("internal gateway error")));
    } finally {
      if (call != null && !listener.isClosed()) {
        call.cancel("gateway aborted the call", null);
      }
    }
  }

  private CallOptions callOptions(GatewayExchange exchange) {
    String header = exchange.header("grpc-timeout");
    Long nanos = header != null ? Long.valueOf(HeaderMapping.parseTimeoutNanos(header))
        : defaultTimeout != null ? Long.valueOf(defaultTimeout.toNanos()) : null;
    if (maxTimeout != null && (nanos == null || nanos > maxTimeout.toNanos())) {
      nanos = maxTimeout.toNanos();
    }
    return nanos == null ? CallOptions.DEFAULT : CallOptions.DEFAULT.withDeadlineAfter(nanos, TimeUnit.NANOSECONDS);
  }

  private void sendRequest(Route route, Map<String, String> variables, GatewayExchange exchange,
      ClientCall<DynamicMessage, DynamicMessage> call, String rawQuery) {
    String contentType = exchange.header("content-type");
    try (InputStream in = new LimitedInputStream(exchange.requestBody(), maxRequestBytes)) {
      if (!route.method().isClientStreaming()) {
        call.sendMessage(transcoder.toRequestMessage(route, in.readAllBytes(), contentType, variables, rawQuery));
        return;
      }
      // ponytail: maxRequestBytes caps the whole stream; per-message limits if long uploads are needed.
      Descriptor type = route.method().getInputType();
      PushbackReader reader = new PushbackReader(new InputStreamReader(in, StandardCharsets.UTF_8));
      int first;
      do {
        first = reader.read();
      } while (first != -1 && Character.isWhitespace(first));
      if (first == -1) {
        return; // empty body: a stream of zero messages
      }
      reader.unread(first);
      JsonStreamParser parser = new JsonStreamParser(reader);
      while (parser.hasNext()) {
        call.sendMessage(transcoder.toStreamMessage(type, parser.next()));
      }
    } catch (JsonParseException e) {
      if (e.getCause() instanceof GatewayException cause) {
        throw cause;
      }
      throw GatewayException.invalidArgument("invalid JSON stream: " + e.getMessage(), e);
    } catch (IOException e) {
      throw GatewayException.invalidArgument("failed to read request body", e);
    }
  }

  private void writeUnary(Route route, GatewayExchange exchange, QueueingListener listener) {
    Metadata headers = null;
    DynamicMessage response = null;
    while (true) {
      CallEvent event = listener.next();
      if (event instanceof HeadersReceived received) {
        headers = received.headers();
      } else if (event instanceof MessageReceived received) {
        response = received.message();
      } else if (event instanceof CallClosed closed) {
        if (!closed.status().isOk()) {
          writeError(exchange, closed.status(), headers, closed.trailers());
        } else if (response == null) {
          writeError(exchange, Status.INTERNAL.withDescription("upstream returned no response"), headers, closed.trailers());
        } else {
          Transcoder.Encoded body = transcoder.encodeResponse(route, response, Transcoder.prefersProtobuf(exchange.header("accept")));
          exchange.setStatus(statusOverride(headers, body.bytes().length > 0));
          writeMetadata(exchange, headers, closed.trailers());
          exchange.setHeader("Content-Type", body.contentType());
          write(exchange, body.bytes());
        }
        return;
      }
    }
  }

  private void writeStream(Route route, GatewayExchange exchange, ClientCall<DynamicMessage, DynamicMessage> call,
      QueueingListener listener) {
    Metadata headers = null;
    OutputStream out = null;
    boolean json = true;
    while (true) {
      CallEvent event = listener.next();
      if (event instanceof HeadersReceived received) {
        headers = received.headers();
      } else if (event instanceof MessageReceived received) {
        Transcoder.Encoded chunk = transcoder.encodeResponse(route, received.message(), false);
        try {
          if (out == null) {
            json = chunk.contentType().equals(Transcoder.JSON);
            exchange.setStatus(statusOverride(headers, true));
            writeMetadata(exchange, headers, null);
            exchange.setHeader("Content-Type", chunk.contentType());
            out = exchange.responseBody();
          }
          out.write(json ? transcoder.encodeStreamResult(chunk) : chunk.bytes());
          if (!json) {
            out.write(STREAM_DELIMITER); // Go writes the delimiter after HttpBody chunks too
          }
          out.flush();
        } catch (IOException clientGone) {
          call.cancel("HTTP client disconnected", clientGone);
          return;
        }
        call.request(1);
      } else if (event instanceof CallClosed closed) {
        if (out == null && closed.status().isOk()) {
          exchange.setStatus(statusOverride(headers, false));
          writeMetadata(exchange, headers, closed.trailers());
          exchange.setHeader("Content-Type", Transcoder.JSON);
          write(exchange, new byte[0]);
        } else if (out == null) {
          writeError(exchange, closed.status(), headers, closed.trailers());
        } else if (!closed.status().isOk()) {
          // As in Go, HttpBody streams also end with an {"error": ...} chunk.
          try {
            out.write(transcoder.encodeStreamError(closed.status(), closed.trailers()));
            out.flush();
          } catch (IOException clientGone) {
            LOG.log(System.Logger.Level.DEBUG, "client disconnected before stream error was sent");
          }
        }
        return;
      }
    }
  }

  /**
   * Lets upstream services choose the HTTP status with an {@code x-http-code} header; only 2xx-5xx
   * codes that allow the response body are accepted.
   */
  private static int statusOverride(Metadata headers, boolean hasBody) {
    if (headers == null || !headers.containsKey(X_HTTP_CODE)) {
      return 200;
    }
    String value = headers.get(X_HTTP_CODE);
    headers.removeAll(X_HTTP_CODE);
    try {
      int code = Integer.parseInt(value.trim());
      boolean bodyless = code == 204 || code == 304;
      return code >= 200 && code <= 599 && !(hasBody && bodyless) ? code : 200;
    } catch (NumberFormatException e) {
      return 200;
    }
  }

  private static void writeMetadata(GatewayExchange exchange, Metadata headers, Metadata trailers) {
    HeaderMapping.writeHeaders(exchange, headers, HeaderMapping.OUTGOING_HEADER_PREFIX);
    String te = exchange.header("te");
    if (te == null || !te.contains("trailers")) {
      return;
    }
    Map<String, String> out = HeaderMapping.toHeaders(trailers, HeaderMapping.OUTGOING_TRAILER_PREFIX);
    if (out.isEmpty()) {
      return;
    }
    if (exchange.setTrailers(out)) {
      exchange.setHeader("Trailer", String.join(", ", out.keySet()));
    } else {
      out.forEach(exchange::setHeader);
    }
  }

  private void sendError(GatewayExchange exchange, GatewayException e) {
    // The cause stays server-side; the client gets the gateway's own description.
    writeError(exchange, e.getStatus().withCause(null), e.getHttpStatus(), null, null);
  }

  private void writeError(GatewayExchange exchange, Status status, Metadata headers, Metadata trailers) {
    writeError(exchange, status, HttpStatusMapper.toHttpStatus(status.getCode()), headers, trailers);
  }

  private void writeError(GatewayExchange exchange, Status status, int httpStatus, Metadata headers, Metadata trailers) {
    exchange.setStatus(httpStatus);
    if (status.getCode() == Status.Code.UNAUTHENTICATED) {
      exchange.setHeader("WWW-Authenticate", headerValue(status.getDescription() == null ? "" : status.getDescription()));
    }
    writeMetadata(exchange, headers, trailers);
    exchange.setHeader("Content-Type", Transcoder.JSON);
    write(exchange, transcoder.encodeError(status, trailers).getBytes(StandardCharsets.UTF_8));
  }

  /**
   * A header value from upstream text (a status description is free Unicode, unlike metadata): control
   * characters, CR and LF included, are dropped, and characters outside Latin-1 become {@code ?}.
   */
  static String headerValue(String text) {
    StringBuilder out = new StringBuilder(text.length());
    text.codePoints().filter(c -> c >= 0x20 && c != 0x7f).forEach(c -> out.append(c > 0xff ? '?' : (char) c));
    return out.toString();
  }

  private static void write(GatewayExchange exchange, byte[] bytes) {
    try (OutputStream out = exchange.responseBody()) {
      out.write(bytes);
    } catch (IOException clientGone) {
      LOG.log(System.Logger.Level.DEBUG, "client disconnected before response was sent");
    }
  }

  /** Fails with 413 once more than {@code max} bytes are read ({@code max <= 0} disables the limit). */
  private static final class LimitedInputStream extends FilterInputStream {
    private final long max;
    private long count;

    LimitedInputStream(InputStream in, long max) {
      super(in);
      this.max = max;
    }

    @Override
    public int read() throws IOException {
      int b = super.read();
      if (b >= 0) {
        count(1);
      }
      return b;
    }

    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
      int n = super.read(buf, off, len);
      if (n > 0) {
        count(n);
      }
      return n;
    }

    private void count(int n) {
      count += n;
      if (max > 0 && count > max) {
        throw new GatewayException(Status.RESOURCE_EXHAUSTED.withDescription(
            "request body exceeds " + max + " bytes"), 413);
      }
    }
  }

  // ------------------------------------------------------------------- builder

  public static final class Builder {
    private record Registration(ServiceDescriptor service, Channel channel) {}

    private final List<Registration> services = new ArrayList<>();
    private final List<byte[]> descriptorSets = new ArrayList<>();
    private final Map<String, List<HttpRule>> externalRules = new LinkedHashMap<>();
    private Channel channel;
    private Predicate<String> serviceFilter = name -> true;
    private boolean unboundMethods;
    private Function<String, Optional<String>> headerMapper = HeaderMapping::toMetadataKey;
    private long maxRequestBytes = 4L * 1024 * 1024;
    private Duration defaultTimeout;
    private Duration maxTimeout;
    private JsonFormat.Printer printer =
        JsonFormat.printer().alwaysPrintFieldsWithNoPresence().omittingInsignificantWhitespace();
    private JsonFormat.Parser parser = JsonFormat.parser().ignoringUnknownFields();

    private Builder() {}

    /** Channel used for services registered without an explicit one. */
    public Builder channel(Channel channel) {
      this.channel = Objects.requireNonNull(channel, "channel");
      return this;
    }

    /** A generated gRPC service, e.g. {@code GreeterGrpc.getServiceDescriptor()}. */
    public Builder addService(io.grpc.ServiceDescriptor service) {
      return addService(service, null);
    }

    public Builder addService(io.grpc.ServiceDescriptor service, Channel channel) {
      if (!(service.getSchemaDescriptor() instanceof ProtoServiceDescriptorSupplier s)) {
        throw new IllegalArgumentException("service has no protobuf descriptor: " + service.getName());
      }
      return addService(s.getServiceDescriptor(), channel);
    }

    public Builder addService(ServiceDescriptor service) {
      return addService(service, null);
    }

    public Builder addService(ServiceDescriptor service, Channel channel) {
      services.add(new Registration(Objects.requireNonNull(service, "service"), channel));
      return this;
    }

    /**
     * Every service in a serialized {@code FileDescriptorSet}
     * ({@code protoc --include_imports --descriptor_set_out=...}); proxies services without Java stubs.
     */
    public Builder addDescriptorSet(InputStream descriptorSet) {
      try {
        descriptorSets.add(descriptorSet.readAllBytes());
      } catch (IOException e) {
        throw new UncheckedIOException("failed to read descriptor set", e);
      }
      return this;
    }

    /** Restricts exposed services by fully-qualified proto name. */
    /**
     * Adds HTTP rules from a service config ({@code google.api.Http}, the {@code http:} section of
     * a gRPC API configuration YAML), keyed by each rule's {@code selector}. They are bound in
     * addition to any {@code google.api.http} annotation on the method.
     */
    public Builder addHttpRules(com.google.api.Http http) {
      for (HttpRule rule : http.getRulesList()) {
        if (rule.getSelector().isEmpty()) {
          throw new IllegalArgumentException("http rule without selector: " + rule);
        }
        externalRules.computeIfAbsent(rule.getSelector(), k -> new ArrayList<>()).add(rule);
      }
      return this;
    }

    public Builder serviceFilter(Predicate<String> filter) {
      this.serviceFilter = Objects.requireNonNull(filter, "filter");
      return this;
    }

    /** Also expose methods without annotations as {@code POST /pkg.Service/Method} (body "*"). */
    public Builder unboundMethods(boolean enabled) {
      this.unboundMethods = enabled;
      return this;
    }

    /**
     * Replaces the request header mapping (default {@link HeaderMapping#toMetadataKey}). The
     * function receives a lower-case header name and returns the metadata key, or empty to drop it.
     */
    public Builder headerMapper(Function<String, Optional<String>> headerMapper) {
      this.headerMapper = Objects.requireNonNull(headerMapper, "headerMapper");
      return this;
    }

    /** Request body limit in bytes (default 4 MiB, gRPC's default message size); {@code <= 0} disables it. */
    public Builder maxRequestBytes(long max) {
      this.maxRequestBytes = max;
      return this;
    }

    /** Deadline applied when the request has no {@code Grpc-Timeout} header (default none). */
    public Builder defaultTimeout(Duration timeout) {
      this.defaultTimeout = timeout;
      return this;
    }

    /** Upper bound for any deadline, including client-supplied {@code Grpc-Timeout} (default none). */
    public Builder maxTimeout(Duration timeout) {
      this.maxTimeout = timeout;
      return this;
    }

    public Builder jsonPrinter(JsonFormat.Printer printer) {
      this.printer = Objects.requireNonNull(printer, "printer");
      return this;
    }

    public Builder jsonParser(JsonFormat.Parser parser) {
      this.parser = Objects.requireNonNull(parser, "parser");
      return this;
    }

    public GrpcGateway build() {
      List<Registration> all = new ArrayList<>(services);
      for (byte[] set : descriptorSets) {
        for (FileDescriptor file : DescriptorSets.load(set)) {
          file.getServices().forEach(s -> all.add(new Registration(s, null)));
        }
      }
      Set<FileDescriptor> files = new LinkedHashSet<>();
      Map<String, Route> seen = new LinkedHashMap<>();
      for (Registration r : all) {
        if (!serviceFilter.test(r.service().getFullName())) {
          continue;
        }
        Channel ch = r.channel() != null ? r.channel() : channel;
        if (ch == null) {
          throw new IllegalStateException("no channel for service " + r.service().getFullName());
        }
        files.add(r.service().getFile());
        for (MethodDescriptor m : r.service().getMethods()) {
          for (Route route : routesFor(m, ch)) {
            String key = route.httpMethod() + " " + route.template();
            Route previous = seen.putIfAbsent(key, route);
            if (previous != null && !previous.method().getFullName().equals(m.getFullName())) {
              throw new IllegalArgumentException("duplicate binding " + key + " for "
                  + previous.method().getFullName() + " and " + m.getFullName());
            }
          }
        }
      }
      files.add(com.google.rpc.ErrorDetailsProto.getDescriptor());
      TypeRegistry.Builder registry = TypeRegistry.newBuilder();
      DescriptorSets.closure(files).forEach(f -> registry.add(f.getMessageTypes()));
      TypeRegistry types = registry.build();
      Transcoder transcoder = new Transcoder(withRegistry(printer, types), withRegistry(parser, types),
          JsonFormat.printer().alwaysPrintFieldsWithNoPresence().omittingInsignificantWhitespace().usingTypeRegistry(types));
      List<Route> ordered = new ArrayList<>(seen.values());
      ordered.sort(Route.MOST_SPECIFIC_FIRST);
      return new GrpcGateway(this, ordered, transcoder);
    }

    private List<Route> routesFor(MethodDescriptor m, Channel ch) {
      List<Route> out = new ArrayList<>();
      List<HttpRule> rules = new ArrayList<>(externalRules.getOrDefault(m.getFullName(), List.of()));
      HttpRule annotation = DescriptorSets.httpRule(m);
      if (annotation != null) {
        rules.add(annotation);
      }
      for (HttpRule rule : rules) {
        addRule(out, rule, m, ch);
        for (HttpRule extra : rule.getAdditionalBindingsList()) {
          if (extra.getAdditionalBindingsCount() > 0) {
            throw new IllegalArgumentException("nested additional_bindings are not allowed: " + m.getFullName());
          }
          addRule(out, extra, m, ch);
        }
      }
      if (rules.isEmpty() && unboundMethods) {
        out.add(Route.create("POST", "/" + m.getService().getFullName() + "/" + m.getName(), "*", null, m, ch));
      }
      return out;
    }

    private static void addRule(List<Route> out, HttpRule rule, MethodDescriptor m, Channel ch) {
      String verb;
      String path;
      switch (rule.getPatternCase()) {
        case GET -> { verb = "GET"; path = rule.getGet(); }
        case PUT -> { verb = "PUT"; path = rule.getPut(); }
        case POST -> { verb = "POST"; path = rule.getPost(); }
        case DELETE -> { verb = "DELETE"; path = rule.getDelete(); }
        case PATCH -> { verb = "PATCH"; path = rule.getPatch(); }
        case CUSTOM -> { verb = rule.getCustom().getKind(); path = rule.getCustom().getPath(); }
        default -> throw new IllegalArgumentException("http rule without pattern: " + m.getFullName());
      }
      out.add(Route.create(verb, path, rule.getBody(), rule.getResponseBody(), m, ch));
    }

    private static JsonFormat.Printer withRegistry(JsonFormat.Printer p, TypeRegistry types) {
      try {
        return p.usingTypeRegistry(types);
      } catch (IllegalArgumentException alreadyConfigured) {
        return p;
      }
    }

    private static JsonFormat.Parser withRegistry(JsonFormat.Parser p, TypeRegistry types) {
      try {
        return p.usingTypeRegistry(types);
      } catch (IllegalArgumentException alreadyConfigured) {
        return p;
      }
    }
  }
}
