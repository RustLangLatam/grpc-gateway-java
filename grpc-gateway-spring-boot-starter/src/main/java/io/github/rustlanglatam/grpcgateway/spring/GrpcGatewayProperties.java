package io.github.rustlanglatam.grpcgateway.spring;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.io.Resource;
import org.springframework.util.unit.DataSize;

/**
 * {@code grpc.gateway.*} settings.
 *
 * @param target gRPC target of the upstream, e.g. {@code dns:///orders:9090}; enables the auto-configured gateway
 * @param plaintext disable TLS towards the upstream
 * @param loadBalancingPolicy gRPC load-balancing policy across the addresses {@code target} resolves
 *     to, e.g. {@code round_robin}; unset keeps grpc-java's {@code pick_first} (one backend at a time)
 * @param descriptorSets {@code FileDescriptorSet} files ({@code protoc --include_imports --descriptor_set_out})
 * @param services fully-qualified proto service names to expose; empty exposes all
 * @param unboundMethods expose methods without {@code google.api.http} as {@code POST /pkg.Service/Method}
 * @param maxRequestSize request body limit
 * @param defaultTimeout deadline when the request has no {@code Grpc-Timeout} header
 * @param maxTimeout upper bound for every deadline, including client-supplied ones
 */
@ConfigurationProperties("grpc.gateway")
public record GrpcGatewayProperties(
    String target,
    @DefaultValue("false") boolean plaintext,
    String loadBalancingPolicy,
    List<Resource> descriptorSets,
    List<String> services,
    @DefaultValue("false") boolean unboundMethods,
    @DefaultValue("4MB") DataSize maxRequestSize,
    Duration defaultTimeout,
    Duration maxTimeout,
    @DefaultValue Json json) {

  /**
   * JSON mapping, defaults match grpc-gateway.
   *
   * @param emitUnpopulated print fields holding default values
   * @param discardUnknown ignore unknown fields in request bodies
   * @param useProtoNames print {@code snake_case} proto names instead of lowerCamelCase
   */
  public record Json(
      @DefaultValue("true") boolean emitUnpopulated,
      @DefaultValue("true") boolean discardUnknown,
      @DefaultValue("false") boolean useProtoNames) {}
}
