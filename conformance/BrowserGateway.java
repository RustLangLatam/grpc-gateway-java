import com.google.api.Http;
import com.google.gson.Gson;
import com.google.protobuf.util.JsonFormat;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.github.rustlanglatam.grpcgateway.JdkHttpHandler;
import io.grpc.ManagedChannelBuilder;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import org.yaml.snakeyaml.Yaml;

/**
 * Java gateway on :8080 for Go grpc-gateway's browser tests (examples/internal/browser). Like Go's
 * example gateway it serves the OpenAPI files under /openapiv2/ and answers CORS, since the test page
 * runs on another port. Args: descriptor set, service-config YAML, examplepb directory.
 */
public class BrowserGateway {
  static final String PKG = "grpc.gateway.examples.internal.proto.examplepb.";

  public static void main(String[] args) throws Exception {
    Map<String, Object> config = new Yaml().load(Files.readString(Path.of(args[1])));
    Http.Builder http = Http.newBuilder();
    JsonFormat.parser().merge(new Gson().toJson(config.get("http")), http);
    var channel = ManagedChannelBuilder.forTarget("localhost:9090").usePlaintext().build();
    var gateway = GrpcGateway.builder().channel(channel).addDescriptorSet(new FileInputStream(args[0]))
        .addHttpRules(http.build())
        .serviceFilter(Set.of(PKG + "EchoService", PKG + "ABitOfEverythingService")::contains).build();
    Path openapi = Path.of(args[2]).toRealPath();

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
    server.createContext("/openapiv2/", cors(exchange -> {
      Path file = openapi.resolve(exchange.getRequestURI().getPath().substring("/openapiv2/".length())).normalize();
      if (!file.startsWith(openapi) || !Files.isRegularFile(file)) {
        exchange.sendResponseHeaders(404, -1);
        return;
      }
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, Files.size(file));
      try (OutputStream out = exchange.getResponseBody()) {
        Files.copy(file, out);
      }
    }));
    server.createContext("/", cors(new JdkHttpHandler(gateway)));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    System.out.println("java browser gateway on :8080 with " + gateway.bindings().size() + " bindings");
  }

  /** Go's example gateway CORS: echo the origin, answer preflights for the usual methods and headers. */
  static HttpHandler cors(HttpHandler next) {
    return exchange -> {
      String origin = exchange.getRequestHeaders().getFirst("Origin");
      if (origin != null) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
        if (exchange.getRequestMethod().equals("OPTIONS")
            && exchange.getRequestHeaders().getFirst("Access-Control-Request-Method") != null) {
          exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type,Accept,Authorization");
          exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET,HEAD,POST,PUT,DELETE");
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
          return;
        }
      }
      next.handle(exchange);
    };
  }
}
