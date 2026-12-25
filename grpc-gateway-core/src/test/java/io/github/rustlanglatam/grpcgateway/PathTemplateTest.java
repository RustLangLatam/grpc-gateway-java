package io.github.rustlanglatam.grpcgateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PathTemplateTest {

  @ParameterizedTest(name = "{0} matches {1}")
  @CsvSource(delimiter = '|', value = {
      "/v1/items                  | /v1/items                  | ''",
      "/v1/items                  | /v1/items/                 | ''",
      "/v1/{id}                   | /v1/abc                    | id=abc",
      "/v1/{id}                   | /v1/a%2Fb%20c              | id=a/b c",
      "/v1/{name=shelves/*}       | /v1/shelves/7              | name=shelves/7",
      "/v1/{name=shelves/*/b/*}   | /v1/shelves/1/b/2          | name=shelves/1/b/2",
      "/v1/{path=**}              | /v1/a/b%2Fc                | path=a/b%2Fc",
      "/v1/{path=**}              | /v1                        | path=",
      "/v1/{a}/x/{b=**}/end       | /v1/1/x/2/3/end            | a=1;b=2/3",
      "/v1/{name=*}:archive       | /v1/n1:archive             | name=n1",
      "/v1/{uuid}:custom:custom   | /v1/u1:custom:custom       | uuid=u1",
      "/v1/a:b:verb               | /v1/a:b:verb               | ''",
      "/v1/{a.b.c}                | /v1/deep                   | a.b.c=deep",
      "/v1/*/fixed                | /v1/any/fixed              | ''",
  })
  void matches(String template, String path, String expected) {
    Map<String, String> vars = PathTemplate.parse(template).match(path).orElseThrow();
    StringBuilder actual = new StringBuilder();
    vars.forEach((k, v) -> actual.append(actual.length() > 0 ? ";" : "").append(k).append('=').append(v));
    assertEquals(expected, actual.toString());
  }

  @ParameterizedTest(name = "{0} does not match {1}")
  @CsvSource(delimiter = '|', value = {
      "/v1/items           | /v1/other",
      "/v1/items           | /v1/items/extra",
      "/v1/{id}            | /v1",
      "/v1/{id}            | /v1//",
      "/v1/{name}:archive  | /v1/n1",
      "/v1/{name}          | /v1/n1/more",
      "/v1/{n=shelves/*}   | /v1/boxes/1",
  })
  void doesNotMatch(String template, String path) {
    assertTrue(PathTemplate.parse(template).match(path).isEmpty());
  }

  @ParameterizedTest
  @ValueSource(strings = {"v1/items", "/v1/{id", "/v1/{1id}", "/v1/**/x/**", "/v1/{a=}", "/v1/it*ms", "/v1/x:"})
  @DisplayName("invalid templates are rejected at build time")
  void invalidTemplates(String template) {
    assertThrows(IllegalArgumentException.class, () -> PathTemplate.parse(template));
  }

  @Test
  @DisplayName("malformed percent-encoding is reported, not silently matched")
  void malformedEncoding() {
    PathTemplate t = PathTemplate.parse("/v1/{id}");
    assertThrows(IllegalArgumentException.class, () -> t.match("/v1/%zz"));
    assertThrows(IllegalArgumentException.class, () -> t.match("/v1/%4"));
  }

  @Test
  @DisplayName("more specific templates sort first")
  void specificityOrder() {
    java.util.List<PathTemplate> templates = new java.util.ArrayList<>(java.util.List.of(
        PathTemplate.parse("/v1/{path=**}"),
        PathTemplate.parse("/v1/{id}"),
        PathTemplate.parse("/v1/me"),
        PathTemplate.parse("/v1/{id}:activate")));
    templates.sort(PathTemplate::compareSpecificity);
    assertEquals("[/v1/{id}:activate, /v1/me, /v1/{id}, /v1/{path=**}]", templates.toString());
  }

  @Test
  void fieldPathsAndVerb() {
    PathTemplate t = PathTemplate.parse("/v1/{parent=shelves/*}/books/{id}:move");
    assertEquals(java.util.List.of("parent", "id"), t.fieldPaths());
    assertEquals("move", t.verb());
  }
}
