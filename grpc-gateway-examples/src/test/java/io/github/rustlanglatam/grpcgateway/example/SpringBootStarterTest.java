package io.github.rustlanglatam.grpcgateway.example;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rustlanglatam.grpcgateway.spring.GrpcGatewayAutoConfiguration;
import io.grpc.Server;
import java.io.IOException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SpringBootStarterTest {

  private static final Server GRPC = startGrpc();

  private static Server startGrpc() {
    try {
      return ExampleGrpcServer.start(0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @DynamicPropertySource
  static void gatewayProperties(DynamicPropertyRegistry registry) {
    registry.add("grpc.gateway.target", () -> "localhost:" + GRPC.getPort());
    registry.add("grpc.gateway.load-balancing-policy", () -> "round_robin");
  }

  @AfterAll
  static void stopGrpc() {
    GRPC.shutdownNow();
  }

  @TestConfiguration
  static class Controllers {
    @Bean
    HelloController helloController() {
      return new HelloController();
    }
  }

  @RestController
  static class HelloController {
    @GetMapping("/hello")
    String hello() {
      return "hello from spring";
    }
  }

  @Autowired
  private TestRestTemplate rest;

  @Test
  @DisplayName("auto-configured filter serves gateway routes")
  void gatewayRoute_servedByFilter() {
    ResponseEntity<String> r = rest.getForEntity("/v1/shelves/1/books/1", String.class);

    assertThat(r.getStatusCode().value()).isEqualTo(200);
    assertThat(r.getBody()).contains("\"title\":\"Dune\"");
  }

  @Test
  @DisplayName("an unknown load-balancing policy fails at startup, not on the first request")
  void unknownLoadBalancingPolicy_failsAtStartup() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(GrpcGatewayAutoConfiguration.class))
        .withPropertyValues("grpc.gateway.target=localhost:1", "grpc.gateway.load-balancing-policy=round_robbin")
        .run(ctx -> assertThat(ctx).getFailure().rootCause().hasMessageContaining("round_robbin"));
  }

  @Test
  @DisplayName("non-gateway paths fall through to Spring MVC")
  void otherPaths_reachSpringMvc() {
    assertThat(rest.getForObject("/hello", String.class)).isEqualTo("hello from spring");
    assertThat(rest.getForEntity("/nothing-here", String.class).getStatusCode().value()).isEqualTo(404);
  }
}
