package io.github.rustlanglatam.grpcgateway.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.github.rustlanglatam.grpcgateway.JdkHttpHandler;
import io.github.rustlanglatam.grpcgateway.example.v1.LibraryServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class UpstreamFailureTest {

  @Test
  @DisplayName("unreachable upstream yields 503 without leaking the upstream address")
  void unreachableUpstream_returnsGeneric503() throws Exception {
    int deadPort;
    try (ServerSocket s = new ServerSocket(0)) {
      deadPort = s.getLocalPort();
    }
    ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", deadPort).usePlaintext().build();
    GrpcGateway gateway = GrpcGateway.builder().channel(channel)
        .addService(LibraryServiceGrpc.getServiceDescriptor()).build();
    HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.createContext("/", new JdkHttpHandler(gateway));
    http.start();
    try {
      HttpResponse<String> r = HttpClient.newHttpClient().send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/v1/shelves/1/books/1")).build(),
          HttpResponse.BodyHandlers.ofString());

      assertThat(r.statusCode()).isEqualTo(503);
      assertThat(JsonParser.parseString(r.body()).getAsJsonObject().get("message").getAsString()).isEqualTo("UNAVAILABLE");
      assertThat(r.body()).doesNotContain(String.valueOf(deadPort));
    } finally {
      http.stop(0);
      channel.shutdownNow();
    }
  }
}
