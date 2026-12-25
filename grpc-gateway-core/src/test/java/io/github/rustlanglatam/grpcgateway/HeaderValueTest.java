package io.github.rustlanglatam.grpcgateway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class HeaderValueTest {

  @Test
  @DisplayName("upstream text cannot split the response or break header encoding")
  void headerValue_dropsControlCharactersAndReplacesNonLatin1() {
    assertEquals("badSet-Cookie: x=1 ?? ñ", GrpcGateway.headerValue("bad\r\nSet-Cookie: x=1 令牌 ñ"));
  }

  @Test
  @DisplayName("plain values pass unchanged")
  void headerValue_keepsPlainText() {
    assertEquals("Bearer realm=\"api\"", GrpcGateway.headerValue("Bearer realm=\"api\""));
  }
}
