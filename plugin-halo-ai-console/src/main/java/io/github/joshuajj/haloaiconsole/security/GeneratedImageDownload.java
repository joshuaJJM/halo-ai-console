package io.github.joshuajj.haloaiconsole.security;

import io.netty.channel.ChannelOption;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;

/** Keep the original TLS peer name while connecting only to a validated address. */
public final class GeneratedImageDownload {
  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  private GeneratedImageDownload() {}

  public static Mono<byte[]> fetch(String url, long maxBytes) {
    return Mono.fromCallable(() -> RemoteImageContentPolicy.resolve(url))
      .subscribeOn(Schedulers.boundedElastic())
      .flatMap(destination -> Mono.using(() -> new PinnedResolver(destination),
        resolver -> HttpClient.newConnection().secure().resolver(resolver)
          .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) TIMEOUT.toMillis())
          .followRedirect(false).disableRetry(true).responseTimeout(TIMEOUT)
          .headers(headers -> headers.set(HttpHeaderNames.ACCEPT, "image/png,image/jpeg"))
          .get().uri(destination.uri())
          .response((response, content) -> {
            if (response.status().code() != 200) {
              return Mono.error(new IOException("生成图片下载失败，请检查服务商返回的链接。"));
            }
            return content.reduceWith(ByteArrayOutputStream::new, (out, chunk) -> {
              if (chunk.readableBytes() > maxBytes - out.size()) {
                throw new IllegalArgumentException("生成图片超过大小限制。");
              }
              try {
                chunk.getBytes(chunk.readerIndex(), out, chunk.readableBytes());
              } catch (IOException error) {
                throw new java.io.UncheckedIOException(error);
              }
              return out;
            }).map(ByteArrayOutputStream::toByteArray);
          }).single(), PinnedResolver::close))
      .timeout(TIMEOUT);
  }

  static final class PinnedResolver extends AddressResolverGroup<InetSocketAddress> {
    private final RemoteImageContentPolicy.Destination target;

    PinnedResolver(RemoteImageContentPolicy.Destination target) {
      this.target = target;
    }

    InetSocketAddress resolveTarget(InetSocketAddress address) throws IOException {
      if (address.getPort() != 443 || !(address.isUnresolved()
          ? target.uri().getHost().equalsIgnoreCase(address.getHostString())
          : target.address().equals(address.getAddress()))) {
        throw new IOException("生成图片下载目标不匹配。");
      }
      return new InetSocketAddress(target.address(), 443);
    }

    @Override
    protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
      return new AbstractAddressResolver<>(executor, InetSocketAddress.class) {
        @Override protected boolean doIsResolved(InetSocketAddress address) {
          return address.getPort() == 443 && target.address().equals(address.getAddress());
        }

        @Override protected void doResolve(InetSocketAddress address,
          Promise<InetSocketAddress> result) throws IOException {
          result.setSuccess(resolveTarget(address));
        }

        @Override protected void doResolveAll(InetSocketAddress address,
          Promise<List<InetSocketAddress>> result) throws IOException {
          result.setSuccess(List.of(resolveTarget(address)));
        }
      };
    }
  }
}
