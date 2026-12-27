package io.github.joshuajj.haloaiconsole.security;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class RemoteImageContentPolicyTest {
  @Test
  void resolverPinsValidatedAddressAndPreservesTheTlsHostname() throws Exception {
    var uri = java.net.URI.create("https://example.com/image");
    var ip = java.net.InetAddress.getByAddress("example.com", new byte[] {93, (byte) 184, (byte) 216, 34});
    var target = new RemoteImageContentPolicy.Destination(uri, ip);
    try (var resolver = new GeneratedImageDownload.PinnedResolver(target)) {
      var actual = resolver.resolveTarget(java.net.InetSocketAddress.createUnresolved("example.com", 443));
      org.junit.jupiter.api.Assertions.assertEquals(ip, actual.getAddress());
      org.junit.jupiter.api.Assertions.assertEquals("example.com", actual.getHostString());
      assertThrows(IOException.class, () -> resolver.resolveTarget(
        java.net.InetSocketAddress.createUnresolved("another.example", 443)));
      assertThrows(IOException.class, () -> resolver.resolveTarget(
        new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 443)));
    }
  }

  @Test
  void rejectsDocumentationNetworksAndTransitionAddresses() {
    for (var host : java.util.List.of("198.51.100.1", "203.0.113.1", "[2001:db8::1]", "[2002::1]", "[64:ff9b::1]")) {
      assertThrows(IOException.class, () -> RemoteImageContentPolicy.requirePublicHttpsUri("https://" + host));
    }
  }

  @Test
  void rejectsNonPublicOrNonHttpsGeneratedImageUrls() {
    assertThrows(IOException.class,
      () -> RemoteImageContentPolicy.requirePublicHttpsUri("http://example.com/image.png"));
    assertThrows(IOException.class,
      () -> RemoteImageContentPolicy.requirePublicHttpsUri("https://127.0.0.1/image.png"));
    assertThrows(IOException.class,
      () -> RemoteImageContentPolicy.requirePublicHttpsUri("https://[::1]/image.png"));
    assertThrows(IOException.class,
      () -> RemoteImageContentPolicy.requirePublicHttpsUri("https://example.com:8443/image.png"));
  }

  @Test
  void boundsBase64BeforeAndAfterDecoding() throws IOException {
    assertArrayEquals(new byte[] {1, 2, 3},
      RemoteImageContentPolicy.decodeBase64("AQID", 3));
    assertThrows(IOException.class,
      () -> RemoteImageContentPolicy.decodeBase64("AQIDBA==", 3));
    assertThrows(IOException.class,
      () -> RemoteImageContentPolicy.decodeBase64("A".repeat(8_200), 3));
  }
}
