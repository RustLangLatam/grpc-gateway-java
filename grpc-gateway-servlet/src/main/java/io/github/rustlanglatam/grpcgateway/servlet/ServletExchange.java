package io.github.rustlanglatam.grpcgateway.servlet;

import io.github.rustlanglatam.grpcgateway.GatewayExchange;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** {@link GatewayExchange} over the Jakarta Servlet API (Tomcat, Jetty, Undertow). */
public final class ServletExchange implements GatewayExchange {

  private final HttpServletRequest request;
  private final HttpServletResponse response;
  private Map<String, List<String>> headers;

  public ServletExchange(HttpServletRequest request, HttpServletResponse response) {
    this.request = request;
    this.response = response;
  }

  @Override
  public String method() {
    return request.getMethod().toUpperCase(Locale.ROOT);
  }

  @Override
  public String rawPath() {
    String uri = request.getRequestURI(); // not decoded, per the Servlet spec
    int params = uri.indexOf(';'); // container path parameters such as ;jsessionid=...
    if (params >= 0) {
      uri = uri.substring(0, params);
    }
    String context = request.getContextPath();
    String path = !context.isEmpty() && uri.startsWith(context) ? uri.substring(context.length()) : uri;
    return path.isEmpty() ? "/" : path;
  }

  @Override
  public String rawQuery() {
    return request.getQueryString();
  }

  @Override
  public Map<String, List<String>> headers() {
    if (headers == null) {
      Map<String, List<String>> h = new LinkedHashMap<>();
      for (String name : Collections.list(request.getHeaderNames())) {
        h.put(name.toLowerCase(Locale.ROOT), Collections.list(request.getHeaders(name)));
      }
      headers = h;
    }
    return headers;
  }

  @Override
  public String remoteAddress() {
    return request.getRemoteAddr();
  }

  @Override
  public InputStream requestBody() throws IOException {
    return request.getInputStream();
  }

  @Override
  public void setStatus(int status) {
    response.setStatus(status);
  }

  @Override
  public void setHeader(String name, String value) {
    response.setHeader(name, value);
  }

  @Override
  public boolean setTrailers(Map<String, String> trailers) {
    Map<String, String> copy = Map.copyOf(trailers);
    try {
      response.setTrailerFields(() -> copy);
      return true;
    } catch (IllegalStateException unsupported) { // HTTP/1.0 client or response already committed
      return false;
    }
  }

  @Override
  public OutputStream responseBody() throws IOException {
    return response.getOutputStream();
  }
}
