package io.github.rustlanglatam.grpcgateway;

import io.grpc.Status;

/** A gateway-side failure, rendered to the client like an upstream gRPC error. */
public final class GatewayException extends RuntimeException {

  private final transient Status status; // not serialized: Status is not Serializable
  private final int httpStatus;

  public GatewayException(Status status) {
    this(status, HttpStatusMapper.toHttpStatus(status.getCode()));
  }

  public GatewayException(Status status, int httpStatus) {
    super(status.getDescription(), status.getCause());
    this.status = status;
    this.httpStatus = httpStatus;
  }

  public static GatewayException invalidArgument(String message, Throwable cause) {
    return new GatewayException(Status.INVALID_ARGUMENT.withDescription(message).withCause(cause));
  }

  public Status getStatus() {
    return status;
  }

  public int getHttpStatus() {
    return httpStatus;
  }
}
