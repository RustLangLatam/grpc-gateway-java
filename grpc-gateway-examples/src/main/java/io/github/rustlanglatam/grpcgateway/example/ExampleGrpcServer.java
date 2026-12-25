package io.github.rustlanglatam.grpcgateway.example;

import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import java.io.IOException;

/** Runs the example gRPC service on port 9090 (override with the first argument). */
public final class ExampleGrpcServer {

  private ExampleGrpcServer() {}

  public static Server start(int port) throws IOException {
    return Grpc.newServerBuilderForPort(port, InsecureServerCredentials.create())
        .addService(ServerInterceptors.intercept(new LibraryService(), new MetadataInterceptor()))
        .build()
        .start();
  }

  public static void main(String[] args) throws IOException, InterruptedException {
    Server server = start(args.length > 0 ? Integer.parseInt(args[0]) : 9090);
    System.out.println("gRPC server listening on " + server.getPort());
    server.awaitTermination();
  }
}
