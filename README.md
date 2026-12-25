# gRPC Gateway for Java

[![Java](https://img.shields.io/badge/Java-17+-orange.svg?style=flat&logo=openjdk)](https://openjdk.org)
[![gRPC](https://img.shields.io/badge/gRPC--Java-1.86-blue.svg?style=flat&logo=grpc)](https://github.com/grpc/grpc-java)
[![Protobuf](https://img.shields.io/badge/Protobuf-4.33-green.svg?style=flat&logo=protocol-buffers)](https://github.com/protocolbuffers/protobuf)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.x-6DB33F.svg?style=flat&logo=springboot)](https://spring.io/projects/spring-boot)
[![Jakarta Servlet](https://img.shields.io/badge/Jakarta_Servlet-6.0-blue.svg?style=flat)](https://jakarta.ee/specifications/servlet/)
[![License](https://img.shields.io/badge/license-Apache_2.0-blue.svg)](LICENSE)

> **⚠️ WARNING: Work In Progress ⚠️**
>
> This project is under **active development** and intended for **testing and experimentation**.
> It has **NOT** been verified in production environments. Breaking changes may occur at any time.

A reverse proxy that translates a RESTful HTTP/JSON API into gRPC, driven by the `google.api.http`
annotations in your `.proto` files. Your Protocol Buffers stay the single source of truth.

> **Note:** This is a Java implementation of the Go [grpc-gateway](https://github.com/grpc-ecosystem/grpc-gateway)
> and a sibling of [grpc-gateway-rust](https://github.com/RustLangLatam/grpc-gateway-rust). It keeps the same
> HTTP contract (paths, JSON mapping, error bodies, headers), so clients cannot tell the implementations apart.

---

## 📖 Table of Contents

- [Introduction](#introduction)
- [Features](#features)
- [Architecture](#architecture)
- [Prerequisites](#prerequisites)
- [Getting Started](#getting-started)
- [Framework Integration](#framework-integration)
- [HTTP Mapping Reference](#http-mapping-reference)
- [Configuration](#configuration)
- [Examples](#examples)
- [Go Conformance](#go-conformance)
- [Roadmap](#roadmap)
- [Contributing](#contributing)
- [License](#license)

---

## Introduction

`grpc-gateway-java` reads your gRPC service definitions and exposes every method that has a
`google.api.http` annotation as an HTTP/JSON endpoint. It forwards each call to the upstream gRPC
server.

Unlike the Go and Rust versions, **no code generation step is needed**. Java protobuf descriptors
carry the HTTP annotations when the program runs, so the gateway builds its routes and transcodes
messages with `DynamicMessage` and `JsonFormat`. You can feed it:

- **generated stubs**: `LibraryServiceGrpc.getServiceDescriptor()`, or
- **a descriptor set** (`protoc --include_imports --descriptor_set_out=api.pb`). With this, a Java
  gateway can proxy services written in Go, Rust, Python or any other language, without their Java
  classes.

This helps you:
- **Design API first**: Protocol Buffers are the single source of truth.
- **Support any client**: browsers, mobile apps and scripts call plain HTTP/JSON.
- **Skip the boilerplate**: you write no controllers, DTOs or mappers.

## Features

- **JSON transcoding** with the protobuf JSON mapping (lowerCamelCase names, enums as strings,
  well-known types, `int64` as strings), using the same defaults as grpc-gateway: unpopulated
  fields are printed, unset message fields as `null` like Go's `protojson`.
- **Full `google.api.http` support**: `get`/`put`/`post`/`delete`/`patch`/`custom`, `body: "*"`,
  `body: "field"`, `response_body`, `additional_bindings`, custom verbs (`:archive`) and nested path
  variables (`{book.name=shelves/*/books/*}`, `{path=**}`). Rules can also come from a gRPC service
  config (the `http:` section of the YAML used by Go's `grpc_api_configuration`).
- **Go grpc-gateway compatible**: Go's own integration suite passes 29/29 on the Netty adapter and
  28/29 on Servlet (see [Go Conformance](#go-conformance)). Covered behaviour includes `update_mask` inferred from `PATCH` bodies, the
  form-`POST` fallback for long `GET` queries and real HTTP trailers.
- **Query parameters**: scalars, enums, repeated fields, maps (`labels[key]=value`), nested messages
  (`filter.author=x`), well-known types (`ts=2024-01-02T03:04:05Z`) and `oneof` validation.
- **All four RPC types**: unary, server streaming, client streaming and bidirectional streaming,
  with newline-delimited JSON. Flow control requests one upstream message at a time, and a stream
  is cancelled as soon as a write to a disconnected HTTP client fails.
- **`google.api.HttpBody`** for raw uploads and streamed downloads.
- **Rich errors**: `google.rpc.Status` JSON bodies, including `details` such as `ErrorInfo`, and
  gRPC codes mapped to HTTP statuses.
- **Content negotiation**: send `Accept: application/x-protobuf` to receive binary protobuf.
- **Secure defaults**: request-size limit (4 MiB); header allow-list (hop-by-hop and reserved
  `grpc-*` headers are never forwarded, and `Grpc-Metadata-*` cannot forge `authorization`,
  `grpcgateway-*` or `x-forwarded-*`); upstream addresses and `DebugInfo` stack traces never reach
  clients.
- **Deadlines**: the `Grpc-Timeout` request header is honoured, capped by an optional maximum,
  with an optional default.
- **Fails fast**: invalid templates, unknown fields and duplicate bindings are rejected when the
  gateway is built, not at request time.
- **Framework-neutral core**: adapters for the Jakarta Servlet API (Spring MVC, Quarkus, Micronaut,
  Tomcat, Jetty, Undertow), Netty and the JDK's built-in HTTP server, plus a Spring Boot starter.

## Architecture

| Module | Description |
|--------|-------------|
| **[`grpc-gateway-core`](grpc-gateway-core)** | Routing, path templates, transcoding, header mapping and gRPC invocation. Depends only on gRPC and protobuf. Includes `JdkHttpHandler` for a dependency-free standalone server. |
| **[`grpc-gateway-servlet`](grpc-gateway-servlet)** | `GrpcGatewayFilter` (serves gateway routes and passes every other request down the chain) and `GrpcGatewayServlet` (standalone). |
| **[`grpc-gateway-netty`](grpc-gateway-netty)** | `GrpcGatewayChannelInitializer` for a standalone Netty HTTP/1.1 server. Cancels upstream calls the moment a client disconnects. |
| **[`grpc-gateway-spring-boot-starter`](grpc-gateway-spring-boot-starter)** | Auto-configuration that builds the gateway from `grpc.gateway.*` properties and registers the filter. |
| **[`grpc-gateway-examples`](grpc-gateway-examples)** | A sample library service, a Spring Boot gateway and the end-to-end test suite. |

### Request Flow

```mermaid
graph LR
    Client[HTTP Client] --> Adapter["Adapter (Servlet Filter / JDK HttpServer)"]
    Adapter --> Router[Route matching]
    Router -->|path + query + body| Transcoder["Transcoder (JSON / protobuf → DynamicMessage)"]
    Transcoder --> Call[ClientCall]
    Call -->|HTTP/2| Upstream[Upstream gRPC Service]
    Upstream -->|messages, headers, trailers| Call
    Call --> Response["HTTP response (JSON / NDJSON / HttpBody)"]
```

## Prerequisites

- **Java 17+** (Java 21 recommended so request threads can be virtual threads).
- **Maven 3.8+** or Gradle.
- Your `.proto` files import `google/api/annotations.proto`. The definitions ship in
  `com.google.api.grpc:proto-google-common-protos`, which the gateway already depends on.

## Getting Started

### 1. Annotate your service

```protobuf
syntax = "proto3";
package example.v1;

import "google/api/annotations.proto";

service LibraryService {
  rpc GetBook(GetBookRequest) returns (Book) {
    option (google.api.http) = {get: "/v1/{name=shelves/*/books/*}"};
  }
  rpc CreateBook(CreateBookRequest) returns (Book) {
    option (google.api.http) = {post: "/v1/{parent=shelves/*}/books" body: "book"};
  }
}
```

### 2. Add the dependency

For Spring Boot, from Maven Central once a version is released:

```xml
<dependency>
  <groupId>io.github.rustlanglatam</groupId>
  <artifactId>grpc-gateway-spring-boot-starter</artifactId>
  <version>0.1.0</version>
</dependency>
```

To use a tag or commit right away, use [JitPack](https://jitpack.io/#RustLangLatam/grpc-gateway-java):
add the `https://jitpack.io` repository and depend on
`com.github.RustLangLatam.grpc-gateway-java:grpc-gateway-spring-boot-starter:<tag or commit>`.
`mvn install` in a clone gives you `0.1.0-SNAPSHOT` in your local repository. Release steps are in
[RELEASING.md](RELEASING.md).

For any other stack, use `grpc-gateway-core` (and `grpc-gateway-servlet` if you run in a servlet
container), plus a gRPC transport such as `io.grpc:grpc-netty-shaded`.

### 3. Point it at your gRPC server

**Spring Boot** (`application.yml`):

```yaml
grpc:
  gateway:
    target: dns:///library-service:9090
    plaintext: true
    descriptor-sets:
      - classpath:api.pb          # or expose io.grpc.ServiceDescriptor beans
    default-timeout: 10s
```

Or register generated services as beans:

```java
@Bean
ServiceDescriptor libraryService() {
  return LibraryServiceGrpc.getServiceDescriptor();
}
```

**Plain Java** (no framework):

```java
ManagedChannel channel = ManagedChannelBuilder.forTarget("localhost:9090").usePlaintext().build();

GrpcGateway gateway = GrpcGateway.builder()
    .channel(channel)
    .addService(LibraryServiceGrpc.getServiceDescriptor())
    .defaultTimeout(Duration.ofSeconds(10))
    .build();

HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
server.createContext("/", new JdkHttpHandler(gateway));
server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
server.start();
```

### 4. Call it

```bash
curl http://localhost:8080/v1/shelves/1/books/1
# {"name":"shelves/1/books/1","title":"Dune","author":"Frank Herbert","pageCount":412,...}

curl -X POST http://localhost:8080/v1/shelves/1/books -d '{"title":"Neuromancer"}'
```

## Framework Integration

The core API is a single call, `GrpcGateway.handle(GatewayExchange)`, which returns `false` when
no route matches. Each adapter only implements `GatewayExchange`.

| Framework | How |
|-----------|-----|
| **Spring Boot (MVC)** | Add the starter. `GrpcGatewayFilter` is registered automatically and shares the server with your controllers, Spring Security and Actuator. Define your own `GrpcGateway` bean to take full control. |
| **Quarkus** | Add `quarkus-undertow` and register `new GrpcGatewayFilter(gateway)` from a CDI producer or a `@WebFilter` subclass. |
| **Micronaut** | Use `micronaut-servlet` (Tomcat, Jetty or Undertow) and register `GrpcGatewayFilter`. |
| **Tomcat / Jetty / Undertow** | Register `GrpcGatewayFilter` or `GrpcGatewayServlet` programmatically. |
| **Netty** | `grpc-gateway-netty`: add `new GrpcGatewayChannelInitializer(gateway, maxRequestBytes, executor)` as the `childHandler` of a `ServerBootstrap`. |
| **No framework** | `JdkHttpHandler` on `com.sun.net.httpserver.HttpServer`. |

Custom adapters (Vert.x, Helidon, ...) need about 60 lines: see `ServletExchange`.

**Client disconnects.** Servlet containers (tested on Tomcat 10.1 and Jetty 12, sync and async) and
the JDK server only notice a closed connection when they write to it. So a unary call whose client
leaves keeps running until it completes or reaches its deadline; streams stop at their next write.
The Netty adapter watches the connection and cancels the upstream call immediately. It costs
something: it reads the whole request body before calling upstream, so a client stream starts only
once the client has sent everything. Use it, or set `max-timeout`, where abandoned long calls are costly.

## HTTP Mapping Reference

### Request binding

| Source | Rule |
|--------|------|
| Path variables | Bound to the named field (`{book.name=...}` sets `book.name`). Single-segment variables are fully percent-decoded; multi-segment ones (`**`, `shelves/*`) keep `%2F`. |
| Body | `body: "*"` maps the whole request; `body: "field"` maps one field. Content types `application/json` or `application/x-protobuf`. Path variables are merged on top. |
| Query parameters | Used only when the body is not `"*"`. Proto names and JSON names are accepted. Parameters naming a field already bound by the path or body, and unknown parameters, are ignored. |
| Repeated path variables | `/v1/items/{ids}` with `/v1/items/1,2,3` sets `ids = [1, 2, 3]`. |
| `PATCH` field masks | With `body: "field"` and exactly one `google.protobuf.FieldMask` field, an empty mask is filled from the keys present in the JSON body. |
| Form fallback | A `POST` with `Content-Type: application/x-www-form-urlencoded` on a path that only has a `GET` binding runs that binding, with the form fields as query parameters. `X-HTTP-Method-Override` selects another method. |
| Streaming requests | Client and bidirectional streams read a sequence of JSON objects from the body (newline-delimited or concatenated). An empty body is a stream of zero messages. |

### Response mapping

| Case | Body |
|------|------|
| Unary | The response message (or its `response_body` field) as JSON, `200` by default. The server can override the status by sending an `x-http-code` header. |
| Server streaming | Newline-delimited JSON: `{"result": {...}}` per message, then `{"error": {...}}` if the stream fails after it has started. |
| `google.api.HttpBody` | Raw bytes with the message's `content_type`. Streams are written chunk by chunk, each followed by `\n` and ended by an `{"error": ...}` line on failure, as in Go. |
| Errors | `{"code": 5, "message": "...", "details": [...]}` (`google.rpc.Status`). |

### Status codes

| gRPC | HTTP | gRPC | HTTP |
|------|------|------|------|
| `OK` | 200 | `RESOURCE_EXHAUSTED` | 429 |
| `CANCELLED` | 499 | `FAILED_PRECONDITION` | 400 |
| `UNKNOWN` | 500 | `ABORTED` | 409 |
| `INVALID_ARGUMENT` | 400 | `OUT_OF_RANGE` | 400 |
| `DEADLINE_EXCEEDED` | 504 | `UNIMPLEMENTED` | 501 |
| `NOT_FOUND` | 404 | `INTERNAL` | 500 |
| `ALREADY_EXISTS` | 409 | `UNAVAILABLE` | 503 |
| `PERMISSION_DENIED` | 403 | `DATA_LOSS` | 500 |
| `UNAUTHENTICATED` | 401 | | |

Gateway-side errors: no route → `404`; a path bound only to other HTTP methods → `501`
(`UNIMPLEMENTED`, as in Go) with an `Allow` header; oversized body → `413`. `UNAUTHENTICATED`
responses carry a `WWW-Authenticate` header.

### Headers

| Direction | Rule |
|-----------|------|
| HTTP → gRPC | `Grpc-Metadata-Foo` → `foo`; IANA permanent headers (`Accept`, `Cookie`, `User-Agent`, ...) → `grpcgateway-<name>`; `Authorization` → `authorization`; `X-Forwarded-For` / `X-Forwarded-Host` are added. `-Bin` headers are base64-decoded. Other headers, hop-by-hop headers and reserved `grpc-*` keys are dropped. |
| gRPC → HTTP | Response headers → `Grpc-Metadata-<key>`; trailers → `Grpc-Trailer-<key>` when the request sends `TE: trailers`. The Servlet adapter sends them as real HTTP trailers; the JDK adapter, which cannot, sends them as headers. |
| Deadline | `Grpc-Timeout: 500m` (units `H M S m u n`) sets the upstream deadline. |

Replace the incoming rule with `GrpcGateway.builder().headerMapper(name -> ...)`.

## Configuration

| Builder method | Property (`grpc.gateway.*`) | Default |
|----------------|-----------------------------|---------|
| `channel(Channel)` | `target`, `plaintext` | — / `false` (TLS) |
| (channel) `defaultLoadBalancingPolicy` | `load-balancing-policy` | grpc-java's `pick_first` |
| `addService(...)` | `ServiceDescriptor` beans | — |
| `addDescriptorSet(InputStream)` | `descriptor-sets` | — |
| `addHttpRules(com.google.api.Http)` | — | annotations only |
| `serviceFilter(Predicate)` | `services` | all services |
| `unboundMethods(boolean)` | `unbound-methods` | `false` |
| `maxRequestBytes(long)` | `max-request-size` | `4MB` |
| `defaultTimeout(Duration)` | `default-timeout` | none |
| `maxTimeout(Duration)` | `max-timeout` | none (set it for public endpoints) |
| `jsonPrinter(...)` / `jsonParser(...)` | `json.emit-unpopulated`, `json.discard-unknown`, `json.use-proto-names` | `true`, `true`, `false` |

`addService(descriptor, channel)` sends one service to a different upstream.

### Load balancing

Out of the box, all gateway traffic goes to **one** gRPC backend, even if `target` resolves to ten.
That is grpc-java's default policy, `pick_first`. The gateway does no balancing of its own: every
call goes through the `Channel` it was given, just as the Go gateway relies on grpc-go. To spread
calls, resolve every backend and pick `round_robin`:

```yaml
grpc:
  gateway:
    target: dns:///orders-headless.shop.svc.cluster.local:9090  # Kubernetes: a headless Service
    load-balancing-policy: round_robin
```

On Kubernetes the headless Service matters. A `ClusterIP` Service balances TCP connections, not
requests, and gRPC keeps one HTTP/2 connection open for a long time, so every call would reach the
same pod.

`round_robin` over DNS has a catch: grpc-java resolves the name again only when a connection fails.
Pods added by a scale-up get no traffic until then. Set `maxConnectionAge` on the gRPC servers
(`ServerBuilder.maxConnectionAge(...)`) so connections are recycled and the gateway re-resolves.
Without it, the load stays on the pods that existed at startup.

An unknown policy name stops the application at startup. For xDS, a custom `NameResolver` or health
checking, define your own `ManagedChannel` bean named `grpcGatewayChannel`, or pass any `Channel`
to `GrpcGateway.builder().channel(...)`.

In front of the gateway, nothing special is needed: it keeps no state between requests, and each
stream lives in one HTTP request. Replicas can therefore sit behind any HTTP load balancer, without
sticky sessions.

### Security notes

- Routes are tried most-specific first (custom verbs, then literal segments, then `*`, then `**`),
  so `/v1/users/me` wins over `/v1/users/{id}` regardless of declaration order.
- Like grpc-gateway, request bodies are parsed as JSON whatever their `Content-Type`. If upstream
  services trust forwarded cookies, enable CSRF protection and CORS in your framework (Spring Security, ...).
- Request threads block on the upstream call. Except on the Netty adapter, a unary call whose
  client disconnects keeps running until it completes or hits its deadline. Set `max-timeout` on
  public endpoints, and prefer virtual threads (`spring.threads.virtual.enabled=true`).

## Examples

The [`grpc-gateway-examples`](grpc-gateway-examples) module contains a library service that
exercises every feature: path and query binding, `response_body`, custom verbs, all streaming
types, `HttpBody` downloads, rich errors and header mapping.

```bash
mvn install -DskipTests

# Start each command in its own terminal, one after the other (both compile the same module).
# Terminal 1: the gRPC server on :9090
mvn -pl grpc-gateway-examples exec:java -Dexec.mainClass=io.github.rustlanglatam.grpcgateway.example.ExampleGrpcServer

# Terminal 2: the Spring Boot gateway on :8080
mvn -pl grpc-gateway-examples spring-boot:run

curl 'http://localhost:8080/v1/books?genres=SCIENCE'
curl http://localhost:8080/v1/shelves/1/books:stream
curl -X POST http://localhost:8080/v1/chat -d '{"text":"hi"} {"text":"there"}'
```

The test suite (`mvn test`) starts real gRPC servers and drives the gateway over HTTP, through both
the JDK adapter and Spring Boot.

## Go Conformance

| Adapter | Tests of Go's suite passed |
|---------|----------------------------|
| Netty (`grpc-gateway-netty`) | **29 / 29** |
| Servlet on Tomcat (`grpc-gateway-servlet`) | 28 / 29 |

These are the tests of the
[Go integration suite](https://github.com/grpc-ecosystem/grpc-gateway/tree/main/examples/internal/integration),
unchanged. Go's example gRPC server is the upstream, Go's tests are the client, and this gateway
sits between them in place of Go's. Servlet fails `TestExcessBody`: it expects the upstream call to
be cancelled while a disconnected client is still waiting for a unary response, which Servlet
containers cannot detect (see [Client disconnects](#framework-integration)).

To reproduce it (needs `go` and `git`):

```bash
mvn install -DskipTests && ./conformance/run.sh   # ADAPTERS="servlet netty" by default
./conformance/browser.sh                          # Go's browser tests; needs node, PAGE_PORT if :8000 is taken
```

The script:

1. clones grpc-gateway at a pinned commit;
2. compiles its example protos into a descriptor set (`a_bit_of_everything`, `echo_service`,
   `flow_combination`, `stream`, `response_body_service`, `non_standard_names`, `excess_body`, ...);
3. loads the YAML-only rules of `UnannotatedEchoService`;
4. runs the suite once per adapter.

Go's suite covers only the 8 example services that have a Go server. The other 17 services of
`examples/internal/proto` (`WrappersService`, `OpaqueEcommerceService`, `Camel_Case_service`,
`GenerateUnboundMethodsEchoService`, the visibility, OpenAPI-merge and template services, ...) have
no server and no HTTP tests in Go: most of them exist to test Go's OpenAPI generator. Neither does
`examples/internal/helloworld`, whose path variables are wrapper types (`/say/int64val/{int64Val}`).
After the suite, the script runs `conformance/GoExamples.java` on these 18:

- an echo server built from the descriptors answers every method;
- each of their 43 bindings gets a real HTTP request built from its template, and the values sent
  in the path must come back;
- value-level checks cover every wrapper type as a body (`"foo"`, `-5`, `"18446744073709551615"`,
  ...) and as a path variable, the opaque API's nested path variables, body fields and three kinds
  of stream, enum path variables by name and by number, and unbound methods.

Writing it found two differences from Go, both fixed: a missing proto2 `required` field in the body
returned 500 instead of 400, and an unknown enum name in a path or query parameter was dropped
instead of rejected with 400. What it does not check is Go's own output for these services, since
Go has no server for them to compare against.

`conformance/browser.sh` runs the rest of `examples/`: the browser tests of
`examples/internal/browser`, where the JavaScript `swagger-client` calls the gateway from Chromium
(through Playwright), across origins, with the OpenAPI files Go generates.
`conformance/BrowserGateway.java` serves those files and answers CORS around the JDK adapter, as
Go's example gateway does. All 8 tests pass; Go's spec file disables the other 2. They found a
third difference, also fixed: `JsonFormat` leaves unset message fields out, where Go prints `null`,
and these tests compare whole objects.

CI runs all of this on every push. It fails on any failure other than the known Servlet one.

## Roadmap

- [ ] OpenAPI (v2/v3) document generation from the same descriptors.
- [ ] Reactive adapter (Spring WebFlux / Vert.x) with non-blocking backpressure.
- [ ] WebSocket transport for full-duplex bidirectional streaming.
- [x] Field-mask support for `PATCH` bodies (`update_mask` filled from the JSON keys).
- [x] Cancel calls as soon as the client disconnects (Netty adapter; 29/29 on Go's suite).
- [ ] `grpc.gateway.http-rules` property in the Spring Boot starter for service-config YAML.
- [ ] First release on Maven Central (publishing is set up, see [RELEASING.md](RELEASING.md)).
- [ ] Benchmarks against the Go and Rust implementations.

## Contributing

Contributions are welcome!

1. Fork the repository.
2. Create a feature branch.
3. Add tests for your change.
4. Run `mvn verify`.
5. Open a Pull Request.

## License

Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).
