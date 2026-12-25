package io.github.rustlanglatam.grpcgateway.netty;

import io.github.rustlanglatam.grpcgateway.GatewayExchange;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@link GatewayExchange} over one aggregated Netty request. Runs on a worker thread, never on the
 * event loop: every write waits for Netty, which gives the upstream stream its backpressure.
 */
final class NettyExchange implements GatewayExchange {

  private final Channel channel;
  private final FullHttpRequest request;
  private final String rawPath;
  private final String rawQuery;
  private final HttpHeaders responseHeaders = new DefaultHttpHeaders();
  private final List<ChannelFutureListener> closeListeners = new ArrayList<>();
  private Map<String, List<String>> headers;
  private Map<String, String> trailers;
  private int status = 200;
  private OutputStream body;

  NettyExchange(Channel channel, FullHttpRequest request) {
    this.channel = channel;
    this.request = request;
    String uri = request.uri();
    int q = uri.indexOf('?');
    this.rawPath = q < 0 ? uri : uri.substring(0, q);
    this.rawQuery = q < 0 ? null : uri.substring(q + 1);
  }

  @Override
  public String method() {
    return request.method().name().toUpperCase(Locale.ROOT);
  }

  @Override
  public String rawPath() {
    return rawPath.isEmpty() ? "/" : rawPath;
  }

  @Override
  public String rawQuery() {
    return rawQuery;
  }

  @Override
  public Map<String, List<String>> headers() {
    if (headers == null) {
      Map<String, List<String>> h = new LinkedHashMap<>();
      request.headers().forEach(e -> h.computeIfAbsent(e.getKey().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(e.getValue()));
      headers = h;
    }
    return headers;
  }

  @Override
  public String remoteAddress() {
    return channel.remoteAddress() instanceof InetSocketAddress a ? a.getAddress().getHostAddress() : null;
  }

  @Override
  public InputStream requestBody() {
    return new ByteBufInputStream(request.content());
  }

  @Override
  public void setStatus(int status) {
    this.status = status;
  }

  @Override
  public void setHeader(String name, String value) {
    responseHeaders.set(name, value);
  }

  @Override
  public boolean setTrailers(Map<String, String> trailers) {
    this.trailers = Map.copyOf(trailers);
    return true;
  }

  @Override
  public void onClientDisconnect(Runnable action) {
    ChannelFutureListener listener = f -> action.run();
    synchronized (closeListeners) {
      closeListeners.add(listener);
    }
    channel.closeFuture().addListener(listener);
  }

  @Override
  public OutputStream responseBody() throws IOException {
    if (body == null) {
      DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status), responseHeaders);
      if (status != 204 && status != 304) { // bodyless statuses must not announce a chunked body
        HttpUtil.setTransferEncodingChunked(head, true);
      }
      HttpUtil.setKeepAlive(head, HttpUtil.isKeepAlive(request));
      await(channel.writeAndFlush(head));
      body = new OutputStream() {
        @Override
        public void write(int b) throws IOException {
          write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
          if (len > 0) {
            await(channel.writeAndFlush(new DefaultHttpContent(Unpooled.copiedBuffer(b, off, len))));
          }
        }
      };
    }
    return body;
  }

  /** Ends the response (with trailers, if any) and stops watching for disconnects. */
  void finish() {
    synchronized (closeListeners) {
      closeListeners.forEach(channel.closeFuture()::removeListener);
      closeListeners.clear();
    }
    try {
      responseBody();
    } catch (IOException clientGone) {
      return;
    }
    LastHttpContent last = new DefaultLastHttpContent();
    if (trailers != null) {
      trailers.forEach(last.trailingHeaders()::set);
    }
    ChannelFuture done = channel.writeAndFlush(last);
    if (!HttpUtil.isKeepAlive(request)) {
      done.addListener(ChannelFutureListener.CLOSE);
    }
  }

  private static void await(ChannelFuture future) throws IOException {
    if (!future.awaitUninterruptibly().isSuccess()) {
      throw new IOException("HTTP client disconnected", future.cause());
    }
  }
}
