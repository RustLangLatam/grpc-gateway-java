package io.github.rustlanglatam.grpcgateway;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Converts HTTP requests into request messages and messages into HTTP bodies. */
final class Transcoder {

  private static final System.Logger LOG = System.getLogger(Transcoder.class.getName());

  static final String JSON = "application/json";
  static final String PROTOBUF = "application/x-protobuf";

  /** {@code field[key]=value} map syntax. */
  private static final Pattern MAP_KEY = Pattern.compile("^(.*)\\[(.*)\\]$");

  record Encoded(String contentType, byte[] bytes) {}

  private final JsonFormat.Printer printer;
  private final JsonFormat.Parser parser;
  private final JsonFormat.Printer errorPrinter;
  /** Whether {@link #printer} prints unpopulated fields, and with which key: then they print as null too. */
  private final boolean emitNulls;
  private final boolean protoNames;

  Transcoder(JsonFormat.Printer printer, JsonFormat.Parser parser, JsonFormat.Printer errorPrinter) {
    this.printer = printer;
    this.parser = parser;
    this.errorPrinter = errorPrinter;
    // JsonFormat.Printer has no getters: probe it once with a message whose fields are all unset.
    JsonObject probe = JsonParser.parseString(print(printer, com.google.protobuf.Field.getDefaultInstance()))
        .getAsJsonObject();
    this.emitNulls = probe.size() > 0;
    this.protoNames = probe.has("type_url");
  }

  /**
   * Whether the {@code Accept} header prefers protobuf over JSON: highest q-value wins, ties go to
   * the first listed type.
   */
  static boolean prefersProtobuf(String accept) {
    if (accept == null) {
      return false;
    }
    double best = -1;
    boolean protobuf = false;
    for (String entry : accept.split(",")) {
      String[] parts = entry.trim().split(";");
      double q = 1;
      for (int i = 1; i < parts.length; i++) {
        String param = parts[i].trim();
        if (param.startsWith("q=")) {
          try {
            q = Double.parseDouble(param.substring(2));
          } catch (NumberFormatException ignored) {
            q = 0;
          }
        }
      }
      String type = parts[0].trim();
      boolean isProto = isProtobuf(type);
      if (q > best && (isProto || type.equals(JSON) || type.equals("*/*") || type.equals("application/*"))) {
        best = q;
        protobuf = isProto;
      }
    }
    return protobuf;
  }

  static boolean isProtobuf(String mime) {
    return mime != null && (mime.contains("application/x-protobuf") || mime.contains("application/protobuf"));
  }

  // ---------------------------------------------------------------- requests

  DynamicMessage toRequestMessage(Route route, byte[] body, String contentType, Map<String, String> pathVars, String rawQuery) {
    Descriptor type = route.method().getInputType();
    DynamicMessage.Builder builder = DynamicMessage.newBuilder(type);
    if (route.body().equals("*")) {
      mergeBody(builder, body, contentType);
    } else if (route.bodyField() != null) {
      mergeBodyField(builder, route.bodyField(), body, contentType);
    }
    JsonObject params = new JsonObject();
    for (Map.Entry<String, String> var : pathVars.entrySet()) {
      List<FieldDescriptor> chain = route.pathFields().get(var.getKey());
      boolean repeated = chain.get(chain.size() - 1).isRepeated();
      // Repeated path variables carry comma-separated values: /v1/items/1,2,3
      List<String> values = repeated ? List.of(var.getValue().split(",", -1)) : List.of(var.getValue());
      assign(params, chain, values, null);
    }
    if (!route.body().equals("*")) {
      bindQuery(params, type, rawQuery, route.boundFieldPaths());
    }
    if (params.size() > 0) {
      // Parsed separately: JsonFormat rejects message fields already set by the body, while
      // protobuf merge semantics combine them field by field.
      DynamicMessage.Builder bound = DynamicMessage.newBuilder(type);
      mergeJson(bound, params.toString());
      builder.mergeFrom(bound.buildPartial());
    }
    inferUpdateMask(route, builder, body, contentType);
    return requireInitialized(builder);
  }

  /**
   * PATCH with a body field and exactly one FieldMask field: an empty mask is filled from the
   * fields present in the JSON body, so partial updates leave the other fields alone.
   */
  /** Builds the request, rejecting a missing proto2 {@code required} field as Go's protojson does. */
  private static DynamicMessage requireInitialized(DynamicMessage.Builder builder) {
    if (!builder.isInitialized()) {
      throw GatewayException.invalidArgument(
          "required fields not set: " + builder.findInitializationErrors(), null);
    }
    return builder.build();
  }

