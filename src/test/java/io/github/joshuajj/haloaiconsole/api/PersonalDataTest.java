package io.github.joshuajj.haloaiconsole.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.reactive.function.server.EntityResponse;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class PersonalDataTest {
  private final Account owner = new Account("team", Instant.parse("2026-01-01T00:00:00Z"));
  private final Map<String, ConfigMap> db = new LinkedHashMap<>();
  private String failDeletion;
  private boolean deferRemoval;
  private String expectedAccount;

  @SuppressWarnings("unchecked")
  private final ReactiveExtensionClient client = (ReactiveExtensionClient) Proxy.newProxyInstance(
    getClass().getClassLoader(), new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
      if (method.getName().equals("list")) {
        if (args[0] == User.class) return Flux.just(user()).filter((Predicate<User>) args[1]);
        return Flux.defer(() -> Flux.fromIterable(List.copyOf(db.values()))
          .filter((Predicate<ConfigMap>) args[1]).map(this::copy));
      }
      return Mono.defer(() -> {
        if (method.getName().equals("fetch")) {
          if (args[0] == User.class) return owner.name().equals(args[1]) ? Mono.just(user()) : Mono.empty();
          return Mono.justOrEmpty(db.get(args[1])).map(this::copy);
        }
        var item = (ConfigMap) args[0];
        var key = item.getMetadata().getName();
        switch (method.getName()) {
          case "create", "update" -> db.put(key, copy(item));
          case "delete" -> {
            if (key.equals(failDeletion)) return Mono.error(new IllegalStateException("storage failed"));
            if (deferRemoval) db.get(key).getMetadata().setDeletionTimestamp(Instant.now());
            else db.remove(key);
          }
          default -> throw new UnsupportedOperationException(method.getName());
        }
        return Mono.just(item);
      });
    });
  private final OwnedConfigMaps storage = new OwnedConfigMaps(client, new ObjectMapper());
  private final HaloAiConsoleEndpoint endpoint = new HaloAiConsoleEndpoint(client, null, null, null, false);

  private User user() {
    var user = new User();
    var meta = new Metadata();
    meta.setName(owner.name());
    meta.setCreationTimestamp(owner.created());
    user.setMetadata(meta);
    return user;
  }

  private ConfigMap copy(ConfigMap item) {
    var copy = new ConfigMap();
    copy.setMetadata(item.getMetadata());
    copy.setData(new LinkedHashMap<>(item.getData()));
    return copy;
  }

  private ConfigMap put(String name, Map<String, String> data) {
    var map = new ConfigMap();
    var meta = new Metadata();
    meta.setName("halo-ai-console-" + name);
    meta.setCreationTimestamp(owner.created());
    map.setMetadata(meta);
    map.setData(new LinkedHashMap<>(data));
    db.put(meta.getName(), map);
    return map;
  }

  private void verify(ConfigMap item) {
    item.getMetadata().setAnnotations(Map.of(OwnedConfigMaps.VERIFIED, owner.namespace()));
  }

  private ServerRequest request() {
    var auth = new TestingAuthenticationToken(owner.name(), null, "plugin:halo-ai-console:view");
    var loader = getClass().getClassLoader();
    return (ServerRequest) Proxy.newProxyInstance(loader, new Class<?>[] {ServerRequest.class},
      (proxy, method, args) -> switch (method.getName()) {
        case "principal" -> Mono.just(auth);
        case "headers" -> Proxy.newProxyInstance(loader, new Class<?>[] {ServerRequest.Headers.class},
          (unused, call, params) -> "X-Halo-AI-Account".equals(params[0]) ? expectedAccount : null);
        case "pathVariable" -> "chat-1";
        default -> throw new UnsupportedOperationException(method.getName());
      });
  }

  private Map<?, ?> export() {
    return (Map<?, ?>) ((EntityResponse<?>) endpoint.exportOwnData(request()).block()).entity();
  }

  private Map<?, ?> delete() {
    return (Map<?, ?>) ((EntityResponse<?>) endpoint.deleteOwnData(request()).block()).entity();
  }

  @Test
  void haloSoftDeletesImmediatelyHideRecordsAndRejectWritesUntilRemoval() {
    deferRemoval = true;
    var legacy = put("session-team-chat-old", Map.of("session", "{\"id\":\"chat-old\"}"));
    verify(legacy);
    storage.create(owner, "session", "chat-new", Map.of("session", "{\"id\":\"chat-new\"}")).block();
    storage.create(owner, "store", "", Map.of("settings", "{\"memoryText\":\"old-memory\"}")).block();
    storage.create(owner, "log", "entry", Map.of("log", "{\"owner\":\"team\"}")).block();
    put("config", Map.of("basic", "{\"allowUserAuditLogDeletion\":true}"));
    assertThat(delete().get("success")).isEqualTo(true);
    assertThat(legacy.getMetadata().getDeletionTimestamp()).isNotNull();
    assertThat(endpoint.sessionsForExport(owner).block()).isEmpty();
    var export = export();
    assertThat(export.get("settings").toString()).doesNotContain("old-memory");
    assertThat((List<?>) export.get("logs")).isEmpty();
    assertThat(export.get("partialExport")).isEqualTo(false);
    assertThat(delete().get("deletedCount")).isEqualTo(0);
    for (var id : List.of("chat-old", "chat-new")) {
      assertThat(storage.fetch(owner, "session", id).block()).isNull();
      assertThatThrownBy(() -> storage.fetchForWrite(owner, "session", id).block())
        .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }
    db.values().removeIf(item -> item.getMetadata().getDeletionTimestamp() != null);
    assertThat(storage.fetchForWrite(owner, "session", "chat-new").block()).isNull();
  }

  @Test
  void pendingRemovalNeverFallsBackToHistoryOrAllowsTombstoneCleanup() {
    var prior = put("store-team", Map.of("session:chat-old", "{\"id\":\"chat-old\"}"));
    verify(prior);
    var current = storage.create(owner, "store", "", Map.of()).block();
    current.getMetadata().setDeletionTimestamp(Instant.now());
    assertThat(storage.fetch(owner, "store", "").block()).isNull();
    assertThat(storage.clearVerifiedSessionCopies(owner, "chat-old").block()).isFalse();
    db.remove(current.getMetadata().getName());
    prior.getMetadata().setDeletionTimestamp(Instant.now());
    assertThat(storage.clearVerifiedSessionCopies(owner, "chat-old").block()).isFalse();
    assertThat(prior.getData()).containsKey("session:chat-old");
    for (var kind : List.of("job", "log", "usage", "session", "store")) {
      var item = put(kind + "-team-removed", Map.of());
      item.getMetadata().setDeletionTimestamp(Instant.now());
      assertThat(OwnedConfigMaps.isKind(item, kind)).isFalse();
    }
  }

  @Test
  void verifiedLaterStoreDoesNotResurrectDeletedSessionEvenAfterExpiry() {
    var personal = put("store-team", Map.of("session:chat-1", "{\"id\":\"chat-1\"}",
      "session:chat-2", "{\"id\":\"chat-2\"}"));
    var snapshot = put("session-team-chat-1", Map.of("session", "{\"id\":\"chat-1\"}"));
    verify(snapshot);
    assertThat(endpoint.deleteSession(request()).block().statusCode().value()).isEqualTo(204);
    endpoint.deleteExpiredSessionTombstones(Long.MAX_VALUE).block();
    assertThat(db).containsKey(snapshot.getMetadata().getName());
    assertThat(personal.getData()).containsKey("session:chat-1");
    verify(personal);
    assertThat(endpoint.sessionsForExport(owner).block()).singleElement().satisfies(
      item -> assertThat(item.get("id")).isEqualTo("chat-2"));
    assertThat(export().get("sessions").toString()).doesNotContain("chat-1");
    endpoint.deleteExpiredSessionTombstones(Long.MAX_VALUE).block();
    assertThat(endpoint.sessionsForExport(owner).block()).singleElement().satisfies(
      item -> assertThat(item.get("id")).isEqualTo("chat-2"));
    assertThat(db).doesNotContainKey(snapshot.getMetadata().getName());
    assertThat(db.get(personal.getMetadata().getName()).getData()).containsOnlyKeys("session:chat-2");
  }

  @Test
  void partialBulkDeletionKeepsMarkersWhileAStoreIsUnverified() {
    var personal = put("store-team", Map.of("session:chat-1", "{\"id\":\"chat-1\"}",
      "session:chat-2", "{\"id\":\"chat-2\"}"));
    verify(put("session-team-chat-1", Map.of("tombstoneVersion", "1", "deletedAt", "1")));
    storage.create(owner, "session", "chat-2", Map.of("session", "{\"id\":\"chat-2\"}")).block();
    var result = delete();
    assertThat(result.get("partialFailure")).isEqualTo(true);
    assertThat(result.get("sessionsDeleted")).isEqualTo(1);
    assertThat(result.get("tombstonesDeleted")).isEqualTo(0);
    verify(personal);
    assertThat(endpoint.sessionsForExport(owner).block()).isEmpty();
    var retry = delete();
    assertThat(retry.get("success")).isEqualTo(true);
    assertThat(retry.get("sessionsDeleted")).isEqualTo(2);
    assertThat(retry.get("tombstonesDeleted")).isEqualTo(2);
    assertThat(storage.list(owner, "session").count().block()).isZero();
  }

  @Test
  void markerWithoutIdRequiresExactHistoricalNameAndVerifiedAccount() {
    var marker = put("session-team-chat-1", Map.of("tombstoneVersion", "4", "deletedAt", "1"));
    assertThat(storage.fetch(owner, "session", "chat-1").block()).isNull();
    assertThatThrownBy(() -> storage.fetchForWrite(owner, "session", "chat-1").block())
      .isInstanceOf(ResponseStatusException.class);
    verify(marker);
    assertThat(storage.fetchForWrite(owner, "session", "chat-1").block()).isNotNull();
    assertThat(storage.unverified(owner).collectList().block()).isEmpty();
    assertThat(storage.fetch(owner, "session", "chat-2").block()).isNull();
    assertThat(storage.fetch(new Account("team", owner.created().plusSeconds(1)), "session", "chat-1").block()).isNull();
    verify(put("session-team-chat-2", Map.of("deletedAt", "1")));
    assertThat(storage.unverified(owner).collectList().block()).containsExactly("session");
  }

  private void addJob(Account account, int index) {
    var id = "job-" + index;
    storage.create(account, "job", id, Map.of("job", "{\"id\":\"" + id
      + "\",\"owner\":\"team\",\"status\":\"success\",\"updatedAt\":" + index + "}", "_settlement", "done")).block();
  }

  @Test
  void retentionNeverCombinesSuccessiveAccountsOrUnverifiedJobs() {
    var previous = new Account(owner.name(), owner.created().minusSeconds(1));
    addJob(previous, 1);
    addJob(owner, 2);
    put("job-team-job-3", Map.of("job", "{\"owner\":\"team\",\"id\":\"job-3\",\"status\":\"success\",\"updatedAt\":3}"));
    put("job-team-job-4", Map.of("job", "{\"owner\":\"team\",\"id\":\"job-4\",\"status\":\"success\",\"updatedAt\":4}"))
      .getMetadata().setCreationTimestamp(previous.created());
    endpoint.deleteExcessJobs(1).block();
    assertThat(storage.fetch(previous, "job", "job-1").block()).isNotNull();
    assertThat(storage.fetch(owner, "job", "job-2").block()).isNull();
    assertThat(storage.fetch(owner, "job", "job-3").block()).isNotNull();
    assertThat(db).containsKey("halo-ai-console-job-team-job-4");
  }

  @Test
  void exportDistinguishesReachingLimitFromActualTruncation() {
    for (var i = 0; i < 10_000; i++) {
      addJob(owner, i);
      storage.create(owner, "log", "log-" + i, Map.of("log", "{\"owner\":\"team\"}")).block();
    }
    var full = export();
    assertThat(full.get("partialExport")).isEqualTo(false);
    assertThat(full.get("jobsTruncated")).isEqualTo(false);
    assertThat(full.get("logsTruncated")).isEqualTo(false);
    addJob(owner, 10_000);
    storage.create(owner, "log", "log-extra", Map.of("log", "{\"owner\":\"team\"}")).block();
    var result = export();
    assertThat(result.get("partialExport")).isEqualTo(true);
    for (var kind : List.of("jobs", "logs")) {
      assertThat(result.get(kind + "Truncated")).isEqualTo(true);
      assertThat(result.get(kind + "Limit")).isEqualTo(10_000);
      assertThat((List<?>) result.get(kind)).hasSize(10_000);
    }
  }

  @Test
  void deletionRetainsPartialCountsAndIncludesStoreContents() {
    for (int i = 1; i <= 3; i++) {
      var id = "chat-" + i;
      var item = storage.create(owner, "session", id, Map.of("session", "{\"id\":\"" + id + "\"}")).block();
      if (i == 2) failDeletion = item.getMetadata().getName();
    }
    var personal = put("store-team", Map.of("session:chat-4", "{\"id\":\"chat-4\"}",
      "image:img", "{}", "settings", "{}", "log:1", "{\"owner\":\"team\"}"));
    verify(personal);
    var result = delete();
    assertThat(result.get("partialFailure")).isEqualTo(true);
    assertThat(result.get("sessionsDeleted")).isEqualTo(2);
    assertThat(result.get("imageCachesDeleted")).isEqualTo(1);
    assertThat(result.get("settingsDeleted")).isEqualTo(1);
    assertThat(result.get("auditLogsDeleted")).isEqualTo(0);
    assertThat(result.get("auditLogsRetained")).isEqualTo(true);
    assertThat(result.get("attachmentsRetained")).isEqualTo(true);
    assertThat(result.get("failures").toString()).contains("sessions", "deleted=1");
    assertThat(storage.list(owner, "session").count().block()).isEqualTo(2L);
    assertThat(db.get(personal.getMetadata().getName()).getData()).containsOnlyKeys("log:1");
    failDeletion = null;
    put("config", Map.of("basic", "{\"allowUserAuditLogDeletion\":true}"));
    var retry = delete();
    assertThat(retry.get("success")).isEqualTo(true);
    assertThat(retry.get("sessionsDeleted")).isEqualTo(2);
    assertThat(retry.get("auditLogsDeleted")).isEqualTo(1);
    assertThat(retry.get("auditLogsRetained")).isEqualTo(false);
  }

  @Test
  void staleAccountGuardRejectsExportAndDeleteAndMissingImageReturns404() {
    var item = storage.create(owner, "store", "", Map.of("settings", "{}")).block();
    expectedAccount = new Account("team", owner.created().plusSeconds(1)).namespace();
    assertThatThrownBy(this::delete).isInstanceOfSatisfying(ResponseStatusException.class,
      e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    assertThatThrownBy(this::export).isInstanceOfSatisfying(ResponseStatusException.class,
      e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    assertThat(db.get(item.getMetadata().getName()).getData()).containsKey("settings");
    expectedAccount = owner.namespace();
    assertThat(endpoint.getImageCache(request()).block().statusCode().value()).isEqualTo(404);
  }
}
