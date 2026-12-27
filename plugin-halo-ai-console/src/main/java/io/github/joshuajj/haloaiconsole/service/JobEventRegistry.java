package io.github.joshuajj.haloaiconsole.service;

import io.github.joshuajj.haloaiconsole.policy.JobLifecyclePolicy;
import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Owns ephemeral SSE sinks; persisted Job state remains the source of truth. */
public final class JobEventRegistry {
  private final Map<String, Sinks.Many<Map<String, Object>>> sinks = new ConcurrentHashMap<>();
  private final Map<Sinks.Many<Map<String, Object>>, Integer> listeners = new IdentityHashMap<>();
  private final Duration refreshPeriod;
  private boolean closed;

  public JobEventRegistry() {
    this(Duration.ofSeconds(10));
  }

  JobEventRegistry(Duration refreshPeriod) {
    this.refreshPeriod = refreshPeriod;
  }

  public Sinks.Many<Map<String, Object>> sink(String key) {
    // Replay the most recent state so an event emitted between registration and the
    // HTTP response subscription is not lost during a browser reconnect.
    return sinks.computeIfAbsent(key, ignored -> Sinks.many().replay().limit(1));
  }

  public void emit(String key, Map<String, Object> job) {
    var sink = sinks.get(key);
    if (sink == null) {
      return;
    }
    sink.tryEmitNext(new LinkedHashMap<>(job));
    if (JobLifecyclePolicy.isTerminal(job.get("status"))) {
      sink.tryEmitComplete();
      sinks.remove(key, sink);
    }
  }

  public void remove(String key, Sinks.Many<Map<String, Object>> sink) {
    sinks.remove(key, sink);
  }

  public void completeAndRemove(String key, Sinks.Many<Map<String, Object>> sink) {
    sink.tryEmitComplete();
    sinks.remove(key, sink);
  }

  /**
   * Builds a reconnect-safe stream from persisted Job state and ephemeral updates.
   * A sink is registered before the authoritative reread, closing the read/register gap.
   */
  public Flux<Map<String, Object>> reconnectingStream(String key, Map<String, Object> initial,
    Supplier<Mono<Map<String, Object>>> authoritativeRefresh) {
    if (JobLifecyclePolicy.isTerminal(initial.get("status"))) {
      return Flux.just(new LinkedHashMap<>(initial));
    }
    return Flux.defer(() -> {
      Sinks.Many<Map<String, Object>> sink;
      synchronized (this) {
        if (closed) return Flux.empty();
        sink = sink(key);
        listeners.merge(sink, 1, Integer::sum);
      }
      var end = Sinks.<Void>empty();
      var live = sink.asFlux().doFinally(signal -> end.tryEmitEmpty());
      // Remote instances cannot emit into this JVM. Periodic reads are also a
      // heartbeat for quiet providers. Never overlap reads on a slow store.
      var persisted = Flux.interval(refreshPeriod).onBackpressureDrop()
        .concatMap(tick -> Mono.defer(authoritativeRefresh)
          .switchIfEmpty(Mono.fromRunnable(() -> completeAndRemove(key, sink))), 1)
        .takeUntilOther(end.asMono());
      return Mono.defer(authoritativeRefresh)
        .flatMapMany(latest -> {
          if (JobLifecyclePolicy.isTerminal(latest.get("status"))) {
            emit(key, latest);
            return Flux.just(new LinkedHashMap<>(latest));
          }
          return Flux.concat(Mono.just(new LinkedHashMap<>(latest)), Flux.merge(live, persisted));
        })
        // A throttled snapshot may trail a live delta. Repeat the newer event as a
        // heartbeat instead of replacing visible text with an earlier prefix.
        .scan((last, next) -> !JobLifecyclePolicy.isTerminal(next.get("status"))
          && last.get("updatedAt") instanceof Number previous && next.get("updatedAt") instanceof Number current
          && previous.longValue() > current.longValue() ? last : next)
        .takeUntil(job -> JobLifecyclePolicy.isTerminal(job.get("status")))
        .doFinally(signal -> releaseListener(key, sink));
    });
  }

  private synchronized void releaseListener(String key, Sinks.Many<Map<String, Object>> sink) {
    if (listeners.merge(sink, -1, Integer::sum) == 0) {
      listeners.remove(sink);
      remove(key, sink);
    }
  }

  public void completeMatching(Predicate<String> matcher) {
    sinks.entrySet().removeIf(entry -> {
      if (!matcher.test(entry.getKey())) {
        return false;
      }
      entry.getValue().tryEmitComplete();
      return true;
    });
  }

  public synchronized void completeAll() {
    closed = true;
    sinks.values().forEach(Sinks.Many::tryEmitComplete);
    sinks.clear();
  }

  int activeSinkCount() {
    return sinks.size();
  }
}
