package io.github.rustlanglatam.grpcgateway.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonParser;
import com.google.protobuf.Empty;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.github.rustlanglatam.grpcgateway.example.v1.EchoMessage;
import io.github.rustlanglatam.grpcgateway.example.v1.LibraryServiceGrpc;
import io.github.rustlanglatam.grpcgateway.netty.GrpcGatewayChannelInitializer;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The Netty adapter serves the gateway and cancels upstream calls when the client disconnects. */
class NettyAdapterTest {

  private static final CompletableFuture<Void> holdStarted = new CompletableFuture<>();
  private static final CompletableFuture<Void> holdCancelled = new CompletableFuture<>();

  private static Server grpc;
  private static ManagedChannel channel;
  private static EventLoopGroup group;
  private static ExecutorService executor;
  private static int port;

  @BeforeAll
  static void start() throws Exception {
    grpc = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
        .addService(new LibraryServiceGrpc.LibraryServiceImplBase() {
          @Override
          public void echo(EchoMessage request, StreamObserver<EchoMessage> observer) {
            observer.onNext(request);
            observer.onCompleted();
          }

          @Override
          public void hold(Empty request, StreamObserver<Empty> observer) {
            Context.current().addListener(ctx -> holdCancelled.complete(null), Runnable::run);
            holdStarted.complete(null);
          }
        })
        .build().start();
    channel = ManagedChannelBuilder.forAddress("localhost", grpc.getPort()).usePlaintext().build();
    GrpcGateway gateway = GrpcGateway.builder().channel(channel).addService(LibraryServiceGrpc.getServiceDescriptor()).build();
    group = new NioEventLoopGroup(1);
    executor = Executors.newVirtualThreadPerTaskExecutor();
    Channel server = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
        .childHandler(new GrpcGatewayChannelInitializer(gateway, 64 * 1024, executor))
        .bind("127.0.0.1", 0).sync().channel();
    port = ((InetSocketAddress) server.localAddress()).getPort();
  }

  @AfterAll
  static void stop() {
    group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    executor.shutdownNow();
    channel.shutdownNow();
    grpc.shutdownNow();
  }

  private static HttpResponse<String> send(String method, String path, String body) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
        .build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }

  @Test
  @DisplayName("transcodes requests and keeps the connection alive across calls")
  void echo_overNetty() throws Exception {
    HttpResponse<String> get = send("GET", "/v1/echo/n1?num=3", null);
    HttpResponse<String> post = send("POST", "/v1/echo", "{\"id\":\"n2\"}");

    assertThat(get.statusCode()).as(get.body()).isEqualTo(200);
    assertThat(JsonParser.parseString(get.body()).getAsJsonObject().get("num").getAsString()).isEqualTo("3");
    assertThat(post.statusCode()).isEqualTo(200);
    assertThat(post.body()).contains("\"id\":\"n2\"");
  }

  @Test
  @DisplayName("unknown paths get a google.rpc.Status 404")
  void unknownPath_notFound() throws Exception {
    HttpResponse<String> r = send("GET", "/nope", null);

    assertThat(r.statusCode()).isEqualTo(404);
    assertThat(r.body()).contains("\"code\":5");
  }

  @Test
  @DisplayName("a client that disconnects while waiting cancels the upstream call")
  void clientDisconnect_cancelsCall() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      OutputStream out = socket.getOutputStream();
      out.write("GET /v1/hold HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      out.flush();
      holdStarted.get(5, TimeUnit.SECONDS);
    }

    holdCancelled.get(5, TimeUnit.SECONDS);
  }
}
