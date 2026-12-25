package io.github.rustlanglatam.grpcgateway;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A parsed {@code google.api.http} path template.
 *
 * <pre>
 * Template = "/" Segments [ Verb ] ;
 * Segments = Segment { "/" Segment } ;
 * Segment  = "*" | "**" | LITERAL | Variable ;
 * Variable = "{" FieldPath [ "=" Segments ] "}" ;
 * Verb     = ":" LITERAL ;
 * </pre>
 *
 * Decoding follows the spec: single-segment variables are fully percent-decoded, multi-segment
 * variables keep {@code %2F} encoded.
 */
public final class PathTemplate {

  private static final Pattern FIELD_PATH =
      Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");

  private enum Kind { LITERAL, ONE, MANY }

  private record Segment(Kind kind, String literal) {}

  /** A variable spanning segments {@code [start, end)}. */
  private record Variable(String fieldPath, int start, int end, boolean multiSegment) {}

  private final String template;
  private final List<Segment> segments;
  private final List<Variable> variables;
  private final String verb;
  private final int manyIndex;

  private PathTemplate(String template, List<Segment> segments, List<Variable> variables, String verb) {
    this.template = template;
    this.segments = List.copyOf(segments);
    this.variables = List.copyOf(variables);
    this.verb = verb;
    int many = -1;
    for (int i = 0; i < segments.size(); i++) {
      if (segments.get(i).kind() == Kind.MANY) {
        if (many >= 0) {
          throw new IllegalArgumentException("only one '**' allowed in template: " + template);
        }
        many = i;
      }
    }
    this.manyIndex = many;
  }

  public static PathTemplate parse(String template) {
    if (template == null || !template.startsWith("/")) {
      throw new IllegalArgumentException("template must start with '/': " + template);
    }
    String body = template.substring(1);
    String verb = null;
    // After a closing variable the verb is everything past the first ':' (it may itself contain
    // ':', e.g. "{id}:custom:custom"); after a literal segment it is everything past the last ':'.
    int lastBrace = body.lastIndexOf('}');
    int lastSlash = body.lastIndexOf('/');
    int colon = lastBrace > lastSlash
        ? (body.startsWith(":", lastBrace + 1) ? lastBrace + 1 : -1)
        : body.lastIndexOf(':') > lastSlash ? body.lastIndexOf(':') : -1;
    if (colon >= 0) {
      verb = body.substring(colon + 1);
      body = body.substring(0, colon);
      if (verb.isEmpty()) {
        throw new IllegalArgumentException("empty verb in template: " + template);
      }
    }
    List<Segment> segments = new ArrayList<>();
    List<Variable> variables = new ArrayList<>();
    int i = 0;
    while (true) {
      if (i < body.length() && body.charAt(i) == '{') {
        int close = body.indexOf('}', i);
        if (close < 0) {
          throw new IllegalArgumentException("unclosed '{' in template: " + template);
        }
        String inner = body.substring(i + 1, close);
        int eq = inner.indexOf('=');
        String fieldPath = eq < 0 ? inner : inner.substring(0, eq);
        String sub = eq < 0 ? "*" : inner.substring(eq + 1);
        if (!FIELD_PATH.matcher(fieldPath).matches()) {
          throw new IllegalArgumentException("invalid field path '" + fieldPath + "' in: " + template);
        }
        if (sub.isEmpty() || sub.contains("{")) {
          throw new IllegalArgumentException("invalid variable '" + inner + "' in: " + template);
        }
        int start = segments.size();
        for (String s : sub.split("/", -1)) {
          segments.add(segment(s, template));
        }
        boolean multi = segments.size() - start > 1 || segments.get(start).kind() == Kind.MANY;
        variables.add(new Variable(fieldPath, start, segments.size(), multi));
        i = close + 1;
      } else {
        int slash = body.indexOf('/', i);
        int end = slash < 0 ? body.length() : slash;
        segments.add(segment(body.substring(i, end), template));
        i = end;
      }
      if (i >= body.length()) {
        break;
      }
      if (body.charAt(i) != '/') {
        throw new IllegalArgumentException("expected '/' at position " + (i + 1) + " in: " + template);
      }
      i++;
    }
    return new PathTemplate(template, segments, variables, verb);
  }

  private static Segment segment(String s, String template) {
    return switch (s) {
      case "*" -> new Segment(Kind.ONE, null);
      case "**" -> new Segment(Kind.MANY, null);
      default -> {
        if (s.isEmpty() || s.contains("{") || s.contains("}") || s.contains("=") || s.contains("*")) {
          throw new IllegalArgumentException("invalid segment '" + s + "' in: " + template);
        }
        yield new Segment(Kind.LITERAL, s);
      }
    };
  }

