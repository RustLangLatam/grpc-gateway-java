package io.github.rustlanglatam.grpcgateway;

import io.grpc.Metadata;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps HTTP headers to gRPC metadata and back, using the header conventions of the
 * grpc-gateway protocol so existing HTTP clients keep working.
 */
public final class HeaderMapping {

  public static final String METADATA_HEADER_PREFIX = "grpc-metadata-";
  public static final String METADATA_PREFIX = "grpcgateway-";
  public static final String OUTGOING_HEADER_PREFIX = "Grpc-Metadata-";
  public static final String OUTGOING_TRAILER_PREFIX = "Grpc-Trailer-";

  /** IANA permanent request headers, forwarded as {@code grpcgateway-<name>}. */
  private static final Set<String> PERMANENT = Set.of(
      "accept", "accept-charset", "accept-language", "accept-ranges", "authorization",
      "cache-control", "content-type", "cookie", "date", "expect", "from", "host", "if-match",
      "if-modified-since", "if-none-match", "if-schedule-tag-match", "if-unmodified-since",
      "max-forwards", "origin", "pragma", "referer", "user-agent", "via", "warning");

  /** Keys that must never reach the upstream HTTP/2 connection (cause PROTOCOL_ERROR or spoofing). */
  private static final Set<String> FORBIDDEN = Set.of(
      "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "te", "host",
      "content-length", "content-type", "user-agent", "http2-settings");

  private static final Pattern TIMEOUT = Pattern.compile("(\\d{1,8})([HMSmun])");

  private HeaderMapping() {}

  /**
   * Default request header mapping: IANA permanent headers are forwarded as
   * {@code grpcgateway-<name>}, {@code Grpc-Metadata-<name>} headers as {@code <name>}; any other
   * header is not forwarded.
   *
   * @param lowerCaseName request header name in lower case
   * @return the metadata key, or empty if the header must not be forwarded
   */
  public static Optional<String> toMetadataKey(String lowerCaseName) {
    if (PERMANENT.contains(lowerCaseName)) {
      return Optional.of(METADATA_PREFIX + lowerCaseName);
    }
    if (lowerCaseName.startsWith(METADATA_HEADER_PREFIX)) {
      return Optional.of(lowerCaseName.substring(METADATA_HEADER_PREFIX.length()));
    }
    return Optional.empty();
  }

  static Metadata toMetadata(GatewayExchange exchange, Function<String, Optional<String>> headerMapper) {
    Metadata md = new Metadata();
    for (Map.Entry<String, List<String>> e : exchange.headers().entrySet()) {
      String name = e.getKey().toLowerCase(Locale.ROOT);
      if (name.equals("grpc-timeout") || name.equals("x-forwarded-for") || name.equals("x-forwarded-host")) {
        continue;
      }
      String key = headerMapper.apply(name).orElse(null);
      for (String value : e.getValue()) {
        if (name.equals("authorization")) {
          put(md, "authorization", value);
        }
        if (key != null && !(name.startsWith(METADATA_HEADER_PREFIX) && isGatewayOwned(key))) {
          put(md, key.toLowerCase(Locale.ROOT), value);
        }
      }
    }
    String host = exchange.header("x-forwarded-host");
    if (host == null) {
      host = exchange.header("host");
    }
    if (host != null) {
      put(md, "x-forwarded-host", host);
    }
    List<String> xff = new ArrayList<>(exchange.headers().getOrDefault("x-forwarded-for", List.of()));
    if (exchange.remoteAddress() != null) {
      xff.add(exchange.remoteAddress());
    }
    if (!xff.isEmpty()) {
      put(md, "x-forwarded-for", String.join(", ", xff));
    }
    return md;
  }

  /** Keys only the gateway may set; clients cannot inject them through {@code Grpc-Metadata-*}. */
  private static boolean isGatewayOwned(String key) {
    String k = key.toLowerCase(Locale.ROOT);
    return k.equals("authorization") || k.startsWith(METADATA_PREFIX) || k.startsWith("x-forwarded-");
  }

  private static void put(Metadata md, String key, String value) {
    if (key.isEmpty() || key.startsWith("grpc-") || key.startsWith(":") || FORBIDDEN.contains(key)) {
      return;
    }
    try {
      if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
        md.put(Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER), decodeBinary(key, value));
      } else if (isPrintableAscii(value)) {
        md.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value);
      }
    } catch (IllegalArgumentException invalidKey) {
      // Not a legal metadata key: dropped, like any other non-forwardable header.
    }
  }

  private static byte[] decodeBinary(String key, String value) {
    String v = value.trim();
    try {
      return v.indexOf('-') >= 0 || v.indexOf('_') >= 0
          ? Base64.getUrlDecoder().decode(v)
          : Base64.getDecoder().decode(v);
    } catch (IllegalArgumentException e) {
      throw GatewayException.invalidArgument("invalid binary header " + key + ": " + e.getMessage(), e);
    }
  }

  private static boolean isPrintableAscii(String v) {
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      if (c < 0x20 || c > 0x7e) {
        return false;
      }
    }
    return true;
  }

  /** Writes metadata as HTTP headers with {@code prefix}; reserved {@code grpc-*} keys are skipped. */
  static void writeHeaders(GatewayExchange exchange, Metadata md, String prefix) {
    toHeaders(md, prefix).forEach(exchange::setHeader);
  }

  /** Metadata as HTTP header name/value pairs with {@code prefix}; reserved {@code grpc-*} keys are skipped. */
  static Map<String, String> toHeaders(Metadata md, String prefix) {
    Map<String, String> out = new LinkedHashMap<>();
    if (md == null) {
      return out;
    }
    for (String key : md.keys()) {
      if (key.startsWith("grpc-")) {
        continue;
      }
      List<String> values = new ArrayList<>();
      if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
        for (byte[] b : md.getAll(Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER))) {
          values.add(Base64.getEncoder().encodeToString(b));
        }
      } else {
        md.getAll(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER)).forEach(values::add);
      }
      out.put(prefix + key, String.join(", ", values));
    }
    return out;
  }

  /** Parses a {@code Grpc-Timeout} header value (e.g. {@code 100m}) into nanoseconds. */
  static long parseTimeoutNanos(String value) {
    Matcher m = TIMEOUT.matcher(value.trim());
    if (!m.matches()) {
      throw GatewayException.invalidArgument("invalid Grpc-Timeout header: " + value, null);
    }
    long n = Long.parseLong(m.group(1));
    TimeUnit unit = switch (m.group(2)) {
      case "H" -> TimeUnit.HOURS;
      case "M" -> TimeUnit.MINUTES;
      case "S" -> TimeUnit.SECONDS;
      case "m" -> TimeUnit.MILLISECONDS;
      case "u" -> TimeUnit.MICROSECONDS;
      default -> TimeUnit.NANOSECONDS;
    };
    return unit.toNanos(n);
  }
}
