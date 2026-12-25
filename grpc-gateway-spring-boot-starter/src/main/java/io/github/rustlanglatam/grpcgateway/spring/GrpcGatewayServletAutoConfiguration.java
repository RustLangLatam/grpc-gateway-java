package io.github.rustlanglatam.grpcgateway.spring;

import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.github.rustlanglatam.grpcgateway.servlet.GrpcGatewayFilter;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;

/**
 * Registers {@link GrpcGatewayFilter} in servlet web applications. Kept apart from
 * {@link GrpcGatewayAutoConfiguration} so non-servlet applications never load servlet types.
 */
@AutoConfiguration(after = GrpcGatewayAutoConfiguration.class)
@ConditionalOnClass(name = "jakarta.servlet.Filter")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(GrpcGateway.class)
public class GrpcGatewayServletAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public GrpcGatewayFilter grpcGatewayFilter(GrpcGateway gateway) {
    return new GrpcGatewayFilter(gateway);
  }
}