  private static void inferUpdateMask(Route route, DynamicMessage.Builder builder, byte[] body, String contentType) {
    if (!route.httpMethod().equals("PATCH") || route.bodyField() == null || body.length == 0 || isProtobuf(contentType)) {
      return;
    }
    List<FieldDescriptor> masks = builder.getDescriptorForType().getFields().stream()
        .filter(f -> !f.isRepeated() && f.getJavaType() == FieldDescriptor.JavaType.MESSAGE
            && f.getMessageType().getFullName().equals(FieldMasks.FIELD_MASK))
        .toList();
    if (masks.size() != 1) {
      return;
    }
    FieldDescriptor mask = masks.get(0);
    FieldDescriptor paths = mask.getMessageType().findFieldByName("paths");
    if (builder.hasField(mask) && ((Message) builder.getField(mask)).getRepeatedFieldCount(paths) > 0) {
      return;
    }
    Descriptor target = route.bodyField().getJavaType() == FieldDescriptor.JavaType.MESSAGE
        ? route.bodyField().getMessageType() : null;
    JsonElement json;
    try {
      json = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
    } catch (JsonParseException e) {
      throw GatewayException.invalidArgument("invalid JSON body: " + e.getMessage(), e);
    }
    Message.Builder value = builder.newBuilderForField(mask);
    FieldMasks.fromJson(json, target).forEach(p -> value.addRepeatedField(paths, p));
    builder.setField(mask, value.build());
  }

  /** One element of a newline-delimited JSON request stream. */
  DynamicMessage toStreamMessage(Descriptor type, JsonElement element) {
    DynamicMessage.Builder builder = DynamicMessage.newBuilder(type);
    mergeJson(builder, element.toString());
    return requireInitialized(builder);
  }

  private void mergeBody(Message.Builder builder, byte[] body, String contentType) {
    Descriptor type = builder.getDescriptorForType();
    if (Route.isHttpBody(type)) {
      setHttpBody(builder, body, contentType);
    } else if (body.length == 0) {
      return;
    } else if (isProtobuf(contentType)) {
      try {
        builder.mergeFrom(body);
      } catch (InvalidProtocolBufferException e) {
        throw GatewayException.invalidArgument("invalid protobuf body: " + e.getMessage(), e);
      }
    } else {
      mergeJson(builder, new String(body, StandardCharsets.UTF_8));
    }
  }

  private void mergeBodyField(DynamicMessage.Builder builder, FieldDescriptor field, byte[] body, String contentType) {
    if (field.getJavaType() == FieldDescriptor.JavaType.MESSAGE && !field.isRepeated()) {
      Message.Builder sub = builder.newBuilderForField(field);
      mergeBody(sub, body, contentType);
      builder.setField(field, sub.buildPartial());
      return;
    }
    if (body.length == 0) {
      return;
    }
    if (isProtobuf(contentType)) {
      throw GatewayException.invalidArgument("protobuf body requires a message body field", null);
    }
    JsonElement value;
    try {
      value = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
    } catch (JsonParseException e) {
      throw GatewayException.invalidArgument("invalid JSON body: " + e.getMessage(), e);
    }
    JsonObject wrapper = new JsonObject();
    wrapper.add(field.getName(), value);
    mergeJson(builder, wrapper.toString());
  }

  private static void setHttpBody(Message.Builder builder, byte[] body, String contentType) {
    Descriptor d = builder.getDescriptorForType();
    if (contentType != null) {
      builder.setField(d.findFieldByName("content_type"), contentType);
    }
    builder.setField(d.findFieldByName("data"), ByteString.copyFrom(body));
  }

  private void mergeJson(Message.Builder builder, String json) {
    try {
      parser.merge(json, builder);
    } catch (InvalidProtocolBufferException | RuntimeException e) {
      throw GatewayException.invalidArgument(e.getMessage(), e);
    }
  }

  private static void bindQuery(JsonObject params, Descriptor type, String rawQuery, List<List<String>> filter) {
    for (Map.Entry<String, List<String>> e : parseQuery(rawQuery).entrySet()) {
      String key = e.getKey();
      String mapKey = null;
      Matcher m = MAP_KEY.matcher(key);
      if (m.matches()) {
        key = m.group(1);
        mapKey = m.group(2);
      }
      List<FieldDescriptor> chain;
      try {
        chain = Route.resolve(type, key, true);
      } catch (IllegalArgumentException invalid) {
        throw GatewayException.invalidArgument(invalid.getMessage(), invalid);
      }
      if (chain == null) {
        continue; // unknown query parameters are ignored
      }
      List<String> names = chain.stream().map(FieldDescriptor::getName).toList();
      if (filter.stream().anyMatch(f -> commonPrefix(f, names))) {
        continue;
      }
      assign(params, chain, e.getValue(), mapKey);
    }
  }

  private static boolean commonPrefix(List<String> a, List<String> b) {
    int n = Math.min(a.size(), b.size());
    return a.subList(0, n).equals(b.subList(0, n));
  }

