package io.github.rustlanglatam.grpcgateway.netty;

import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerExpectContinueHandler;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Serves a {@link GrpcGateway} over HTTP/1.1 on Netty. Unlike the Servlet and JDK adapters, it sees
 * the connection close at any time, so the upstream call is cancelled as soon as the client leaves:
 *
 * <pre>{@code
 * new ServerBootstrap().group(boss, workers).channel(NioServerSocketChannel.class)
 *     .childHandler(new GrpcGatewayChannelInitializer(gateway, 4 << 20, executor))
 *     .bind(8080);
 * }</pre>
 */
public final class GrpcGatewayChannelInitializer extends ChannelInitializer<SocketChannel> {

  private final GrpcGateway gateway;
  private final int maxRequestBytes;
  private final Executor executor;

  /**
   * @param maxRequestBytes larger bodies get 413 before reaching the gateway
   * @param executor runs the blocking gateway calls off the event loop, e.g.
   *     {@code Executors.newVirtualThreadPerTaskExecutor()}
   */
  public GrpcGatewayChannelInitializer(GrpcGateway gateway, int maxRequestBytes, Executor executor) {
    this.gateway = Objects.requireNonNull(gateway, "gateway");
    this.maxRequestBytes = maxRequestBytes;
    this.executor = Objects.requireNonNull(executor, "executor");
  }

  @Override
  protected void initChannel(SocketChannel ch) {
    // ponytail: bodies are aggregated, so client streams start once the request is complete;
    // a streaming request decoder is needed for truly incremental uploads.
    ch.pipeline()
        .addLast(new HttpServerCodec())
        .addLast(new HttpServerExpectContinueHandler())
        .addLast(new HttpObjectAggregator(maxRequestBytes))
        .addLast(new GrpcGatewayHandler(gateway, executor));
  }
}
