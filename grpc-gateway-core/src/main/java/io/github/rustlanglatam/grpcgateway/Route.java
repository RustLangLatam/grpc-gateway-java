package io.github.rustlanglatam.grpcgateway;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.DynamicMessage;
import io.grpc.Channel;
import io.grpc.protobuf.ProtoUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One HTTP binding of a gRPC method, validated against the method's descriptors at build time.
 *
 * @param bodyField null when body is empty or {@code "*"}
 * @param pathFields resolved field chains for every path variable, keyed by template field path
 */
record Route(
    String httpMethod,
    PathTemplate template,
    String body,
    FieldDescriptor bodyField,
    FieldDescriptor responseField,
    Map<String, List<FieldDescriptor>> pathFields,
    MethodDescriptor method,
    io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> grpcMethod,
    Channel channel) {

  static final String HTTP_BODY = "google.api.HttpBody";

  static final Comparator<Route> MOST_SPECIFIC_FIRST =
      (a, b) -> PathTemplate.compareSpecificity(a.template(), b.template());

  static Route create(
      String httpMethod, String pattern, String body, String responseBody, MethodDescriptor method, Channel channel) {
    String where = method.getFullName() + " (" + httpMethod + " " + pattern + ")";
    PathTemplate template;
    try {
      template = PathTemplate.parse(pattern);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("invalid http rule for " + where + ": " + e.getMessage(), e);
    }
    Descriptor in = method.getInputType();
    Map<String, List<FieldDescriptor>> pathFields = new LinkedHashMap<>();
    for (String fp : template.fieldPaths()) {
      List<FieldDescriptor> chain = resolve(in, fp, false);
      if (chain == null) {
        throw new IllegalArgumentException("path variable '" + fp + "' not found in " + in.getFullName() + " for " + where);
      }
      FieldDescriptor leaf = chain.get(chain.size() - 1);
      if (leaf.isMapField() || (leaf.getJavaType() == FieldDescriptor.JavaType.MESSAGE && !isWellKnown(leaf.getMessageType()))) {
        throw new IllegalArgumentException("path variable '" + fp + "' must be a scalar or repeated scalar in " + where);
      }
      pathFields.put(fp, chain);
    }
    String normalizedBody = body == null ? "" : body;
    FieldDescriptor bodyField = null;
    if (!normalizedBody.isEmpty() && !normalizedBody.equals("*")) {
      bodyField = in.findFieldByName(normalizedBody);
      if (bodyField == null) {
        throw new IllegalArgumentException("body field '" + body + "' not found in " + in.getFullName() + " for " + where);
      }
    }
    FieldDescriptor responseField = null;
    if (responseBody != null && !responseBody.isEmpty()) {
      responseField = method.getOutputType().findFieldByName(responseBody);
      if (responseField == null) {
        throw new IllegalArgumentException("response_body field '" + responseBody + "' not found for " + where);
      }
    }
    if (method.isClientStreaming() && !pathFields.isEmpty()) {
      // The request body is the message stream; there is no single message to bind variables to.
      throw new IllegalArgumentException("client streaming method cannot bind path variables: " + where);
    }
    var grpcMethod = io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
        .setType(methodType(method))
        .setFullMethodName(io.grpc.MethodDescriptor.generateFullMethodName(
            method.getService().getFullName(), method.getName()))
        .setRequestMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(in)))
        .setResponseMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(method.getOutputType())))
        .build();
    return new Route(httpMethod.toUpperCase(Locale.ROOT), template, normalizedBody, bodyField, responseField,
        Map.copyOf(pathFields), method, grpcMethod, channel);
  }

  /**
   * Field paths already bound by the path template or the body; query parameters sharing a prefix
   * with any of them are ignored.
   */
  List<List<String>> boundFieldPaths() {
    List<List<String>> out = new ArrayList<>();
    pathFields.values().forEach(chain -> out.add(chain.stream().map(FieldDescriptor::getName).toList()));
    if (bodyField != null) {
      out.add(List.of(bodyField.getName()));
    }
    return out;
  }

  /**
   * Resolves a dotted field path; returns null when a name is unknown.
   *
   * @throws IllegalArgumentException when an intermediate field is not a singular message
   */
  static List<FieldDescriptor> resolve(Descriptor type, String dotted, boolean allowJsonName) {
    List<FieldDescriptor> chain = new ArrayList<>();
    Descriptor current = type;
    String[] names = dotted.split("\\.", -1);
    for (int i = 0; i < names.length; i++) {
      if (current == null) {
        throw new IllegalArgumentException("invalid path: '" + names[i - 1] + "' is not a message");
      }
      String name = names[i];
      FieldDescriptor f = current.findFieldByName(name);
      if (f == null && allowJsonName) {
        f = current.getFields().stream().filter(x -> x.getJsonName().equals(name)).findFirst().orElse(null);
      }
      if (f == null) {
        return null;
      }
      chain.add(f);
      boolean singularMessage = f.getJavaType() == FieldDescriptor.JavaType.MESSAGE && !f.isRepeated();
      current = singularMessage && !isWellKnown(f.getMessageType()) ? f.getMessageType() : null;
    }
    return chain;
  }

  /** Well-known types with a scalar JSON form (accepted as a single path/query value). */
  static boolean isWellKnown(Descriptor d) {
    String n = d.getFullName();
    return n.startsWith("google.protobuf.") && !n.equals("google.protobuf.Any") && !n.equals("google.protobuf.Struct");
  }

  static boolean isHttpBody(Descriptor d) {
    return d.getFullName().equals(HTTP_BODY);
  }

  private static io.grpc.MethodDescriptor.MethodType methodType(MethodDescriptor m) {
    if (m.isClientStreaming() && m.isServerStreaming()) {
      return io.grpc.MethodDescriptor.MethodType.BIDI_STREAMING;
    }
    if (m.isClientStreaming()) {
      return io.grpc.MethodDescriptor.MethodType.CLIENT_STREAMING;
    }
    return m.isServerStreaming()
        ? io.grpc.MethodDescriptor.MethodType.SERVER_STREAMING
        : io.grpc.MethodDescriptor.MethodType.UNARY;
  }
}