  /** Places string values in a JSON tree; JsonFormat performs the typed conversion and validation. */
  private static void assign(JsonObject root, List<FieldDescriptor> chain, List<String> values, String mapKey) {
    JsonObject obj = root;
    for (int i = 0; i < chain.size() - 1; i++) {
      String name = chain.get(i).getName();
      if (!obj.has(name) || !obj.get(name).isJsonObject()) {
        obj.add(name, new JsonObject());
      }
      obj = obj.getAsJsonObject(name);
    }
    FieldDescriptor leaf = chain.get(chain.size() - 1);
    String name = leaf.getName();
    if (mapKey != null || leaf.isMapField()) {
      if (mapKey == null || !leaf.isMapField()) {
        throw GatewayException.invalidArgument("use " + name + "[key]=value only for map fields", null);
      }
      if (!obj.has(name)) {
        obj.add(name, new JsonObject());
      }
      String value = values.get(values.size() - 1);
      checkEnum(leaf.getMessageType().findFieldByName("value"), value);
      obj.getAsJsonObject(name).addProperty(mapKey, value);
    } else if (leaf.isRepeated()) {
      if (!obj.has(name)) {
        obj.add(name, new JsonArray());
      }
      JsonArray array = obj.getAsJsonArray(name);
      values.forEach(v -> array.add(checkEnum(leaf, v)));
    } else {
      if (values.size() > 1) {
        throw GatewayException.invalidArgument("too many values for field " + name + ": " + values, null);
      }
      obj.addProperty(name, checkEnum(leaf, values.get(0)));
    }
  }

  /**
   * Path and query values must name an enum value or be a number, as in Go; the JSON parser would
   * otherwise drop an unknown name silently (it ignores unknown fields and enum values).
   */
  private static String checkEnum(FieldDescriptor field, String value) {
    if (field.getJavaType() != FieldDescriptor.JavaType.ENUM || field.getEnumType().findValueByName(value) != null) {
      return value;
    }
    try {
      Integer.parseInt(value);
      return value;
    } catch (NumberFormatException e) {
      throw GatewayException.invalidArgument(
          "\"" + value + "\" is not a valid value for " + field.getEnumType().getFullName(), null);
    }
  }

  static Map<String, List<String>> parseQuery(String rawQuery) {
    Map<String, List<String>> out = new LinkedHashMap<>();
    if (rawQuery == null || rawQuery.isEmpty()) {
      return out;
    }
    for (String pair : rawQuery.split("&")) {
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      try {
        String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
        String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
        out.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
      } catch (IllegalArgumentException e) {
        throw GatewayException.invalidArgument("malformed query string: " + e.getMessage(), e);
      }
    }
    return out;
  }

  // --------------------------------------------------------------- responses

