package io.github.joshuajj.haloaiconsole.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.reactive.function.server.EntityResponse;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class StorageRegressionTest {
  @Test
  void malformedSnapshotAttachmentsAreClientErrorsAndNeverExposeTheirContent() {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    for (var bad : List.of(
      Map.of("files", List.of(Map.of("type", "private-value", "mediaType", "image/png"))),
      Map.of("files", List.of(Map.of("size", "private-value"))),
      Map.of("files", List.of(Map.of("size", -1))),
      Map.of("files", java.util.Collections.singletonList(null)),
      Map.of("images", List.of(Map.of("private-value", 1))),
      Map.of("images", java.util.Collections.singletonList(null)))) {
      var message = new HashMap<String, Object>(bad);
      message.put("id", "msg-1");
      message.put("role", "user");
      assertThatThrownBy(() -> api.normalizeSessionSnapshot("chat-1", "team",
        Map.of("messages", List.of(message)), 1024))
        .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
          assertThat(error.getStatusCode().value()).isEqualTo(400);
          assertThat(error.getReason()).isNotBlank().doesNotContain("private-value", "com.fasterxml");
        });
    }
    var file = Map.of("name", "photo.png", "mediaType", "image/png", "size", 12,
      "attachmentName", "file-1", "url", "/upload/photo.png");
    var valid = Map.of("id", "msg-1", "role", "user", "files", List.of(file));
    var snapshot = api.normalizeSessionSnapshot("chat-1", "team", Map.of("messages", List.of(valid)), 1024);
    assertThat((List<?>) snapshot.get("messages")).hasSize(1);
    assertThat(db).isEmpty();
  }

  @Test
  void corruptUsageStateCannotSilentlyResetRateOrTokenLimits() {
    var daily = new DailyUsage(new ObjectMapper());
    for (var key : List.of("tokens", "reservations", "requestTimes")) {
      var data = new HashMap<String, String>();
      data.put(key, "invalid");
      assertThatThrownBy(() -> daily.reserve(data,
        new io.github.joshuajj.haloaiconsole.policy.QuotaPolicy.Limits(2, 12, 1000),
        0, 10, System.currentTimeMillis(), "job-1", "instance"))
        .isInstanceOfSatisfying(ResponseStatusException.class,
          error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
      assertThat(data).containsOnlyKeys(key);
    }
  }

  @Test
  void pendingCostBlocksOverspendButDoesNotBlockTheNextConcurrentSlot() {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    var limits = Map.<String, Object>of("maxConcurrentJobs", 1, "dailyTokenLimit", 1000);
    var hold = api.reserveUsage(team, limits, 10, 950, "job-first").block();
    failNext = "halo-ai-console-v2-usage";
    api.saveAuthoritativeLog(hold, "context-compression", "model", "success", "",
      System.currentTimeMillis(), 100, 800, 900, Map.of()).block();
    api.releaseUsageReservation(hold).block();
    var next = new HaloAiConsoleEndpoint(client, null, null, null, false);
    assertThatThrownBy(() -> next.reserveUsage(team, limits, 100, 200, "job-extra").block())
      .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Token");
    var allowed = next.reserveUsage(team, limits, 1, 99, "job-next").block();
    api.recoverJobs().block();
    api.recoverJobs().block();
    next.releaseUsageReservation(allowed).block();
    var data = storage.list(team, OwnedConfigMaps.USAGE).single().block().getData();
    assertThat(data).containsEntry("reservations", "{}").containsEntry("tokens", "900");
    assertThat(storage.list(team, OwnedConfigMaps.LOG).count().block()).isOne();
  }

  @Test
  void cancellationBeforeHandoffReleasesButActiveWorkerKeepsReservation() {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    var limits = Map.<String, Object>of("maxConcurrentJobs", 1);
    var cancelled = api.createReservedJob(api.reserveUsage(team, limits, 5, 10, "job-1"),
      Mono.never(), new HashMap<>(), unused -> { throw new AssertionError("too early"); }).subscribe();
    cancelled.dispose();
    assertThat(storage.list(team, OwnedConfigMaps.USAGE).single().block().getData())
      .containsEntry("reservations", "{}");
    var job = new HashMap<String, Object>(Map.of("id", "job-2", "owner", "team",
      "status", "running", "type", "chat"));
    var work = reactor.core.publisher.Sinks.<Void>empty();
    api.createReservedJob(api.reserveUsage(team, limits, 5, 10, "job-2"), Mono.just(Map.of()),
      job, hold -> api.startExecution(hold, Map.of(), work.asMono())).block();
    assertThatThrownBy(() -> api.reserveUsage(team, limits, 1, 1, "job-3").block())
      .isInstanceOf(ResponseStatusException.class).hasMessageContaining("并发");
    work.tryEmitEmpty();
    assertThat(storage.list(team, OwnedConfigMaps.USAGE).single().block().getData())
      .containsEntry("reservations", "{}");
  }

  @Test
  void activeJobCannotBeDisplacedByRecentCompletedJobs() throws Exception {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    for (int index = 0; index <= 110; index++) {
      var id = "job-" + index;
      var value = Map.of("owner", team.name(), "id", id, "status", index == 0 ? "running" : "success",
        "updatedAt", index == 0 ? 1L : System.currentTimeMillis() + index);
      storage.create(team, OwnedConfigMaps.JOB, id,
        Map.of("job", new ObjectMapper().writeValueAsString(value))).block();
    }
    var jobs = api.recoverableJobs(team).block();
    assertThat(jobs).hasSize(101).extracting(item -> item.get("id"))
      .contains("job-0", "job-110").doesNotContain("job-1");
  }

  @Test
  void jsonBodyRejectsAnEmptyStreamAndMeasuresOneMiBInBytes() {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    var buffer = org.springframework.core.io.buffer.DefaultDataBufferFactory.sharedInstance;
    for (var length : List.of(0, 1_048_576, 1_048_577)) {
      var bytes = ("{}" + " ".repeat(Math.max(0, length - 2))).getBytes(java.nio.charset.StandardCharsets.UTF_8);
      var request = (ServerRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[] {ServerRequest.class}, (proxy, method, args) -> length == 0
          ? Flux.empty() : Flux.just(buffer.wrap(bytes)));
      if (length == 1_048_576) assertThat(api.requestBodyMap(request).block()).isEmpty();
      else assertThatThrownBy(() -> api.requestBodyMap(request).block())
        .isInstanceOfSatisfying(ResponseStatusException.class,
          error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
  }

  private final Map<String, ConfigMap> db = new HashMap<>();
  private final Instant born = Instant.parse("2025-01-01T00:00:00Z");
  private final Account team = new Account("team", born);
  private final Account dev = new Account("team-dev", born);
  private boolean offline;
  private String failNext;
  private boolean failAcknowledgement;

  @SuppressWarnings("unchecked")
  private final ReactiveExtensionClient client = (ReactiveExtensionClient) Proxy.newProxyInstance(
    getClass().getClassLoader(), new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
      if (method.getName().equals("list")) {
        return Flux.defer(() -> Flux.fromIterable(List.copyOf(db.values()))
          .filter((Predicate<ConfigMap>) args[1]));
      }
      return Mono.defer(() -> {
        if (method.getName().equals("fetch")) {
          if (args[0] == User.class) {
            if (offline) return Mono.error(new IllegalStateException("offline"));
            var user = new User();
            user.setMetadata(metadata((String) args[1]));
            return Mono.just(user);
          }
          return Mono.justOrEmpty(db.get(args[1])).map(this::copy);
        }
        var item = (ConfigMap) args[0];
        var key = item.getMetadata().getName();
        if (failAcknowledgement && key.startsWith("halo-ai-console-v2-job-")
          && item.getData().get("job").contains("\"logged\":true")) {
          failAcknowledgement = false;
          return Mono.error(new IllegalStateException("acknowledgement unavailable"));
        }
        if (failNext != null && key.startsWith(failNext)) {
          failNext = null;
          return Mono.error(new IllegalStateException("write unavailable"));
        }
        switch (method.getName()) {
          case "create" -> {
            if (db.containsKey(key)) return Mono.error(new IllegalStateException("already exists"));
            db.put(key, copy(item));
          }
          case "update" -> db.put(key, copy(item));
          case "delete" -> db.remove(key);
          default -> throw new UnsupportedOperationException(method.getName());
        }
        return Mono.just(item);
      });
    });
  private final OwnedConfigMaps storage = new OwnedConfigMaps(client, new ObjectMapper());

  private Metadata metadata(String name) {
    var meta = new Metadata();
    meta.setName(name);
    meta.setCreationTimestamp(born);
    return meta;
  }

  private ConfigMap copy(ConfigMap item) {
    var copy = new ConfigMap();
    copy.setMetadata(item.getMetadata());
    copy.setData(new HashMap<>(item.getData()));
    return copy;
  }

  private void legacy(String key, Map<String, String> data) {
    var item = new ConfigMap();
    item.setMetadata(metadata("halo-ai-console-" + key));
    item.setData(new HashMap<>(data));
    db.put(item.getMetadata().getName(), item);
  }

  @Test
  void missingLegacyIndexIsNotReportedAsZeroRecords() {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    var request = principal("plugin:halo-ai-console:admin");
    var result = (Map<?, ?>) ((EntityResponse<?>) api.legacyMigrationStatus(request).block()).entity();
    assertThat(result.get("available")).isEqualTo(false);
    assertThat(result.get("warning").toString()).contains("备份");
    assertThat(result.containsKey("total")).isFalse();
  }

  @Test
  void auditAndAdminChecksRequireExactPermissions() {
    var view = HaloAiConsoleEndpoint.Permissions.from(java.util.Set.of(
      "ROLE_role-template-halo-ai-console-view-and-manage-own", "ROLE_super-role-readonly"));
    assertThat(view.audit()).isFalse();
    assertThat(view.admin()).isFalse();
    var audit = HaloAiConsoleEndpoint.Permissions.from(java.util.Set.of("role-template-halo-ai-console-audit"));
    assertThat(audit.audit()).isTrue();
    assertThat(audit.admin()).isFalse();
    assertThat(HaloAiConsoleEndpoint.Permissions.from(java.util.Set.of("ROLE_super-role")).admin()).isTrue();
  }

  @Test
  void individualAndGlobalAuditRoutesEnforceTheirOwnRoles() {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    for (var user : List.of(team, dev)) {
      storage.create(user, OwnedConfigMaps.LOG, "log-1", Map.of("log",
        "{\"owner\":\"" + user.name() + "\",\"ipAddress\":\"192.0.2.1\",\"time\":1}")).block();
    }
    var view = principal("plugin:halo-ai-console:view");
    var audit = principal("plugin:halo-ai-console:audit");
    var admin = principal("plugin:halo-ai-console:admin");
    assertThat(((EntityResponse<?>) api.listCallLogs(view).block()).entity().toString())
      .contains("owner=team").doesNotContain("team-dev", "ipAddress");
    assertThatThrownBy(() -> api.listOwnAuditLogs(view).block()).isInstanceOfSatisfying(
      ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
    assertThat(((EntityResponse<?>) api.listOwnAuditLogs(audit).block()).entity().toString())
      .contains("ipAddress").doesNotContain("team-dev");
    for (var request : List.of(view, audit)) {
      assertThatThrownBy(() -> api.listAllCallLogs(request).block()).isInstanceOfSatisfying(
        ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
    }
    assertThat(((EntityResponse<?>) api.listAllCallLogs(admin).block()).entity().toString())
      .contains("owner=team", "owner=team-dev");
  }

  private ServerRequest principal(String authority) {
    var auth = new TestingAuthenticationToken(team.name(), null, authority);
    return (ServerRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
      new Class<?>[] {ServerRequest.class}, (proxy, method, args) -> {
        if ("principal".equals(method.getName())) return Mono.just(auth);
        if ("headers".equals(method.getName())) return Proxy.newProxyInstance(
          getClass().getClassLoader(), new Class<?>[] {ServerRequest.Headers.class}, (header, call, params) -> null);
        throw new UnsupportedOperationException(method.getName());
      });
  }

  @Test
  void listingExportAndDeletionRespectExactOwnershipAcrossFormats() {
    legacy("session-team-dev-chat-a", Map.of("session", "{\"id\":\"chat-a\"}"));
    legacy("session-team-chat-a", Map.of("session", "{\"id\":\"chat-a\"}"));
    legacy("job-team-dev-job-1", Map.of("job", "{\"owner\":\"team-dev\",\"id\":\"job-1\"}"));
    var endpoint = new HaloAiConsoleEndpoint(client, null, null, null, false);
    for (var account : List.of(team, dev)) {
      storage.create(account, OwnedConfigMaps.SESSION, "chat-b",
        Map.of("session", "{\"id\":\"chat-b\",\"title\":\"" + account.name() + "\"}")).block();
    }
    assertThat(endpoint.sessionsForExport(team).block()).singleElement().satisfies(
      session -> assertThat(session.get("title")).isEqualTo("team"));
    assertThat(endpoint.deleteOwnedConfigMaps(team, OwnedConfigMaps.SESSION).count().block()).isOne();
    assertThat(endpoint.deleteOwnedConfigMaps(team, OwnedConfigMaps.JOB).count().block()).isZero();
    assertThat(endpoint.sessionsForExport(dev).block()).singleElement().satisfies(
      session -> assertThat(session.get("title")).isEqualTo("team-dev"));
    assertThat(db).hasSize(4);
    assertThat(storage.unverified(team).collectList().block()).contains("session");
  }

  @Test
  void unmarkedLegacyStoreCannotBeClaimedByRemainingAccountOrRecreatedUser() {
    var first = new Account("alice.test", born);
    var second = new Account("alice-test", born);
    legacy("store-alice-test", Map.of("settings", "{}"));
    assertThat(storage.fetch(second, OwnedConfigMaps.STORE, "").block()).isNull();
    assertThat(storage.fetch(first, OwnedConfigMaps.STORE, "").block()).isNull();
    storage.create(team, OwnedConfigMaps.STORE, "", Map.of()).block();
    var recreated = new Account(team.name(), born.plusSeconds(1));
    assertThat(storage.fetch(recreated, OwnedConfigMaps.STORE, "").block()).isNull();
    assertThat(recreated.namespace()).isNotEqualTo(team.namespace());
  }

  @Test
  void personalEndpointsReturnWarningsAndDoNotDeleteAnotherUsersRecords() {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    var request = principal("plugin:halo-ai-console:view");
    legacy("session-team-chat-old", Map.of("session", "{\"id\":\"chat-old\"}"));
    storage.create(team, OwnedConfigMaps.SESSION, "chat-1", Map.of("session", "{\"id\":\"chat-1\"}")).block();
    storage.create(dev, OwnedConfigMaps.SESSION, "chat-2", Map.of("session", "{\"id\":\"chat-2\"}")).block();
    var view = (EntityResponse<?>) api.listSessionsWithMessages(request).block();
    var export = (Map<?, ?>) ((EntityResponse<?>) api.exportOwnData(request).block()).entity();
    assertThat(export.get("partialExport")).isEqualTo(true);
    assertThat(export.get("sessions")).isEqualTo(view.entity());
    assertThat(view.entity().toString()).isEqualTo("[{id=chat-1}]");
    var result = (Map<?, ?>) ((EntityResponse<?>) api.deleteOwnData(request).block()).entity();
    assertThat(result.get("success")).isEqualTo(false);
    assertThat(result.get("partialFailure")).isEqualTo(true);
    assertThat(result.get("sessionsDeleted")).isEqualTo(1);
    assertThat(db).hasSize(2).containsKey("halo-ai-console-session-team-chat-old");
    assertThat(storage.fetch(dev, OwnedConfigMaps.SESSION, "chat-2").block()).isNotNull();
  }

  @Test
  void historicalRecordsRequireIndependentConfirmationAndMustNotBeShadowed() {
    legacy("session-team-chat-1", Map.of("session", "{\"id\":\"chat-1\",\"title\":\"history\"}"));
    legacy("store-team", Map.of("settings", "{}"));
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    assertThat(api.sessionsForExport(team).block()).isEmpty();
    assertThatThrownBy(() -> storage.fetchForWrite(team, OwnedConfigMaps.STORE, "").block())
      .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    assertThatThrownBy(() -> storage.fetchForWrite(team, OwnedConfigMaps.SESSION, "chat-1").block())
      .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    db.values().forEach(item -> item.getMetadata().setAnnotations(Map.of(OwnedConfigMaps.VERIFIED, team.namespace())));
    assertThat(api.sessionsForExport(team).block()).singleElement().satisfies(
      item -> assertThat(item.get("title")).isEqualTo("history"));
    assertThat(storage.unverified(team).collectList().block()).isEmpty();
    assertThat(storage.fetchForWrite(team, OwnedConfigMaps.STORE, "").block()).isNotNull();
    assertThat(db).hasSize(2);
  }

  @Test
  void shutdownSettlesBothKindsAgainstTheOriginalAccountAndReleasesReservations() throws Exception {
    for (var type : List.of("chat", "image")) {
      db.clear();
      var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
      var state = seedJob(type, "worker");
      var reservation = new HaloAiConsoleEndpoint.UsageReservation(team, "2025-01-01", 5, 100, "job-1");
      var events = api.jobEvents.sink(team.namespace() + "/job-1").asFlux().collectList().toFuture();
      api.startExecution(reservation, state, Mono.never());
      api.destroy();
      api.destroy();
      assertThat(events.get(2, java.util.concurrent.TimeUnit.SECONDS)).singleElement()
        .satisfies(event -> assertThat(event.get("status")).isEqualTo("interrupted"));
      assertThat(job().get("status")).isEqualTo("interrupted");
      assertThat(job().get("content")).isEqualTo(type.equals("image") ? "插件已停用或卸载，任务已中断。" : "partial");
      var usage = storage.fetch(team, OwnedConfigMaps.USAGE, "2025-01-01").block().getData();
      assertThat(usage.get("reservations")).isEqualTo("{}");
      assertThat(storage.list(team, OwnedConfigMaps.LOG).count().block()).isEqualTo(1L);
      assertThat(api.sessionsForExport(team).block().toString()).contains("streaming=false");
    }
  }

  private Map<String, Object> seedJob(String type, String instance) throws Exception {
    var job = new HashMap<String, Object>();
    job.put("type", type);
    job.put("owner", "team");
    job.put("id", "job-1");
    job.put("status", "running");
    job.put("assistantId", "reply");
    job.put("sessionId", "chat-1");
    job.put("instanceId", instance);
    job.put("heartbeatAt", System.currentTimeMillis());
    job.put("promptTokens", 5);
    job.put("createdAt", born.toEpochMilli());
    storage.create(team, OwnedConfigMaps.JOB, "job-1",
      Map.of("job", new ObjectMapper().writeValueAsString(job))).block();
    storage.create(team, OwnedConfigMaps.SESSION, "chat-1",
      Map.of("session", "{\"id\":\"chat-1\",\"messages\":[]}")).block();
    storage.create(team, OwnedConfigMaps.USAGE, "2025-01-01",
      Map.of("owner", "team", "day", "2025-01-01", "tokens", "0",
        "reservations", "{\"job-1\":{}}")).block();
    return Map.of("_type", type, "_sessionId", "chat-1", "_assistantId", "reply",
      "_promptTokens", 5, "_actualTotalTokens", 9, "content", "partial");
  }

  private Map<?, ?> job() throws Exception {
    return new ObjectMapper().readValue(storage.fetch(team, OwnedConfigMaps.JOB, "job-1")
      .block().getData().get("job"), Map.class);
  }

  @Test
  void laterScanRecoversOnlyAfterPreviousHeartbeatExpires() throws Exception {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    seedJob("chat", "worker");
    legacy("instance-worker", Map.of("heartbeatAt", String.valueOf(System.currentTimeMillis())));
    api.recoverJobs().block();
    assertThat(job().get("status")).isEqualTo("running");
    legacy("instance-worker", Map.of("heartbeatAt", "1"));
    api.recoverJobs().block();
    assertThat(job().get("status")).isEqualTo("interrupted");
  }

  @Test
  void auxiliarySettlementCanResumeWithoutSavingThePromptOrProducingAChatJob() {
    var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
    var reservation = new HaloAiConsoleEndpoint.UsageReservation(team, "2025-01-01", 4, 100, "job-aux");
    failNext = "halo-ai-console-v2-log";
    api.saveAuthoritativeLog(reservation, "conversation-summary", "test", "success", "",
      born.toEpochMilli(), 5, 7, 12, Map.of()).block();
    assertThat(storage.list(team, OwnedConfigMaps.JOB).count().block()).isOne();
    api.recoverJobs().block();
    api.recoverJobs().block();
    assertThat(storage.list(team, OwnedConfigMaps.JOB).count().block()).isZero();
    assertThat(storage.list(team, OwnedConfigMaps.LOG).count().block()).isOne();
    assertThat(storage.list(team, OwnedConfigMaps.USAGE).single().block().getData().get("tokens")).isEqualTo("12");
  }

  @Test
  void failedWritesAreReplayedOnceWithoutChangingTheTerminalState() throws Exception {
    for (var kind : List.of("usage", "log", "ack")) {
      db.clear();
      var api = new HaloAiConsoleEndpoint(client, null, null, null, false);
      var state = seedJob("chat", "worker");
      failAcknowledgement = "ack".equals(kind);
      failNext = failAcknowledgement ? null : "halo-ai-console-v2-" + kind;
      api.updateJobAndSession(team, "job-1", state, "success", "").block();
      assertThat(job().get("status")).isEqualTo("success");
      assertThat(job().get("logged")).isNotEqualTo(true);
      api.recoverJobs().block();
      api.recoverJobs().block();
      assertThat(job().get("logged")).isEqualTo(true);
      assertThat(storage.list(team, OwnedConfigMaps.LOG).count().block()).isEqualTo(1L);
      assertThat(storage.list(team, OwnedConfigMaps.USAGE)
        .map(item -> Integer.parseInt(item.getData().get("tokens"))).reduce(0, Integer::sum).block()).isEqualTo(9);
    }
  }

  @Test
  void verificationFailureDoesNotCreateEmptyRecordsOrResetQuota() {
    legacy("usage-team-2025-01-01", Map.of("tokens", "75", "day", "2025-01-01"));
    offline = true;
    assertThatThrownBy(() -> storage.account("team").block()).isInstanceOf(RuntimeException.class);
    offline = false;
    assertThatThrownBy(() -> storage.fetch(team, OwnedConfigMaps.USAGE, "2025-01-01").block())
      .isInstanceOf(RuntimeException.class);
    assertThat(db).hasSize(1);
    db.values().iterator().next().getData().put("owner", team.name());
    assertThat(storage.fetch(team, OwnedConfigMaps.USAGE, "2025-01-01").block()
      .getData().get("tokens")).isEqualTo("75");
  }
}
