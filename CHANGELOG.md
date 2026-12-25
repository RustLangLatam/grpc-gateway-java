# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed
- **Core:** a request missing a proto2 `required` field is rejected with 400 `INVALID_ARGUMENT`, as
  in Go, instead of failing with 500.
- **Core:** an unknown enum name in a path or query parameter is rejected with 400, as in Go, instead
  of being dropped silently. Unknown names in JSON bodies are still ignored, as Go's `DiscardUnknown`.
- **Core:** the `WWW-Authenticate` header, copied from an upstream `UNAUTHENTICATED` description,
  drops control characters (CR and LF included) and replaces characters outside Latin-1, so upstream
  text cannot split the response or break header encoding.
- **Core:** unset message fields (and proto2 optional scalars) print as `null` when unpopulated
  fields are printed, as Go's `protojson` with `EmitUnpopulated`. `JsonFormat` left them out.

### Added
- **Conformance:** `conformance/GoExamples.java` checks every binding of the 18 Go example services
  that Go's integration suite does not cover (helloworld included), against an echo server built
  from the descriptors, and `conformance/browser.sh` runs Go's browser tests (`swagger-client` in
  Chromium through Playwright).
- **Core:** runtime HTTP/JSON to gRPC transcoding from protobuf descriptors (generated stubs or
  `FileDescriptorSet`), with no code generation step.
- **Core:** full `google.api.http` support: all verbs, `custom`, `body`, `response_body`,
  `additional_bindings`, custom verbs, nested and multi-segment path variables.
- **Core:** query parameter binding for scalars, enums, repeated fields, maps, nested messages and
  well-known types.
- **Core:** unary, server, client and bidirectional streaming over newline-delimited JSON, with
  flow control and cancellation when the client disconnects.
- **Core:** `google.api.HttpBody` uploads and streamed downloads; `application/x-protobuf` responses.
- **Core:** `google.rpc.Status` error bodies with details, gRPC-to-HTTP status mapping, `x-http-code` override.
- **Core:** header mapping compatible with grpc-gateway, `Grpc-Timeout` deadlines, request size limit.
- **Core:** `JdkHttpHandler` adapter for `com.sun.net.httpserver.HttpServer`.
- **Servlet:** `GrpcGatewayFilter` and `GrpcGatewayServlet` for Jakarta Servlet 6 containers.
- **Spring Boot:** starter with `grpc.gateway.*` properties and auto-registered filter.
- **Core:** Go grpc-gateway compatibility, checked with Go's integration suite (`conformance/run.sh`,
  28/29): `addHttpRules` for service-config rules, `update_mask` inferred on `PATCH`, repeated path
  variables, verbs containing `:`, form-`POST` fallback and `X-HTTP-Method-Override`,
  `WWW-Authenticate` on `UNAUTHENTICATED`, empty client streams, and `"details": []` in error bodies.
- **Netty:** new `grpc-gateway-netty` module (`GrpcGatewayChannelInitializer`) that cancels the
  upstream call as soon as the client disconnects; passes all 29 tests of Go's suite.
- **Spring Boot:** `grpc.gateway.load-balancing-policy` (e.g. `round_robin`), validated at startup.
- **Core:** `GatewayExchange.onClientDisconnect` hook for adapters that can detect disconnects.
- **Servlet:** real HTTP trailers for `Grpc-Trailer-*` (`GatewayExchange.setTrailers`).

- **Build:** Maven Central publishing on `v*` tags (`-Prelease`: sources, javadoc, GPG, Central
  Portal) and JitPack builds (`jitpack.yml`); see `RELEASING.md`.

### Changed
- A path bound only to other HTTP methods returns `501` (`UNIMPLEMENTED`), as in Go, instead of `405`.
- `HttpBody` stream chunks are followed by `\n`, and failing `HttpBody` streams end with an
  `{"error": ...}` line, as in Go.
- Client-streaming bindings no longer require `body: "*"`.

### Security
- Gateway-owned metadata keys cannot be forged through `Grpc-Metadata-*` headers.
- Client-side transport failures are reported without upstream addresses; `google.rpc.DebugInfo`
  details are stripped from error responses.
- `maxTimeout` caps client-supplied `Grpc-Timeout` values.