  Encoded encodeResponse(Route route, DynamicMessage msg, boolean protobuf) {
    FieldDescriptor f = route.responseField();
    if (f == null) {
      return encode(msg, protobuf);
    }
    if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE && !f.isRepeated()) {
      return encode((Message) msg.getField(f), protobuf);
    }
    JsonObject whole = JsonParser.parseString(printJson(msg)).getAsJsonObject();
    JsonElement value = whole.has(f.getJsonName()) ? whole.get(f.getJsonName()) : whole.get(f.getName());
    return new Encoded(JSON, String.valueOf(value).getBytes(StandardCharsets.UTF_8));
  }

  private Encoded encode(Message msg, boolean protobuf) {
    if (Route.isHttpBody(msg.getDescriptorForType())) {
      Descriptor d = msg.getDescriptorForType();
      String ct = (String) msg.getField(d.findFieldByName("content_type"));
      ByteString data = (ByteString) msg.getField(d.findFieldByName("data"));
      return new Encoded(ct.isEmpty() ? "application/octet-stream" : ct, data.toByteArray());
    }
    if (protobuf) {
      return new Encoded(PROTOBUF, msg.toByteArray());
    }
    return new Encoded(JSON, printJson(msg).getBytes(StandardCharsets.UTF_8));
  }

  /**
   * The response JSON. Like Go's protojson {@code EmitUnpopulated}, unset fields with presence outside
   * any oneof print as null; JsonFormat leaves them out.
   */
  private String printJson(Message msg) {
    String json = print(printer, msg);
    if (!emitNulls || !needsNulls(msg)) {
      return json;
    }
    JsonObject root = JsonParser.parseString(json).getAsJsonObject();
    addNulls(msg, root);
    return root.toString();
  }

  private static boolean isWellKnown(Descriptor d) {
    return d.getFullName().startsWith("google.protobuf.");
  }

  private static boolean needsNulls(Message msg) {
    if (isWellKnown(msg.getDescriptorForType())) {
      return false;
    }
    for (FieldDescriptor f : msg.getDescriptorForType().getFields()) {
      if (f.getContainingOneof() != null) {
        continue;
      }
      if (f.isRepeated()) {
        if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
          for (Object item : (List<?>) msg.getField(f)) {
            Message m = f.isMapField() ? mapValue((Message) item) : (Message) item;
            if (m != null && needsNulls(m)) {
              return true;
            }
          }
        }
      } else if (f.hasPresence() && !msg.hasField(f)) {
        return true;
      } else if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE && needsNulls((Message) msg.getField(f))) {
        return true;
      }
    }
    return false;
  }

  private void addNulls(Message msg, JsonObject json) {
    if (isWellKnown(msg.getDescriptorForType())) {
      return;
    }
    for (FieldDescriptor f : msg.getDescriptorForType().getFields()) {
      if (f.getContainingOneof() != null) { // real oneofs and proto3 optional's synthetic ones
        continue;
      }
      String key = protoNames ? f.getName() : f.getJsonName();
      JsonElement node = json.get(key);
      if (f.isRepeated()) {
        if (f.getJavaType() != FieldDescriptor.JavaType.MESSAGE || node == null) {
          continue;
        }
        List<?> items = (List<?>) msg.getField(f);
        for (int i = 0; i < items.size(); i++) {
          Message item = (Message) items.get(i);
          if (f.isMapField()) {
            Object k = item.getField(item.getDescriptorForType().findFieldByName("key"));
            JsonElement v = node.getAsJsonObject().get(String.valueOf(k));
            if (v != null && v.isJsonObject() && mapValue(item) != null) {
              addNulls(mapValue(item), v.getAsJsonObject());
            }
          } else if (node.getAsJsonArray().get(i).isJsonObject()) {
            addNulls(item, node.getAsJsonArray().get(i).getAsJsonObject());
          }
        }
      } else if (!f.hasPresence()) {
        continue;
      } else if (!msg.hasField(f)) {
        json.add(key, com.google.gson.JsonNull.INSTANCE);
      } else if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE && node != null && node.isJsonObject()) {
        addNulls((Message) msg.getField(f), node.getAsJsonObject());
      }
    }
  }

  /** The value of a map entry when it is a message, else null. */
  private static Message mapValue(Message entry) {
    FieldDescriptor v = entry.getDescriptorForType().findFieldByName("value");
    return v.getJavaType() == FieldDescriptor.JavaType.MESSAGE ? (Message) entry.getField(v) : null;
  }

  /** {@code {"result": ...}} line of a newline-delimited JSON server stream. */
  byte[] encodeStreamResult(Encoded json) {
    return ("{\"result\":" + new String(json.bytes(), StandardCharsets.UTF_8) + "}\n").getBytes(StandardCharsets.UTF_8);
  }

  byte[] encodeStreamError(Status status, Metadata trailers) {
    return ("{\"error\":" + encodeError(status, trailers) + "}\n").getBytes(StandardCharsets.UTF_8);
  }

  /** {@code google.rpc.Status} JSON, including details from {@code grpc-status-details-bin}. */
  String encodeError(Status status, Metadata trailers) {
    if (status.getCause() != null) {
      // Raised by the local gRPC client (connection refused, DNS, ...): its description can reveal
      // upstream addresses, so only the code is reported. Statuses sent by the server have no cause.
      LOG.log(System.Logger.Level.WARNING, "upstream call failed: " + status, status.getCause());
      status = Status.fromCode(status.getCode()).withDescription(status.getCode().name());
      trailers = null;
    }
    com.google.rpc.Status proto;
    try {
      proto = StatusProto.fromStatusAndTrailers(status, trailers);
    } catch (IllegalArgumentException detailsCodeMismatch) {
      proto = StatusProto.fromStatusAndTrailers(status, null);
    }
    try {
      return errorPrinter.print(withoutDebugInfo(proto));
    } catch (InvalidProtocolBufferException unknownDetailType) {
      return print(errorPrinter, proto.toBuilder().clearDetails().build());
    }
  }

  /** {@code google.rpc.DebugInfo} carries stack traces; it never leaves the gateway. */
  private static com.google.rpc.Status withoutDebugInfo(com.google.rpc.Status proto) {
    com.google.rpc.Status.Builder b = proto.toBuilder().clearDetails();
    proto.getDetailsList().stream()
        .filter(any -> !any.getTypeUrl().endsWith("/google.rpc.DebugInfo"))
        .forEach(b::addDetails);
    return b.build();
  }

  private static String print(JsonFormat.Printer p, com.google.protobuf.MessageOrBuilder msg) {
    try {
      return p.print(msg);
    } catch (InvalidProtocolBufferException e) {
      throw new GatewayException(Status.INTERNAL.withDescription("failed to encode response").withCause(e));
    }
  }
}
