package io.github.rustlanglatam.grpcgateway.example;

import static io.github.rustlanglatam.grpcgateway.example.GatewayHarness.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.api.Http;
import com.google.api.HttpRule;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The gateway proxies services known only through a FileDescriptorSet (no Java stubs needed). */
class DescriptorSetTest {

  private static GatewayHarness harness;

  @BeforeAll
  static void start() throws Exception {
    harness = new GatewayHarness(channel -> GrpcGateway.builder()
        .channel(channel)
        .addDescriptorSet(resource("/example.pb"))
        .serviceFilter("example.v1.LibraryService"::equals)
        .addHttpRules(Http.newBuilder()
            .addRules(HttpRule.newBuilder().setSelector("example.v1.LibraryService.Unannotated").setGet("/v1/unannotated/{id}"))
            .build())
        .build());
  }

  @AfterAll
  static void stop() {
    harness.close();
  }

  private static InputStream resource(String name) {
    InputStream in = DescriptorSetTest.class.getResourceAsStream(name);
    if (in == null) {
      throw new UncheckedIOException(new java.io.FileNotFoundException(name));
    }
    return in;
  }

  @Test
  @DisplayName("routes from a descriptor set transcode like generated services")
  void getBook_fromDescriptorSet() {
    HttpResponse<String> r = harness.send("GET", "/v1/shelves/1/books/2", null);

    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(json(r).get("title").getAsString()).isEqualTo("Cosmos");
  }

  @Test
  @DisplayName("rules from a service config (YAML http section) bind methods without annotations")
  void externalHttpRule_bindsUnannotatedMethod() {
    HttpResponse<String> r = harness.send("GET", "/v1/unannotated/x1", null);

    assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    assertThat(json(r).get("id").getAsString()).isEqualTo("x1");
  }

  @Test
  @DisplayName("HttpBody is recognised by name for descriptor-set types")
  void download_fromDescriptorSet() {
    HttpResponse<String> r = harness.send("GET", "/v1/files/x", null);

    assertThat(r.headers().firstValue("content-type")).hasValue("text/plain");
  }

  @Test
  @DisplayName("garbage descriptor sets fail at build time")
  void invalidDescriptorSet_failsFast() {
    GrpcGateway.Builder b = GrpcGateway.builder().addDescriptorSet(new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}));

    assertThatThrownBy(b::build).isInstanceOf(IllegalArgumentException.class);
  }
}
