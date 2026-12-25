package io.github.rustlanglatam.grpcgateway.example;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.util.Map;
import java.util.TreeMap;

/**
 * Exposes incoming ASCII metadata to {@link LibraryService#echo} and adds response metadata:
 * header {@code x-served-by}, trailer {@code x-trailer-info}, and {@code x-http-code: 201} for CreateBook.
 */
public final class MetadataInterceptor implements ServerInterceptor {

  private static final Context.Key<Map<String, String>> INCOMING = Context.key("incoming-metadata");

  static Map<String, String> current() {
    Map<String, String> md = INCOMING.get();
    return md == null ? Map.of() : md;
  }

  @Override
  public <Q, R> ServerCall.Listener<Q> interceptCall(
      ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
    Map<String, String> incoming = new TreeMap<>();
    for (String key : headers.keys()) {
      if (!key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
        incoming.put(key, String.join(",", headers.getAll(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER))));
      }
    }
    boolean create = call.getMethodDescriptor().getBareMethodName().equals("CreateBook");
    ServerCall<Q, R> decorated = new SimpleForwardingServerCall<>(call) {
      @Override
      public void sendHeaders(Metadata responseHeaders) {
        responseHeaders.put(Metadata.Key.of("x-served-by", Metadata.ASCII_STRING_MARSHALLER), "library");
        if (create) {
          responseHeaders.put(Metadata.Key.of("x-http-code", Metadata.ASCII_STRING_MARSHALLER), "201");
        }
        super.sendHeaders(responseHeaders);
      }

      @Override
      public void close(Status status, Metadata trailers) {
        trailers.put(Metadata.Key.of("x-trailer-info", Metadata.ASCII_STRING_MARSHALLER), "done");
        super.close(status, trailers);
      }
    };
    return Contexts.interceptCall(Context.current().withValue(INCOMING, incoming), decorated, headers, next);
  }
}
