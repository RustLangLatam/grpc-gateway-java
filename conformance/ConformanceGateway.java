import com.google.api.Http;
import com.google.gson.Gson;
import com.google.protobuf.util.JsonFormat;
import io.github.rustlanglatam.grpcgateway.GrpcGateway;
import io.github.rustlanglatam.grpcgateway.netty.GrpcGatewayChannelInitializer;
import io.github.rustlanglatam.grpcgateway.servlet.GrpcGatewayServlet;
import io.grpc.ManagedChannelBuilder;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.Map;
import org.apache.catalina.startup.Tomcat;
import org.yaml.snakeyaml.Yaml;

/**
 * Java gateway (Servlet on Tomcat) on :8088 in front of the Go example gRPC server on :9090, registering
 * the same services as Go's examples/internal/gateway. Args: descriptor set, service-config YAML,
 * adapter ({@code servlet} on Tomcat, or {@code netty}).
 */
public class ConformanceGateway {
  static final String PKG = "grpc.gateway.examples.internal.proto.examplepb.";
  static final Set<String> SERVICES = Set.of(PKG + "EchoService", PKG + "UnannotatedEchoService", PKG + "StreamService",
      PKG + "ABitOfEverythingService", PKG + "FlowCombination", PKG + "ExcessBodyService", PKG + "NonStandardService",
      PKG + "ResponseBodyService");

  public static void main(String[] args) throws Exception {
    Map<String, Object> config = new Yaml().load(Files.readString(Path.of(args[1])));
    Http.Builder http = Http.newBuilder();
    JsonFormat.parser().merge(new Gson().toJson(config.get("http")), http);
    var channel = ManagedChannelBuilder.forTarget("localhost:9090").usePlaintext().build();
    var gateway = GrpcGateway.builder().channel(channel).addDescriptorSet(new FileInputStream(args[0]))
        .addHttpRules(http.build()).serviceFilter(SERVICES::contains).build();
    if (args.length > 2 && args[2].equals("netty")) {
      new ServerBootstrap().group(new NioEventLoopGroup(1), new NioEventLoopGroup())
          .channel(NioServerSocketChannel.class)
          .childHandler(new GrpcGatewayChannelInitializer(gateway, 4 << 20, Executors.newVirtualThreadPerTaskExecutor()))
          .bind(8088).sync();
      System.out.println("java gateway (netty) on :8088 with " + gateway.bindings().size() + " bindings");
      Thread.currentThread().join();
    }
    Tomcat tomcat = new Tomcat();
    tomcat.setBaseDir(Files.createTempDirectory("tomcat").toString());
    tomcat.setPort(8088);
    // Container settings, not gateway ones: Go's suite sends TRACE and unencoded [] in query strings.
    tomcat.getConnector().setAllowTrace(true);
    tomcat.getConnector().setProperty("relaxedQueryChars", "[]");
    var ctx = tomcat.addContext("", null);
    Tomcat.addServlet(ctx, "gateway", new GrpcGatewayServlet(gateway));
    ctx.addServletMappingDecoded("/", "gateway");
    Tomcat.addServlet(ctx, "healthz", new HttpServlet() {
      @Override
      protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
        resp.setStatus(200);
      }
    });
    ctx.addServletMappingDecoded("/healthz", "healthz");
    tomcat.start();
    System.out.println("java gateway (tomcat) on :8088 with " + gateway.bindings().size() + " bindings");
    tomcat.getServer().await();
  }
}
