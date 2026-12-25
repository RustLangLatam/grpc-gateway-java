package io.github.rustlanglatam.grpcgateway.netty;

import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.FullHttpRequest;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** One per connection: requests are handed to the executor one at a time, keeping pipelined responses in order. */
final class GrpcGatewayHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

  private static final System.Logger LOG = System.getLogger(GrpcGatewayHandler.class.getName());

  private final GrpcGateway gateway;
  private final Executor executor;
  private CompletableFuture<Void> previous = CompletableFuture.completedFuture(null);

  GrpcGatewayHandler(GrpcGateway gateway, Executor executor) {
    super(false); // released by the worker once the exchange is done
    this.gateway = gateway;
    this.executor = executor;
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
    previous = previous.thenRunAsync(() -> serve(ctx, request), executor);
  }

  private void serve(ChannelHandlerContext ctx, FullHttpRequest request) {
    NettyExchange exchange = new NettyExchange(ctx.channel(), request);
    try {
      if (!request.decoderResult().isSuccess()) {
        exchange.setStatus(400);
      } else if (!gateway.handle(exchange)) {
        gateway.sendNotFound(exchange);
      }
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.ERROR, "gateway failure", e);
      ctx.close();
    } finally {
      exchange.finish();
      request.release();
    }
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    LOG.log(System.Logger.Level.DEBUG, "connection error", cause);
    ctx.close();
  }
}
