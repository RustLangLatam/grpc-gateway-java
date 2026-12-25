package io.github.rustlanglatam.grpcgateway.spring;

import com.google.protobuf.util.JsonFormat;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.grpc.Channel;
import io.grpc.ManagedChannel;
import io.grpc.LoadBalancerRegistry;
import io.grpc.ManagedChannelBuilder;
import io.grpc.ServiceDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;

/**
 * Builds a {@link GrpcGateway} from {@code grpc.gateway.*} plus any {@link ServiceDescriptor} beans,
 * unless the application defines its own. {@link GrpcGatewayServletAutoConfiguration} exposes it.
 */
@AutoConfiguration
@ConditionalOnClass(GrpcGateway.class)
@EnableConfigurationProperties(GrpcGatewayProperties.class)
public class GrpcGatewayAutoConfiguration {

  @Bean(destroyMethod = "shutdown")
  @ConditionalOnMissingBean(name = "grpcGatewayChannel")
  @ConditionalOnProperty(prefix = "grpc.gateway", name = "target")
  public ManagedChannel grpcGatewayChannel(GrpcGatewayProperties props) {
    ManagedChannelBuilder<?> builder = ManagedChannelBuilder.forTarget(props.target());
    if (props.plaintext()) {
      builder.usePlaintext();
    }
    String policy = props.loadBalancingPolicy();
    if (policy != null) {
      if (LoadBalancerRegistry.getDefaultRegistry().getProvider(policy) == null) {
        // grpc-java would only fail on the first call; fail at startup instead.
        throw new IllegalArgumentException("unknown grpc.gateway.load-balancing-policy: " + policy);
      }
      builder.defaultLoadBalancingPolicy(policy);
    }
    return builder.build();
  }

  @Bean
  @ConditionalOnMissingBean
  @ConditionalOnProperty(prefix = "grpc.gateway", name = "target")
  public GrpcGateway grpcGateway(GrpcGatewayProperties props,
      @Qualifier("grpcGatewayChannel") Channel channel,
      ObjectProvider<ServiceDescriptor> services) {
    GrpcGateway.Builder b = GrpcGateway.builder()
        .channel(channel)
        .unboundMethods(props.unboundMethods())
        .maxRequestBytes(props.maxRequestSize().toBytes())
        .defaultTimeout(props.defaultTimeout())
        .maxTimeout(props.maxTimeout())
        .jsonPrinter(printer(props.json()))
        .jsonParser(props.json().discardUnknown() ? JsonFormat.parser().ignoringUnknownFields() : JsonFormat.parser());
    services.orderedStream().forEach(b::addService);
    for (Resource set : nonNull(props.descriptorSets())) {
      try (InputStream in = set.getInputStream()) {
        b.addDescriptorSet(in);
      } catch (IOException e) {
        throw new UncheckedIOException("cannot read grpc.gateway.descriptor-sets entry " + set, e);
      }
    }
    Set<String> only = Set.copyOf(nonNull(props.services()));
    if (!only.isEmpty()) {
      b.serviceFilter(only::contains);
    }
    return b.build();
  }

  private static JsonFormat.Printer printer(GrpcGatewayProperties.Json json) {
    JsonFormat.Printer p = JsonFormat.printer().omittingInsignificantWhitespace();
    if (json.emitUnpopulated()) {
      p = p.alwaysPrintFieldsWithNoPresence();
    }
    return json.useProtoNames() ? p.preservingProtoFieldNames() : p;
  }

  private static <T> List<T> nonNull(List<T> list) {
    return list == null ? List.of() : list;
  }
}
