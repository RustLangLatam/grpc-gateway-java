# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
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

### Security
- Gateway-owned metadata keys cannot be forged through `Grpc-Metadata-*` headers.
- Client-side transport failures are reported without upstream addresses; `google.rpc.DebugInfo`
  details are stripped from error responses.
- `maxTimeout` caps client-supplied `Grpc-Timeout` values.