  /** Field paths bound by this template, in order. */
  public List<String> fieldPaths() {
    return variables.stream().map(Variable::fieldPath).toList();
  }

  public String verb() {
    return verb;
  }

  /**
   * Orders templates so the most specific is tried first: templates with a verb, then segment by
   * segment literal before {@code *} before {@code **}, then longer before shorter.
   */
  public static int compareSpecificity(PathTemplate a, PathTemplate b) {
    if ((a.verb == null) != (b.verb == null)) {
      return a.verb != null ? -1 : 1;
    }
    for (int i = 0; i < Math.min(a.segments.size(), b.segments.size()); i++) {
      int byKind = a.segments.get(i).kind().compareTo(b.segments.get(i).kind());
      if (byKind != 0) {
        return byKind;
      }
    }
    return Integer.compare(b.segments.size(), a.segments.size());
  }

  @Override
  public String toString() {
    return template;
  }

  /**
   * Matches a raw (still percent-encoded) request path, without query string.
   *
   * @return captured variables keyed by field path, or empty if the path does not match
   * @throws IllegalArgumentException if the path contains malformed percent-encoding
   */
  public Optional<Map<String, String>> match(String rawPath) {
    if (rawPath == null || !rawPath.startsWith("/")) {
      return Optional.empty();
    }
    String path = rawPath.substring(1);
    if (verb != null) {
      String suffix = ":" + verb;
      if (!path.endsWith(suffix)) {
        return Optional.empty();
      }
      path = path.substring(0, path.length() - suffix.length());
    }
    if (path.endsWith("/")) {
      path = path.substring(0, path.length() - 1);
    }
    String[] parts = path.split("/", -1);
    int[] bounds = bounds(parts.length);
    if (bounds == null) {
      return Optional.empty();
    }
    for (int s = 0; s < segments.size(); s++) {
      Segment seg = segments.get(s);
      if (seg.kind() == Kind.LITERAL && !seg.literal().equals(decode(parts[bounds[s]], false))) {
        return Optional.empty();
      }
      if (seg.kind() == Kind.ONE && parts[bounds[s]].isEmpty()) {
        return Optional.empty();
      }
    }
    Map<String, String> captured = new LinkedHashMap<>();
    for (Variable v : variables) {
      String raw = String.join("/", Arrays.copyOfRange(parts, bounds[v.start()], bounds[v.end()]));
      captured.put(v.fieldPath(), decode(raw, v.multiSegment()));
    }
    return Optional.of(captured);
  }

  /**
   * Assigns path parts to segments: {@code bounds[i]} is the first part consumed by segment i.
   * Only '**' consumes a variable number (zero or more) of parts.
   */
  private int[] bounds(int partCount) {
    int fixed = manyIndex < 0 ? segments.size() : segments.size() - 1;
    if (manyIndex < 0 ? partCount != fixed : partCount < fixed) {
      return null;
    }
    int[] b = new int[segments.size() + 1];
    int pos = 0;
    for (int s = 0; s < segments.size(); s++) {
      b[s] = pos;
      pos += s == manyIndex ? partCount - fixed : 1;
    }
    b[segments.size()] = pos;
    return b;
  }

  /** Percent-decodes; when {@code keepSlash}, {@code %2F} stays encoded (multi-segment variables). */
  static String decode(String s, boolean keepSlash) {
    if (s.indexOf('%') < 0) {
      return s;
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
    int i = 0;
    while (i < s.length()) {
      char c = s.charAt(i);
      if (c != '%') {
        int next = s.offsetByCodePoints(i, 1);
        out.writeBytes(s.substring(i, next).getBytes(StandardCharsets.UTF_8));
        i = next;
        continue;
      }
      if (i + 2 >= s.length()) {
        throw new IllegalArgumentException("malformed percent-encoding in path: " + s);
      }
      int hi = Character.digit(s.charAt(i + 1), 16);
      int lo = Character.digit(s.charAt(i + 2), 16);
      if (hi < 0 || lo < 0) {
        throw new IllegalArgumentException("malformed percent-encoding in path: " + s);
      }
      int b = (hi << 4) | lo;
      if (keepSlash && b == '/') {
        out.writeBytes(s.substring(i, i + 3).getBytes(StandardCharsets.US_ASCII));
      } else {
        out.write(b);
      }
      i += 3;
    }
    return out.toString(StandardCharsets.UTF_8);
  }
}
