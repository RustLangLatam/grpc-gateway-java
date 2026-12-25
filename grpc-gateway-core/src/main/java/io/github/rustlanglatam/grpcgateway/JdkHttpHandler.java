package io.github.rustlanglatam.grpcgateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Adapter for the JDK's built-in {@code com.sun.net.httpserver.HttpServer}: a dependency-free
 * standalone gateway.
 *
 * <pre>{@code
 * HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
 * server.createContext("/", new JdkHttpHandler(gateway));
 * server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
 * server.start();
 * }</pre>
 */
public final class JdkHttpHandler implements HttpHandler {

  private final GrpcGateway gateway;

  public JdkHttpHandler(GrpcGateway gateway) {
    this.gateway = Objects.requireNonNull(gateway, "gateway");
  }

  @Override
  public void handle(HttpExchange http) throws IOException {
    try {
      Exchange ex = new Exchange(http);
      if (!gateway.handle(ex)) {
        gateway.sendNotFound(ex);
      }
    } finally {
      http.close();
    }
  }

  private static final class Exchange implements GatewayExchange {
    private final HttpExchange http;
    private final Map<String, List<String>> headers = new LinkedHashMap<>();
    private int status = 200;
    private boolean committed;

    Exchange(HttpExchange http) {
      this.http = http;
      http.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), List.copyOf(v)));
    }

    @Override
    public String method() {
      return http.getRequestMethod().toUpperCase(Locale.ROOT);
    }

    @Override
    public String rawPath() {
      String path = http.getRequestURI().getRawPath();
      String context = http.getHttpContext().getPath(); // e.g. "/" or "/api"
      if (context.endsWith("/")) {
        context = context.substring(0, context.length() - 1);
      }
      if (path.equals(context)) {
        return "/";
      }
      return path.startsWith(context + "/") ? path.substring(context.length()) : path;
    }

    @Override
    public String rawQuery() {
      return http.getRequestURI().getRawQuery();
    }

    @Override
    public Map<String, List<String>> headers() {
      return headers;
    }

    @Override
    public String remoteAddress() {
      return http.getRemoteAddress() == null ? null : http.getRemoteAddress().getAddress().getHostAddress();
    }

    @Override
    public InputStream requestBody() {
      return http.getRequestBody();
    }

    @Override
    public void setStatus(int status) {
      this.status = status;
    }

    @Override
    public void setHeader(String name, String value) {
      http.getResponseHeaders().set(name, value);
    }

    @Override
    public OutputStream responseBody() throws IOException {
      if (!committed) {
        committed = true;
        http.sendResponseHeaders(status, 0); // 0 = chunked transfer
      }
      return http.getResponseBody();
    }
  }
}
