package io.github.rustlanglatam.grpcgateway;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;

/**
 * One HTTP request/response pair, implemented by each framework adapter (Servlet, JDK HttpServer, ...).
 * Status and headers must be set before the first call to {@link #responseBody()}.
 */
public interface GatewayExchange {

  /** HTTP method, upper case. */
  String method();

  /** Raw (still percent-encoded) path, relative to the application context, without query string. */
  String rawPath();

  /** Raw query string without '?', or {@code null}. */
  String rawQuery();

  /** Request headers with lower-case names. */
  Map<String, List<String>> headers();

  /** Client IP address, or {@code null} if unknown. */
  String remoteAddress();

  InputStream requestBody() throws IOException;

  void setStatus(int status);

  void setHeader(String name, String value);

  /** Commits status and headers; subsequent writes are sent to the client. */
  OutputStream responseBody() throws IOException;

  /**
   * Sends {@code trailers} as HTTP trailers after the body. Must be called before
   * {@link #responseBody()}.
   *
   * @return {@code false} if this adapter cannot send trailers; the gateway then sends them as headers
   */
  default boolean setTrailers(Map<String, String> trailers) {
    return false;
  }

  /**
   * Registers {@code action} to run, from any thread, if the client disconnects before the
   * exchange completes. Adapters that cannot detect disconnects ignore it.
   */
  default void onClientDisconnect(Runnable action) {}

  default String header(String lowerCaseName) {
    List<String> values = headers().get(lowerCaseName);
    return values == null || values.isEmpty() ? null : values.get(0);
  }
}
