package io.github.rustlanglatam.grpcgateway.example;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.github.rustlanglatam.grpcgateway.JdkHttpHandler;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** A gRPC server, a channel to it, and a JDK HTTP server running a gateway in front of it. */
final class GatewayHarness implements AutoCloseable {

  private final Server grpc;
  private final ManagedChannel channel;
  private final HttpServer http;
  private final HttpClient client = HttpClient.newHttpClient();

  GatewayHarness(Function<ManagedChannel, GrpcGateway> gatewayFactory) throws IOException {
    grpc = ExampleGrpcServer.start(0);
    channel = ManagedChannelBuilder.forAddress("localhost", grpc.getPort()).usePlaintext().build();
    http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.createContext("/", new JdkHttpHandler(gatewayFactory.apply(channel)));
    http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    http.start();
  }

  HttpResponse<byte[]> sendBytes(String method, String path, String body, String... headers) {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http.getAddress().getPort() + path))
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    if (headers.length > 0) {
      b.headers(headers);
    }
    try {
      return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  HttpResponse<String> send(String method, String path, String body, String... headers) {
    HttpResponse<byte[]> r = sendBytes(method, path, body, headers);
    return new StringResponse(r);
  }

  static JsonObject json(HttpResponse<String> response) {
    return JsonParser.parseString(response.body()).getAsJsonObject();
  }

  @Override
  public void close() {
    http.stop(0);
    channel.shutdownNow();
    grpc.shutdownNow();
  }

  private record StringResponse(HttpResponse<byte[]> raw) implements HttpResponse<String> {
    @Override public int statusCode() { return raw.statusCode(); }
    @Override public HttpRequest request() { return raw.request(); }
    @Override public java.util.Optional<HttpResponse<String>> previousResponse() { return java.util.Optional.empty(); }
    @Override public java.net.http.HttpHeaders headers() { return raw.headers(); }
    @Override public String body() { return new String(raw.body(), java.nio.charset.StandardCharsets.UTF_8); }
    @Override public java.util.Optional<javax.net.ssl.SSLSession> sslSession() { return raw.sslSession(); }
    @Override public URI uri() { return raw.uri(); }
    @Override public HttpClient.Version version() { return raw.version(); }
  }
}
