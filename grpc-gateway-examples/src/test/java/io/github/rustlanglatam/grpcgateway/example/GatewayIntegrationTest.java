package io.github.rustlanglatam.grpcgateway.example;

import static io.github.rustlanglatam.grpcgateway.example.GatewayHarness.json;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.github.rustlanglatam.grpcgateway.example.v1.Book;
import io.github.rustlanglatam.grpcgateway.example.v1.LibraryServiceGrpc;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class GatewayIntegrationTest {

  private static GatewayHarness harness;

  @BeforeAll
  static void start() throws Exception {
    harness = new GatewayHarness(channel -> GrpcGateway.builder()
        .channel(channel)
        .addService(LibraryServiceGrpc.getServiceDescriptor())
        .unboundMethods(true)
        .maxRequestBytes(64 * 1024)
        .build());
  }

  @AfterAll
  static void stop() {
    harness.close();
  }

  private static HttpResponse<String> send(String method, String path, String body, String... headers) {
    return harness.send(method, path, body, headers);
  }

  @Nested
  @DisplayName("unary calls")
  class Unary {

    @Test
    @DisplayName("GET with multi-segment path variable returns the message as JSON")
    void getBook_existing_returnsJson() {
      HttpResponse<String> r = send("GET", "/v1/shelves/1/books/1", null);

      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(r.headers().firstValue("content-type")).hasValue("application/json");
      assertThat(r.headers().firstValue("grpc-metadata-x-served-by")).hasValue("library");
      JsonObject book = json(r);
      assertThat(book.get("title").getAsString()).isEqualTo("Dune");
      assertThat(book.get("pageCount").getAsInt()).isEqualTo(412);
      assertThat(book.get("genre").getAsString()).isEqualTo("FICTION");
      assertThat(book.has("author")).isTrue();
    }

    @Test
    @DisplayName("upstream NOT_FOUND maps to 404 with google.rpc.Status details")
    void getBook_missing_returnsStatusWithDetails() {
      HttpResponse<String> r = send("GET", "/v1/shelves/1/books/99", null);

      assertThat(r.statusCode()).isEqualTo(404);
      JsonObject status = json(r);
      assertThat(status.get("code").getAsInt()).isEqualTo(5);
      assertThat(status.get("message").getAsString()).contains("not found");
      JsonObject detail = status.getAsJsonArray("details").get(0).getAsJsonObject();
      assertThat(detail.get("@type").getAsString()).isEqualTo("type.googleapis.com/google.rpc.ErrorInfo");
      assertThat(detail.get("reason").getAsString()).isEqualTo("BOOK_NOT_FOUND");
    }

    @Test
    @DisplayName("unset message fields print as null, as Go's protojson EmitUnpopulated")
    void getBook_unsetMessageField_printsNull() {
      HttpResponse<String> r = send("GET", "/v1/shelves/1/books/1", null);

      assertThat(json(r).has("published")).isTrue();
      assertThat(json(r).get("published").isJsonNull()).isTrue();
    }

    @Test
    @DisplayName("response_body returns only the selected field")
    void getBookTitle_returnsField() {
      HttpResponse<String> r = send("GET", "/v1/shelves/1/books/1/title", null);

      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(r.body()).isEqualTo("\"Dune\"");
    }

    @Test
    @DisplayName("body field binding plus x-http-code status override")
    void createBook_bodyField_returns201() {
      HttpResponse<String> r = send("POST", "/v1/shelves/2/books", "{\"title\":\"New\",\"pageCount\":10}");

      assertThat(r.statusCode()).isEqualTo(201);
      assertThat(r.headers().firstValue("grpc-metadata-x-http-code")).isEmpty();
      assertThat(json(r).get("name").getAsString()).startsWith("shelves/2/books/");
    }

    @Test
    @DisplayName("upstream INVALID_ARGUMENT maps to 400")
    void createBook_invalid_returns400() {
      HttpResponse<String> r = send("POST", "/v1/shelves/2/books", "{}");

      assertThat(r.statusCode()).isEqualTo(400);
      assertThat(json(r).get("code").getAsInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("nested path variable merges into the body field")
    void updateBook_nestedPathVariable_merges() {
      HttpResponse<String> r = send("PATCH", "/v1/shelves/1/books/2", "{\"pageCount\":400}");

      assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
      assertThat(json(r).get("pageCount").getAsInt()).isEqualTo(400);
      assertThat(json(r).get("author").getAsString()).isEqualTo("Carl Sagan");
    }

    @Test
    @DisplayName("custom verb matches only its method; others get 501 like Go")
    void archiveBook_customVerb() {
      HttpResponse<String> ok = send("POST", "/v1/shelves/1/books/1:archive", "{}");
      HttpResponse<String> wrongMethod = send("PUT", "/v1/shelves/1/books/1:archive", "{}");

      assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
      assertThat(ok.body()).contains("archived");
      assertThat(wrongMethod.statusCode()).isEqualTo(501);
      assertThat(wrongMethod.headers().firstValue("allow").orElseThrow()).contains("POST");
      assertThat(json(wrongMethod).get("code").getAsInt()).isEqualTo(12);
    }

    @Test
    @DisplayName("additional binding with repeated enum and proto-name query parameters")
    void listBooks_queryParameters() {
      HttpResponse<String> r = send("GET", "/v1/books?genres=SCIENCE&page_size=5", null);

      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(json(r).getAsJsonArray("books")).hasSize(1);
      assertThat(r.body()).contains("Cosmos");
    }

    @Test
    @DisplayName("Empty response renders as {}")
    void deleteBook_returnsEmptyObject() {
      send("POST", "/v1/shelves/9/books", "{\"title\":\"Temp\"}");
      HttpResponse<String> list = send("GET", "/v1/shelves/9/books", null);
      String name = json(list).getAsJsonArray("books").get(0).getAsJsonObject().get("name").getAsString();

      HttpResponse<String> r = send("DELETE", "/v1/" + name, null);

      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(r.body()).isEqualTo("{}");
    }

    @Test
    @DisplayName("Accept: application/x-protobuf returns binary protobuf")
    void getBook_protobufAccept_returnsBinary() throws Exception {
      HttpResponse<byte[]> r = harness.sendBytes("GET", "/v1/shelves/1/books/1", null, "Accept", "application/x-protobuf");

      assertThat(r.headers().firstValue("content-type")).hasValue("application/x-protobuf");
      assertThat(Book.parseFrom(r.body()).getTitle()).isEqualTo("Dune");
    }

    @Test
    @DisplayName("Accept q-values decide between JSON and protobuf")
    void getBook_acceptQualityValues() {
      HttpResponse<String> r = send("GET", "/v1/shelves/1/books/1", null,
          "Accept", "application/json, application/x-protobuf;q=0.1");

      assertThat(r.headers().firstValue("content-type")).hasValue("application/json");
    }

    @Test
    @DisplayName("methods without annotations are exposed when unboundMethods is enabled")
    void unboundMethod_postsToServicePath() {
      HttpResponse<String> r = send("POST", "/example.v1.LibraryService/Unannotated", "{\"id\":\"u\"}");

      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(json(r).get("id").getAsString()).isEqualTo("u");
    }
  }

  @Nested
  @DisplayName("parameter binding")
  class Binding {

    @Test
    @DisplayName("query parameters cover scalars, enums, repeated, maps, nested, WKT, bytes and oneof")
    void echo_allQueryTypes() {
      HttpResponse<String> r = send("GET", "/v1/echo/abc%2Fdef?num=-42&flag=true&genre=SCIENCE&values=1&values=2"
          + "&labels%5Bk%5D=v&ts=2024-01-02T03:04:05Z&nested.value=x&nested.amount=7&ratio=1.5&blob=aGk%3D"
          + "&opt=o&a=z&unknown=ignored", null);

      assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
      JsonObject m = json(r);
      assertThat(m.get("id").getAsString()).isEqualTo("abc/def");
      assertThat(m.get("num").getAsString()).isEqualTo("-42");
      assertThat(m.get("flag").getAsBoolean()).isTrue();
      assertThat(m.get("genre").getAsString()).isEqualTo("SCIENCE");
      assertThat(m.getAsJsonArray("values").toString()).isEqualTo("[1,2]");
      assertThat(m.getAsJsonObject("labels").get("k").getAsString()).isEqualTo("v");
      assertThat(m.get("ts").getAsString()).isEqualTo("2024-01-02T03:04:05Z");
      assertThat(m.getAsJsonObject("nested").get("amount").getAsString()).isEqualTo("7");
      assertThat(m.get("ratio").getAsDouble()).isEqualTo(1.5);
      assertThat(m.get("blob").getAsString()).isEqualTo("aGk=");
      assertThat(m.get("opt").getAsString()).isEqualTo("o");
      assertThat(m.get("a").getAsString()).isEqualTo("z");
    }

    @Test
    @DisplayName("path variables win over query parameters for the same field")
    void echo_pathVariableNotOverriddenByQuery() {
      HttpResponse<String> r = send("GET", "/v1/echo/fromPath?id=fromQuery", null);

      assertThat(json(r).get("id").getAsString()).isEqualTo("fromPath");
    }

    @Test
    @DisplayName("body \"*\" ignores query parameters")
    void echo_bodyStar_ignoresQuery() {
      HttpResponse<String> r = send("POST", "/v1/echo?num=5", "{\"id\":\"x\",\"num\":\"3\"}");

      assertThat(json(r).get("num").getAsString()).isEqualTo("3");
    }

    @Test
    @DisplayName("invalid input is rejected with 400 INVALID_ARGUMENT")
    void invalidInput_returns400() {
      List<HttpResponse<String>> responses = List.of(
          send("GET", "/v1/echo/x?num=1&num=2", null),
          send("GET", "/v1/echo/x?num=abc", null),
          send("GET", "/v1/echo/x?a=1&b=2", null),
          send("GET", "/v1/echo/x?genre=NOPE", null),
          send("POST", "/v1/echo", "{not json"),
          send("GET", "/v1/echo/x", null, "Grpc-Timeout", "soon"));

      assertThat(responses).allSatisfy(r -> {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(json(r).get("code").getAsInt()).isEqualTo(3);
      });
    }

    @Test
    @DisplayName("bodies over the limit get 413")
    void oversizedBody_returns413() {
      HttpResponse<String> r = send("POST", "/v1/echo", "{\"id\":\"" + "x".repeat(70 * 1024) + "\"}");

      assertThat(r.statusCode()).isEqualTo(413);
      assertThat(json(r).get("code").getAsInt()).isEqualTo(8);
    }

    @Test
    @DisplayName("unknown paths get the JSON 404")
    void unknownPath_returns404() {
      HttpResponse<String> r = send("GET", "/v2/nothing", null);

      assertThat(r.statusCode()).isEqualTo(404);
      assertThat(json(r).get("message").getAsString()).isEqualTo("Not Found");
    }
  }

  @Nested
  @DisplayName("header mapping")
  class Headers {

    @Test
    @DisplayName("forwards Grpc-Metadata-*, permanent headers, authorization and X-Forwarded-*")
    void echo_forwardsHeaders() {
      HttpResponse<String> r = send("GET", "/v1/echo/h", null,
          "Grpc-Metadata-Custom", "c1",
          "Grpc-Metadata-Te", "smuggled",
          "Authorization", "Bearer t",
          "X-Forwarded-For", "10.0.0.1",
          "X-Not-Forwarded", "secret");

      JsonObject md = json(r).getAsJsonObject("metadata");
      assertThat(md.get("custom").getAsString()).isEqualTo("c1");
      assertThat(md.get("authorization").getAsString()).isEqualTo("Bearer t");
      assertThat(md.get("grpcgateway-authorization").getAsString()).isEqualTo("Bearer t");
      assertThat(md.get("x-forwarded-for").getAsString()).isEqualTo("10.0.0.1, 127.0.0.1");
      assertThat(md.get("x-forwarded-host").getAsString()).startsWith("127.0.0.1:");
      assertThat(md.has("grpcgateway-user-agent")).isTrue();
      assertThat(md.has("x-not-forwarded")).isFalse();
      assertThat(md.get("te")).isNull();
    }

    @Test
    @DisplayName("Grpc-Metadata-* cannot forge gateway-owned keys")
    void echo_rejectsSpoofedGatewayKeys() {
      HttpResponse<String> r = send("GET", "/v1/echo/s", null,
          "Grpc-Metadata-Authorization", "forged",
          "Grpc-Metadata-Grpcgateway-Cookie", "forged",
          "Grpc-Metadata-X-Forwarded-For", "6.6.6.6");

      JsonObject md = json(r).getAsJsonObject("metadata");
      assertThat(md.has("authorization")).isFalse();
      assertThat(md.has("grpcgateway-cookie")).isFalse();
      assertThat(md.get("x-forwarded-for").getAsString()).isEqualTo("127.0.0.1");
    }

    @Test
    @DisplayName("trailers are returned as Grpc-Trailer-* when the client sends TE: trailers")
    void trailers_whenRequested() {
      HttpResponse<String> with = send("GET", "/v1/shelves/1/books/1", null, "TE", "trailers");
      HttpResponse<String> without = send("GET", "/v1/shelves/1/books/1", null);

      assertThat(with.headers().firstValue("grpc-trailer-x-trailer-info")).hasValue("done");
      assertThat(without.headers().firstValue("grpc-trailer-x-trailer-info")).isEmpty();
    }
  }

  @Nested
  @DisplayName("Go grpc-gateway compatibility")
  class GoCompatibility {

    @Test
    @DisplayName("PATCH infers update_mask from the body, so listed fields are replaced and others kept")
    void updateBook_infersFieldMask() {
      HttpResponse<String> r = send("PATCH", "/v1/shelves/1/books/1", "{\"tags\":[]}");

      assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
      assertThat(json(r).getAsJsonArray("tags")).isEmpty();
      assertThat(json(r).get("title").getAsString()).isEqualTo("Dune");
    }

    @Test
    @DisplayName("repeated path variables take comma-separated values")
    void echo_repeatedPathVariable() {
      HttpResponse<String> r = send("GET", "/v1/echo/a/values/1,2,3", null);

      assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
      assertThat(json(r).getAsJsonArray("values").toString()).isEqualTo("[1,2,3]");
    }

    @Test
    @DisplayName("a form POST falls back to the GET binding with form fields as query parameters")
    void formPost_fallsBackToGet() {
      HttpResponse<String> r = send("POST", "/v1/echo/abc?flag=true", "num=7",
          "Content-Type", "application/x-www-form-urlencoded");

      assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
      assertThat(json(r).get("id").getAsString()).isEqualTo("abc");
      assertThat(json(r).get("num").getAsString()).isEqualTo("7");
      assertThat(json(r).get("flag").getAsBoolean()).isTrue();
    }

    @Test
    @DisplayName("an empty body opens a client stream with zero messages")
    void chat_emptyBody_isEmptyStream() {
      HttpResponse<String> r = send("POST", "/v1/chat", "");

      assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
      assertThat(r.body()).isEmpty();
    }
  }

  @Nested
  @DisplayName("streaming")
  class Streaming {

    @Test
    @DisplayName("server streaming returns newline-delimited {\"result\": ...} objects")
    void streamBooks_ndjson() {
      HttpResponse<String> r = send("GET", "/v1/shelves/1/books:stream", null);

      List<String> lines = r.body().lines().toList();
      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(lines).hasSizeGreaterThanOrEqualTo(2);
      assertThat(lines).allSatisfy(l -> assertThat(JsonParser.parseString(l).getAsJsonObject().has("result")).isTrue());
    }

    @Test
    @DisplayName("an error after the first message is sent as a final {\"error\": ...} line")
    void streamBooks_midStreamError() {
      HttpResponse<String> r = send("GET", "/v1/shelves/broken/books:stream", null);

      List<String> lines = r.body().lines().toList();
      JsonObject last = JsonParser.parseString(lines.get(lines.size() - 1)).getAsJsonObject();
      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(last.getAsJsonObject("error").get("code").getAsInt()).isEqualTo(15);
    }

    @Test
    @DisplayName("client streaming reads concatenated JSON objects from the body")
    void uploadBooks_clientStreaming() {
      HttpResponse<String> r = send("POST", "/v1/books:upload", "{\"title\":\"a\"}\n{\"title\":\"b\"}\n{\"title\":\"c\"}");

      assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
      assertThat(json(r).get("count").getAsInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("bidirectional streaming answers each request message")
    void chat_bidi() {
      HttpResponse<String> r = send("POST", "/v1/chat", "{\"text\":\"hi\"} {\"text\":\"yo\"}");

      assertThat(r.body().lines().toList()).containsExactly("{\"result\":{\"text\":\"HI\"}}", "{\"result\":{\"text\":\"YO\"}}");
    }

    @Test
    @DisplayName("HttpBody streams are written raw with their content type; ** keeps %2F encoded")
    void download_httpBody() {
      HttpResponse<String> r = send("GET", "/v1/files/docs/a%2Fb.txt", null);

      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(r.headers().firstValue("content-type")).hasValue("text/plain");
      assertThat(r.body()).isEqualTo("file docs/a%2Fb.txt\nsecond chunk\n");
    }
  }
}
