package io.github.rustlanglatam.grpcgateway.servlet;

import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;

/**
 * Serves gateway bindings and passes every other request down the chain, so the gateway coexists
 * with Spring MVC controllers, JAX-RS resources, actuator endpoints, etc.
 */
public final class GrpcGatewayFilter implements Filter {

  private final GrpcGateway gateway;

  public GrpcGatewayFilter(GrpcGateway gateway) {
    this.gateway = Objects.requireNonNull(gateway, "gateway");
  }

  @Override
  public void doFilter(ServletRequest req, ServletResponse resp, FilterChain chain)
      throws IOException, ServletException {
    if (req instanceof HttpServletRequest http && resp instanceof HttpServletResponse out
        && gateway.handle(new ServletExchange(http, out))) {
      return;
    }
    chain.doFilter(req, resp);
  }
}
