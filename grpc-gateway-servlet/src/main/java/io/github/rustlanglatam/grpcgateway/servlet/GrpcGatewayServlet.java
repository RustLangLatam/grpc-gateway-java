package io.github.rustlanglatam.grpcgateway.servlet;

import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;

/** Standalone servlet: every request is a gateway request; unknown paths get the JSON 404. */
public class GrpcGatewayServlet extends HttpServlet {

  private final transient GrpcGateway gateway;

  public GrpcGatewayServlet(GrpcGateway gateway) {
    this.gateway = Objects.requireNonNull(gateway, "gateway");
  }

  @Override
  protected void service(HttpServletRequest req, HttpServletResponse resp) {
    ServletExchange ex = new ServletExchange(req, resp);
    if (!gateway.handle(ex)) {
      gateway.sendNotFound(ex);
    }
  }
}
