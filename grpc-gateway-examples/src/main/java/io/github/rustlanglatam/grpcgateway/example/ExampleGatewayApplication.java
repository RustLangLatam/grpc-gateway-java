package io.github.rustlanglatam.grpcgateway.example;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Spring Boot gateway in front of {@link ExampleGrpcServer}; configured in application.yml. */
@SpringBootApplication
public class ExampleGatewayApplication {

  public static void main(String[] args) {
    SpringApplication.run(ExampleGatewayApplication.class, args);
  }
}
