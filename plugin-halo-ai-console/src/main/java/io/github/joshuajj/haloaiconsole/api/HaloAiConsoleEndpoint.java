package io.github.joshuajj.haloaiconsole.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.io.IOException;
import io.github.joshuajj.haloaiconsole.security.GeneratedImageDownload;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import reactor.core.Disposable;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.security.core.Authentication;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import io.github.joshuajj.haloaiconsole.service.AiFoundationModelInvoker;
import io.github.joshuajj.haloaiconsole.service.JobEventRegistry;
import io.github.joshuajj.haloaiconsole.audit.AuditRecordFactory;
import io.github.joshuajj.haloaiconsole.policy.ConversationRequestPolicy;
import io.github.joshuajj.haloaiconsole.policy.JobLifecyclePolicy;
import io.github.joshuajj.haloaiconsole.policy.QuotaPolicy;
import io.github.joshuajj.haloaiconsole.security.OwnerAccessPolicy;
import io.github.joshuajj.haloaiconsole.security.ImageUploadPolicy;
import io.github.joshuajj.haloaiconsole.security.KubernetesNamePolicy;
import io.github.joshuajj.haloaiconsole.security.RemoteImageContentPolicy;
import io.github.joshuajj.haloaiconsole.extension.AiChatCallLog;
import io.github.joshuajj.haloaiconsole.extension.AiChatImageCache;
import io.github.joshuajj.haloaiconsole.extension.AiChatMessage;
import io.github.joshuajj.haloaiconsole.extension.AiChatSession;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.service.AttachmentService;
import org.springframework.beans.factory.annotation.Autowired;
import run.halo.app.core.user.service.RoleService;
import static io.github.joshuajj.haloaiconsole.api.OwnedConfigMaps.*;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class HaloAiConsoleEndpoint implements CustomEndpoint, DisposableBean {
  private static final Logger log = LoggerFactory.getLogger(HaloAiConsoleEndpoint.class);
  private static final int MAX_TITLE_LENGTH = 120;
  private static final int MAX_MEMORY_LENGTH = 20000;
  private static final int MAX_CONTENT_LENGTH = 200000;
  private static final int MAX_REASONING_LENGTH = 200000;
  private static final int MAX_MESSAGES_PER_SESSION = 300;
  private static final int MAX_REQUEST_MESSAGES = 30;
  private static final int MAX_REQUEST_CHARS = 80_000;
  private static final int MAX_REQUEST_IMAGES = 12;
  private static final int MAX_REQUEST_ATTACHMENTS = 20;
  private static final int MAX_STREAM_TEXT_LENGTH = 200_000;
  private static final int MAX_SESSION_JSON_LENGTH = 900_000;
  private static final int MAX_ATTACHMENTS_PER_MESSAGE = 20;
  private static final int MAX_IMAGES_PER_MESSAGE = 20;
  private static final int MAX_TAGS_PER_SESSION = 20;
  // Kept below the JSON request envelope and ConfigMap payload budget.
  private static final int MAX_DATA_URL_LENGTH = 700_000;
  private static final int MAX_JSON_REQUEST_BYTES = 1024 * 1024;
  private static final int MAX_EXPORT_LOGS = 10_000;
  private static final int MAX_EXPORT_JOBS = 10_000;
  private static final int MAX_IMAGE_RESULTS_PER_REQUEST = 4;
  private static final int MAX_IMAGE_DIMENSION = 2_048;
  private static final long MAX_IMAGE_PIXELS = 4_194_304L;
  private static final long HARD_MAX_IMAGE_BYTES = 10L * 1024L * 1024L;
  private static final Duration IMAGE_JOB_TIMEOUT = Duration.ofMinutes(4);
  private static final Duration CHAT_JOB_TIMEOUT = Duration.ofMinutes(5);
  private static final Duration JOB_ERROR_WRITE_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration IMAGE_ROLLBACK_TIMEOUT = Duration.ofSeconds(5);
  private static final Semaphore IMAGE_UPLOAD_PERMITS = new Semaphore(2, true);
  private static final Set<String> ROLES = Set.of("user", "assistant");
  private static final Set<String> AUXILIARY_OPERATIONS = Set.of(
    "title-generation", "conversation-summary", "context-compression"
  );
  private static final Set<String> ADMIN_AUTHORITIES = Set.of(
    "plugin:halo-ai-console:admin",
    "plugin:halo-ai-console:call-log-all",
    "role-template-halo-ai-console-admin",
    "ROLE_role-template-halo-ai-console-admin",
    "super-role",
    "ROLE_super-role"
  );
  private static final String INSTANCE_CONFIG_MAP_PREFIX = "halo-ai-console-instance-";
  private static final long INSTANCE_HEARTBEAT_TTL_MS = 35_000L;
  // Keep a small deletion marker long enough to reject delayed browser writes.
  private static final long SESSION_TOMBSTONE_RETENTION_MS = Duration.ofDays(30).toMillis();
  private static final String LOG_KEY_PREFIX = "log:";
  private static final String IMAGE_KEY_PREFIX = "image:";
  private static final String JOB_KEY_PREFIX = "job:";
  private static final String LEGACY_MIGRATION_KEY = "migration:legacy";
  private static final String SETTINGS_KEY = "settings";
  private static final String GLOBAL_CONFIG_MAP = "halo-ai-console-config";
  private static final String GLOBAL_CONFIG_GROUP = "basic";

  private final ReactiveExtensionClient client;
  private final AiFoundationModelInvoker modelInvoker;
  private final AttachmentService attachmentService;
  private final ConsoleAttachmentStore uploads;
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final DailyUsage usage = new DailyUsage(objectMapper);
  private final String instanceId = safeName("instance", UUID.randomUUID().toString());
  private record Execution(UsageReservation reservation, Map<String, Object> state, Disposable.Swap handle) {}
  private final Map<String, Execution> runningJobs = new ConcurrentHashMap<>();
  private final Set<java.util.concurrent.CompletableFuture<Void>> cleanups = ConcurrentHashMap.newKeySet();
  private final reactor.core.publisher.Sinks.Empty<Void> stopped = reactor.core.publisher.Sinks.empty();
  final JobEventRegistry jobEvents = new JobEventRegistry();
  private final List<Disposable> lifecycleDisposables = new CopyOnWriteArrayList<>();
  private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

  private final OwnedConfigMaps storage;
  private final RoleService roles;

  @Autowired
  public HaloAiConsoleEndpoint(ReactiveExtensionClient client,
    AiFoundationModelInvoker modelInvoker, AttachmentService attachmentService, RoleService roles) {
    this(client, modelInvoker, attachmentService, roles, true);
  }

  HaloAiConsoleEndpoint(ReactiveExtensionClient client,
    AiFoundationModelInvoker modelInvoker, AttachmentService attachmentService, RoleService roles, boolean schedule) {
    this.roles = roles;
    this.storage = new OwnedConfigMaps(client, objectMapper);
    this.client = client;
    this.modelInvoker = modelInvoker;
    this.attachmentService = attachmentService;
    this.uploads = new ConsoleAttachmentStore(client, attachmentService, storage);
    if (!schedule) return;
    lifecycleDisposables.add(Flux.interval(Duration.ZERO, Duration.ofSeconds(10))
      .onBackpressureDrop()
      .concatMap(tick -> heartbeatInstance().onErrorResume(error -> {
        log.warn("Cannot update AI Console heartbeat ({})", error.getClass().getSimpleName());
        return Mono.empty();
      }), 1)
      .subscribe());
    lifecycleDisposables.add(Flux.interval(Duration.ofSeconds(15), Duration.ofMinutes(1))
      .onBackpressureDrop()
      .concatMap(tick -> Mono.defer(this::recoverJobs).onErrorResume(error -> {
        log.warn("Job recovery pass failed, will retry", error);
        return Mono.empty();
      }), 1)
      .subscribe());
    lifecycleDisposables.add(Flux.interval(Duration.ofMinutes(5), Duration.ofHours(6))
      .onBackpressureDrop()
      .concatMap(tick -> cleanupExpiredRecords().onErrorResume(error -> {
        log.warn("AI Console retention cleanup failed ({})", error.getClass().getSimpleName());
        return Mono.empty();
      }), 1)
      .subscribe());
  }

  @Override
  public void destroy() {
    if (!shuttingDown.compareAndSet(false, true)) {
      return;
    }
    stopped.tryEmitEmpty();
    lifecycleDisposables.forEach(Disposable::dispose);
    lifecycleDisposables.clear();
    var shutdownWrites = new ArrayList<Mono<Void>>();
    List<Execution> active;
    synchronized (runningJobs) {
      active = List.copyOf(runningJobs.values());
      runningJobs.clear();
    }
    for (var execution : active) {
      execution.handle().dispose();
      var reservation = execution.reservation();
      var state = new LinkedHashMap<>(execution.state());
      state.put("reasoningOpen", false);
      shutdownWrites.add(Flux.concatDelayError(
        updateJobAndSession(reservation.owner, reservation.jobId, state, "interrupted", "插件已停用或卸载，任务已中断。"),
        Mono.defer(() -> releaseUsageReservation(reservation))).then());
    }
    shutdownWrites.add(Mono.defer(() -> Flux.fromIterable(List.copyOf(cleanups))
      .flatMapDelayError(task -> Mono.fromFuture(task), 8, 1).then()));
    if (!shutdownWrites.isEmpty()) {
      try {
        Flux.<Void>concatDelayError(Flux.fromIterable(shutdownWrites))
          .then()
          .timeout(Duration.ofSeconds(8))
          .block();
      } catch (RuntimeException error) {
        log.warn("Failed to persist interrupted AI jobs during plugin shutdown.", error);
      }
    }
    jobEvents.completeAll();
    cleanups.forEach(task -> task.cancel(true));
  }

  private void trackCleanup(Mono<Void> cleanup) {
    var task = cleanup.timeout(Duration.ofSeconds(6)).toFuture();
    cleanups.add(task);
    task.whenComplete((ignored, error) -> {
      cleanups.remove(task);
      if (error != null) log.warn("AI Console cleanup incomplete ({})", error.getClass().getSimpleName());
    });
  }

  static final class UsageReservation {
    private final Account owner;
    private final String day;
    private final int promptTokens;
    private final int reservedTokens;
    private final String jobId;
    private boolean claimed;

    synchronized void handoff(Consumer<UsageReservation> start) {
      if (claimed) throw new IllegalStateException("创建已取消。");
      start.accept(this);
      claimed = true;
    }

    UsageReservation(Account owner, String day, int promptTokens, Integer reservedTokens, String jobId) {
      this.owner = owner;
      this.day = day;
      this.promptTokens = Math.max(0, promptTokens);
      this.reservedTokens = Math.max(this.promptTokens,
        reservedTokens == null ? this.promptTokens : reservedTokens);
      this.jobId = jobId;
    }
  }

  private static final class JobRecord {
    private final ConfigMap configMap;
    private final Map<String, Object> job;

    private JobRecord(ConfigMap configMap, Map<String, Object> job) {
      this.configMap = configMap;
      this.job = job;
    }
  }

  @Override
  public GroupVersion groupVersion() {
    return new GroupVersion("console.api.halo-ai-console.halo.run", "v1alpha1");
  }

  @Override
  public RouterFunction<ServerResponse> endpoint() {
    return RouterFunctions.route()
      .GET("/sessions-with-messages", this::listSessionsWithMessages)
      .PUT("/sessions/{name}/snapshot", this::saveSessionSnapshot)
      .DELETE("/sessions/{name}", this::deleteSession)
      .GET("/me/identity", this::currentIdentity)
      .GET("/me/export", this::exportOwnData)
      .DELETE("/me/data", this::deleteOwnData)
      .GET("/call-logs", this::listCallLogs)
      .GET("/call-logs/all", this::listAllCallLogs)
      .POST("/call-logs", this::createCallLog)
      .GET("/audit-logs", this::listOwnAuditLogs)
      .GET("/audit-logs/all", this::listAllCallLogs)
      .GET("/global-settings", this::getGlobalSettings)
      .GET("/assets/dompurify.min.js", this::domPurifyAsset)
      .GET("/settings", this::getSettings)
      .PUT("/settings", this::saveSettings)
      .POST("/attachments/upload", this::uploadAttachment)
      .POST("/jobs/chat", this::createChatJob)
      .POST("/jobs/image", this::createImageJob)
      .POST("/models/{name}/generate-text", this::generateText)
      .GET("/jobs/recoverable", this::listRecoverableJobs)
      .GET("/jobs/{name}", this::getJob)
      .GET("/jobs/{name}/events", this::jobEvents)
      .POST("/jobs/{name}/cancel", this::cancelJob)
      .GET("/image-caches/{name}", this::getImageCache)
      .POST("/image-caches", this::createImageCache)
      .GET("/migration/legacy/status", this::legacyMigrationStatus)
      .POST("/migration/legacy", this::migrateLegacyStorage)
      .build();
  }

  Mono<ServerResponse> listSessionsWithMessages(ServerRequest request) {
    return owner(request).flatMap(this::sessionsForExport)
      .flatMap(items -> ServerResponse.ok().bodyValue(items));
  }

  private Mono<ServerResponse> saveSessionSnapshot(ServerRequest request) {
    var name = safeName("chat", request.pathVariable("name"));
    return Mono.zip(owner(request), requestBodyMap(request))
      .flatMap(tuple -> {
        var owner = tuple.getT1();
        var body = tuple.getT2();
        var expectedOwner = stringValue(body.get("_expectedOwner"));
        if (!expectedOwner.isBlank() && !expectedOwner.equals(owner.name()) && !expectedOwner.equals(owner.namespace())) {
          throw new ResponseStatusException(HttpStatus.CONFLICT,
            "当前登录用户已变化，已拒绝保存其他用户的会话快照。");
        }
        var suppliedVersion = longValue(body.get("_baseVersion"));
        if (suppliedVersion == null) {
          throw new ResponseStatusException(HttpStatus.UPGRADE_REQUIRED,
            "客户端版本过旧，请刷新 Halo Console 后再保存会话。");
        }
        if (suppliedVersion < 0) {
          throw new ResponseStatusException(HttpStatus.CONFLICT,
            "会话版本无效，请刷新页面后重试。");
        }
        return settingsFor(owner).flatMap(settings -> {
          var maxImageBytes = maxImageBytes(settings);
          var snapshot = normalizeSessionSnapshot(name, owner.name(), body, maxImageBytes);
          return updateSessionStore(owner, name, data -> {
            var storedSession = readMapValue(data.get("session"));
            var storedVersion = sessionVersion(storedSession);
            var tombstoneVersion = nullToZero(longValue(data.get("tombstoneVersion")));
            var currentVersion = Math.max(storedVersion, tombstoneVersion);
            if (suppliedVersion != null && suppliedVersion != currentVersion) {
              throw new ResponseStatusException(HttpStatus.CONFLICT,
                "会话已在其他页面更新或删除，请刷新后重试。");
            }
            var storedCreatedAt = longValue(storedSession.get("createdAt"));
            if (storedCreatedAt != null && storedCreatedAt > 0) {
              snapshot.put("createdAt", storedCreatedAt);
            }
            snapshot.put("updatedAt", System.currentTimeMillis());
            snapshot.put("_version", currentVersion + 1);
            enforceSessionSize(snapshot);
            data.remove("tombstoneVersion");
            data.remove("deletedAt");
            data.put("session", writeMapValue(snapshot));
          })
            .then(ServerResponse.ok().bodyValue(snapshot));
        });
      });
  }

  Mono<ServerResponse> deleteSession(ServerRequest request) {
    var name = safeName("chat", request.pathVariable("name"));
    return owner(request)
      .flatMap(owner -> deleteSessionStore(owner, name)
        .then(storage.fetch(owner, STORE, "")
          .filter(store -> store.getData().containsKey(sessionKey(name)))
          .flatMap(store -> updateStore(owner, data -> data.remove(sessionKey(name))))))
      .then(ServerResponse.noContent().build());
  }

  Mono<ServerResponse> exportOwnData(ServerRequest request) {
    return owner(request).flatMap(owner -> Mono.zip(
        sessionsForExport(owner),
        settingsFor(owner),
        logFluxFor(owner).take(MAX_EXPORT_LOGS + 1L).collectList(),
        jobRecordsForOwner(owner).take(MAX_EXPORT_JOBS + 1L).map(record -> record.job).collectList(),
        storage.unverified(owner).collectList()
      )
      .map(tuple -> {
        var result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", "1");
        result.put("exportedAt", System.currentTimeMillis());
        result.put("owner", owner.name());
        result.put("sessions", tuple.getT1());
        result.put("settings", tuple.getT2());
        var logs = tuple.getT3();
        var jobs = tuple.getT4();
        var logsTruncated = logs.size() > MAX_EXPORT_LOGS;
        var jobsTruncated = jobs.size() > MAX_EXPORT_JOBS;
        result.put("logs", logs.subList(0, Math.min(logs.size(), MAX_EXPORT_LOGS)));
        result.put("jobs", jobs.subList(0, Math.min(jobs.size(), MAX_EXPORT_JOBS)));
        result.put("logsLimit", MAX_EXPORT_LOGS);
        result.put("jobsLimit", MAX_EXPORT_JOBS);
        result.put("logsTruncated", logsTruncated);
        result.put("jobsTruncated", jobsTruncated);
        result.put("unverifiedResources", tuple.getT5());
        result.put("partialExport", logsTruncated || jobsTruncated || !tuple.getT5().isEmpty());
        result.put("attachments", attachmentReferences(tuple.getT1()));
        return result;
      })
      .flatMap(result -> ServerResponse.ok()
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(result)));
  }

  private Mono<ServerResponse> currentIdentity(ServerRequest request) {
    return owner(request).zipWith(permissions(request))
      .flatMap(tuple -> {
        var result = new LinkedHashMap<String, Object>();
        result.put("owner", tuple.getT1().name());
        result.put("accountKey", tuple.getT1().namespace());
        result.put("canViewAllLogs", tuple.getT2().admin());
        result.put("canViewAudit", tuple.getT2().audit());
        return ServerResponse.ok().bodyValue(result);
      });
  }

  Mono<ServerResponse> deleteOwnData(ServerRequest request) {
    return Mono.zip(owner(request), globalSettings()).flatMap(tuple -> {
      var owner = tuple.getT1();
      var deleteAuditLogs = Boolean.TRUE.equals(booleanValue(tuple.getT2().get("allowUserAuditLogDeletion")));
      var totals = new LinkedHashMap<String, Integer>();
      return cancelOwnerJobs(owner)
        .then(Flux.concat(
          deletionStep("personalStore", totals, clearOwnStore(owner, deleteAuditLogs)),
          deletionStep("sessions", totals, deleteOwnedConfigMaps(owner, SESSION)
            .map(item -> Map.of(isSessionTombstoned(item.getData()) ? "tombstones" : "sessions", 1))),
          deletionStep("jobs", totals, deleteOwnedConfigMaps(owner, JOB).map(item -> Map.of("jobs", 1))),
          deletionStep("usage", totals, deleteOwnedConfigMaps(owner, USAGE).map(item -> Map.of("usage", 1))),
          deletionStep("auditLogs", totals, deleteAuditLogs
            ? deleteOwnedConfigMaps(owner, LOG).map(item -> Map.of("auditLogs", 1)) : Flux.empty()),
          deletionStep("unverified", totals, storage.unverified(owner)
            .filter(kind -> deleteAuditLogs || !LOG.equals(kind))
            .collectList().flatMapMany(kinds -> kinds.isEmpty() ? Flux.empty()
              : Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                "部分历史记录无法确认归属，已保留并跳过。请联系管理员核验：" + String.join(", ", kinds)))))
        ).collectList())
        .map(steps -> {
          var failures = steps.stream()
            .filter(step -> !Boolean.TRUE.equals(step.get("success")))
            .collect(Collectors.toList());
          var deleted = totals.values().stream().mapToInt(Integer::intValue).sum();
          var result = new LinkedHashMap<String, Object>();
          result.put("success", failures.isEmpty());
          result.put("partialFailure", !failures.isEmpty() && (deleted > 0 || failures.size() < steps.size()));
          result.put("sessionsDeleted", totals.getOrDefault("sessions", 0));
          result.put("tombstonesDeleted", totals.getOrDefault("tombstones", 0));
          result.put("jobsDeleted", totals.getOrDefault("jobs", 0));
          result.put("usageRecordsDeleted", totals.getOrDefault("usage", 0));
          result.put("auditLogsDeleted", totals.getOrDefault("auditLogs", 0));
          result.put("imageCachesDeleted", totals.getOrDefault("imageCaches", 0));
          result.put("settingsDeleted", totals.getOrDefault("settings", 0));
          result.put("auditLogsRetained", !deleteAuditLogs);
          result.put("attachmentsDeleted", 0);
          result.put("attachmentsRetained", true);
          result.put("deletedCount", deleted);
          result.put("steps", steps);
          result.put("failures", failures);
          result.put("message", failures.isEmpty()
            ? (deleteAuditLogs
              ? "个人聊天数据和审计日志已删除。Halo 附件未被删除，需要单独处理。"
              : "个人聊天数据已删除。根据管理员策略，审计日志已保留。Halo 附件未被删除，需要单独处理。")
            : "部分个人数据未能删除。请查看失败明细，解决问题后重试。Halo 附件未被删除。");
          return result;
        })
        .flatMap(result -> ServerResponse.ok().bodyValue(result));
    });
  }

  Mono<ServerResponse> listCallLogs(ServerRequest request) {
    return owner(request).flatMap(owner -> logsFor(owner)
      .map(items -> items.stream().map(item -> {
        var summary = new LinkedHashMap<>(item);
        summary.keySet().removeAll(List.of("ipAddress", "userAgent", "operatingSystem", "browser"));
        return summary;
      }).toList())
      .flatMap(items -> ServerResponse.ok().bodyValue(items)));
  }

  Mono<ServerResponse> listOwnAuditLogs(ServerRequest request) {
    return permissions(request).filter(Permissions::audit)
      .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "该操作需要 AI 审计权限。")))
      .then(owner(request)).flatMap(owner -> logsFor(owner)
      .flatMap(items -> ServerResponse.ok().bodyValue(items)));
  }

  Mono<ServerResponse> listAllCallLogs(ServerRequest request) {
    var logs = client.list(
        ConfigMap.class,
        item -> isKind(item, LOG),
        Comparator.comparing(this::idOf)
      )
      .map(configMap -> readMapValue(configMap.getData() == null ? null : configMap.getData().get("log")));
    var legacyLogs = client.list(
        ConfigMap.class,
        item -> isKind(item, STORE),
        Comparator.comparing(this::idOf)
      )
      .flatMap(configMap -> Flux.fromIterable(configMap.getData() == null ? List.<Map.Entry<String, String>>of() : configMap.getData().entrySet())
        .filter(entry -> entry.getKey().startsWith(LOG_KEY_PREFIX))
        .map(entry -> readMapValue(entry.getValue())));
    return newest(requireAdminPermission(request).then(owner(request)).thenMany(logs.concatWith(legacyLogs)),
      300, item -> nullToZero(longValue(item.get("time"))))
      .flatMap(items -> ServerResponse.ok().bodyValue(items));
  }

  private Mono<ServerResponse> createCallLog(ServerRequest request) {
    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
      "调用日志仅由服务器在模型任务完成后写入，不能由浏览器创建。"));
  }

  Mono<ServerResponse> getImageCache(ServerRequest request) {
    var name = safeName("img", request.pathVariable("name"));
    return owner(request).flatMap(owner -> fetchStore(owner)
      .mapNotNull(store -> store.getData().get(IMAGE_KEY_PREFIX + name))
      .filter(value -> !value.isBlank())
      .map(this::readMapValue)
      .flatMap(saved -> ServerResponse.ok().bodyValue(saved))
      .switchIfEmpty(ServerResponse.notFound().build()));
  }

  private Mono<ServerResponse> createImageCache(ServerRequest request) {
    return Mono.zip(owner(request), requestBodyMap(request))
      .flatMap(tuple -> {
        var owner = tuple.getT1();
        return settingsFor(owner).flatMap(settings -> {
          var cache = imageCacheFromMap(owner.name(), tuple.getT2(), maxImageBytes(settings));
          var map = imageCacheToMap(cache);
          return updateStore(owner, data -> data.put(IMAGE_KEY_PREFIX + idOf(cache), writeMapValue(map)))
            .then(ServerResponse.ok().bodyValue(map));
        });
      });
  }

  private Mono<ServerResponse> getSettings(ServerRequest request) {
    return owner(request).flatMap(owner -> settingsFor(owner)
      .zipWith(storage.unverified(owner).hasElements())
      .flatMap(tuple -> {
        tuple.getT1().put("hasUnverifiedData", tuple.getT2());
        return ServerResponse.ok().bodyValue(tuple.getT1());
      }));
  }

  private Mono<ServerResponse> getGlobalSettings(ServerRequest request) {
    return requireAdminPermission(request).then(owner(request))
      .then(globalSettings())
      .flatMap(settings -> ServerResponse.ok().bodyValue(settings));
  }

  private Mono<ServerResponse> domPurifyAsset(ServerRequest request) {
    try (var input = getClass().getClassLoader().getResourceAsStream("assets/dompurify.min.js")) {
      if (input == null) {
        return ServerResponse.notFound().build();
      }
      return ServerResponse.ok()
        .contentType(MediaType.valueOf("application/javascript"))
        .bodyValue(input.readAllBytes());
    } catch (IOException e) {
      return Mono.error(new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取 DOMPurify 资源。"));
    }
  }

  private Mono<ServerResponse> saveSettings(ServerRequest request) {
    return Mono.zip(owner(request), requestBodyMap(request))
      .flatMap(tuple -> {
        var owner = tuple.getT1();
        var settings = validateSettings(tuple.getT2());
        return updateStore(owner, data -> data.put(SETTINGS_KEY, writeMapValue(settings)))
          .then(ServerResponse.ok().bodyValue(settings));
      });
  }

  Mono<Map<String, Object>> requestBodyMap(ServerRequest request) {
    return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), MAX_JSON_REQUEST_BYTES)
      .switchIfEmpty(Mono.error(badRequest("JSON 请求体不能为空。")))
      .onErrorMap(DataBufferLimitException.class,
        error -> badRequest("JSON 请求体超过 1 MiB 限制。"))
      .flatMap(buffer -> {
        try {
          var bytes = new byte[buffer.readableByteCount()];
          buffer.read(bytes);
          if (bytes.length == 0) {
            return Mono.error(badRequest("JSON 请求体不能为空。"));
          }
          return Mono.just(castMap(objectMapper.readValue(bytes,
            new TypeReference<Map<String, Object>>() {})));
        } catch (IOException | IllegalArgumentException error) {
          return Mono.error(badRequest("JSON 请求体格式无效。"));
        } finally {
          DataBufferUtils.release(buffer);
        }
      });
  }

  private Mono<ServerResponse> generateText(ServerRequest request) {
    return ensureActive().then(Mono.zip(owner(request), requestBodyMap(request), globalSettings()))
      .flatMap(tuple -> {
        var owner = tuple.getT1();
        var body = tuple.getT2();
        var globalSettings = tuple.getT3();
        var model = limitString(request.pathVariable("name"), 253);
        if (model.isBlank()) {
          throw badRequest("必须选择模型。");
        }
        enforceAllowedModel(model, globalSettings);
        var messages = listOfMaps(body.get("messages"));
        if (messages.isEmpty()) {
          throw badRequest("消息不能为空。");
        }
        validateAiRequestMessages(messages, globalSettings);
        return canonicalizeMessageAttachmentUrls(owner.name(), messages).flatMap(canonicalMessages -> {
          var maxOutputTokens = clampInt(body.get("maxOutputTokens"), 1, 8192, 1200);
          var startedAt = System.currentTimeMillis();
          var promptTokens = estimateRequestTokens(canonicalMessages);
          var operation = auxiliaryOperation(body.get("operation"));
          var jobId = nextJobId();
          var meta = requestAuditMeta(request);
          var resultRef = new java.util.concurrent.atomic.AtomicReference<AiFoundationModelInvoker.TextResult>();
          return Mono.usingWhen(reserveUsage(owner, globalSettings, promptTokens, maxOutputTokens, jobId),
              reservation -> Mono.defer(() -> modelInvoker.generateText(model, canonicalMessages, maxOutputTokens))
                .switchIfEmpty(Mono.error(new IllegalStateException("模型没有返回结果。")))
                .doOnNext(resultRef::set),
              reservation -> {
                var result = resultRef.get();
                int output = tokenValue(result.outputTokens(),
                  estimateTokens(stringValue(result.text()) + stringValue(result.reasoning())));
                return settleTextCall(reservation, saveAuthoritativeLog(reservation, operation, model,
                  "success", "", startedAt, result.inputTokens(), output, result.totalTokens(), meta));
              },
              (reservation, error) -> settleTextCall(reservation, saveAuthoritativeLog(reservation,
                operation, model, "error", limitString(cleanAiFoundationError(error), 4000),
                startedAt, null, null, null, meta)),
              reservation -> Mono.fromRunnable(() -> trackCleanup(settleTextCall(reservation,
                saveAuthoritativeLog(reservation, operation, model,
                  shuttingDown.get() ? "interrupted" : "cancelled", "文本请求已中断。",
                  startedAt, null, null, null, meta)))))
            .takeUntilOther(stopped.asMono())
            .flatMap(result -> {
              var response = new LinkedHashMap<String, Object>();
              var limit = clampInt(globalSettings.get("maxOutputCharacters"), 4000,
                MAX_STREAM_TEXT_LENGTH, MAX_STREAM_TEXT_LENGTH);
              var text = limitString(result.text(), limit);
              response.put("text", text);
              response.put("reasoning", limitString(result.reasoning(), limit - text.length()));
              response.put("inputTokens", result.inputTokens());
              response.put("outputTokens", result.outputTokens());
              response.put("totalTokens", result.totalTokens());
              return ServerResponse.ok().bodyValue(response);
            });
        });
      });
  }

  private Mono<Void> settleTextCall(UsageReservation reservation, Mono<Void> audit) {
    return Flux.concatDelayError(audit, Mono.defer(() -> releaseUsageReservation(reservation))).then();
  }

  private Mono<ServerResponse> createChatJob(ServerRequest request) {
    return ensureActive().then(Mono.zip(owner(request), requestBodyMap(request), globalSettings()))
      .flatMap(tuple -> {
        var owner = tuple.getT1();
        var body = tuple.getT2();
        var globalSettings = tuple.getT3();
        return settingsFor(owner).flatMap(settings -> {
          var sessionBody = castMapValue(body.get("session"));
          var sessionId = safeName("chat", stringValue(sessionBody.get("id")));
          if (sessionId.isBlank()) {
            throw badRequest("缺少会话标识。");
          }
          var assistant = castMapValue(body.get("assistant"));
          var assistantId = stringValue(assistant.get("id"));
          if (assistantId.isBlank()) {
            throw badRequest("缺少 AI 回复消息标识。");
          }
          var model = stringValue(body.get("model"));
          if (model.isBlank()) {
            throw badRequest("必须选择模型。");
          }
          enforceAllowedModel(model, globalSettings);
          var requestMessages = listOfMaps(body.get("requestMessages"));
          if (requestMessages.isEmpty()) {
            throw badRequest("请求消息不能为空。");
          }
          validateAiRequestMessages(requestMessages, globalSettings);
          return canonicalizeMessageAttachmentUrls(owner.name(), requestMessages).flatMap(canonicalMessages -> {
            var normalizedSession = normalizeSessionSnapshot(sessionId, owner.name(), sessionBody, maxImageBytes(settings));
            var jobId = nextJobId();
            var promptTokens = estimateRequestTokens(canonicalMessages);
            var now = System.currentTimeMillis();
            var job = new LinkedHashMap<String, Object>();
            job.put("id", jobId);
            job.put("type", "chat");
            job.put("owner", owner.name());
            job.put("sessionId", sessionId);
            job.put("assistantId", assistantId);
            job.put("model", model);
            job.put("status", "running");
            job.put("createdAt", now);
            job.put("updatedAt", now);
            job.put("promptTokens", promptTokens);
            job.put("completionTokens", 0);
            job.put("totalTokens", promptTokens);
            job.put("content", "");
            job.put("reasoning", "");
            job.put("reasoningOpen", true);
            job.put("instanceId", instanceId);
            job.put("heartbeatAt", now);
            job.putAll(requestAuditMeta(request));
            return createReservedJob(reserveUsage(owner, globalSettings, promptTokens, 4096, jobId),
              saveSessionForJob(owner, sessionId, normalizedSession, assistantId), job,
              reservation -> runChatJob(owner, sessionId, assistantId, jobId, model,
                canonicalMessages, promptTokens, globalSettings, reservation));
          });
        });
      });
  }

  private Mono<ServerResponse> createImageJob(ServerRequest request) {
    return ensureActive().then(Mono.zip(owner(request), requestBodyMap(request), globalSettings()))
      .flatMap(tuple -> {
        var owner = tuple.getT1();
        var body = tuple.getT2();
        var globalSettings = tuple.getT3();
        var sessionBody = castMapValue(body.get("session"));
        var sessionId = safeName("chat", stringValue(sessionBody.get("id")));
        var assistant = castMapValue(body.get("assistant"));
        var assistantId = stringValue(assistant.get("id"));
        var model = stringValue(body.get("model"));
        var prompt = limitString(stringValue(body.get("prompt")), 12_000);
        var payload = castMapValue(body.get("payload"));
        if (sessionId.isBlank() || assistantId.isBlank() || model.isBlank() || prompt.isBlank()) {
            throw badRequest("图像生成任务缺少会话标识、AI 回复标识、模型或提示词。");
        }
        enforceAllowedModel(model, globalSettings);
        validateImagePayload(payload, globalSettings);
        return canonicalizeImagePayload(owner.name(), payload).flatMap(canonicalPayload -> {
          var normalizedSession = normalizeSessionSnapshot(sessionId, owner.name(), sessionBody, maxImageBytes(globalSettings));
          var jobId = nextJobId();
          var now = System.currentTimeMillis();
          var promptTokens = estimateImagePromptTokens(stringValue(canonicalPayload.get("prompt")), canonicalPayload);
          var job = new LinkedHashMap<String, Object>();
          job.put("id", jobId);
          job.put("type", "image");
          job.put("owner", owner.name());
          job.put("sessionId", sessionId);
          job.put("assistantId", assistantId);
          job.put("model", model);
          job.put("status", "running");
          job.put("createdAt", now);
          job.put("updatedAt", now);
          job.put("promptTokens", promptTokens);
          job.put("completionTokens", 0);
          job.put("totalTokens", promptTokens);
          job.put("content", "正在生成图像...");
          job.put("images", List.of());
          job.put("instanceId", instanceId);
          job.put("heartbeatAt", now);
          job.putAll(requestAuditMeta(request));
          var aiPayload = toAiFoundationImagePayload(canonicalPayload);
          return createReservedJob(reserveUsage(owner, globalSettings, promptTokens, 4096, jobId),
            saveSessionForJob(owner, sessionId, normalizedSession, assistantId), job,
            reservation -> runImageJobV2(owner, sessionId, assistantId, jobId, model, aiPayload,
              promptTokens, globalSettings, reservation));
        });
      });
  }

  Mono<ServerResponse> createReservedJob(Mono<UsageReservation> reserve,
    Mono<Map<String, Object>> session, Map<String, Object> job, Consumer<UsageReservation> start) {
    return Mono.usingWhen(reserve, reservation -> session
        .switchIfEmpty(Mono.error(new IllegalStateException("会话保存失败，请重试。")))
        .flatMap(saved -> {
          job.put("reservedTokens", reservation.reservedTokens);
          job.put("sessionVersion", sessionVersion(saved));
          return saveJob(reservation.owner, reservation.jobId, job, reservation.day)
            .then(Mono.fromRunnable(() -> reservation.handoff(start)))
            .then(ServerResponse.ok().bodyValue(job));
        }),
      this::releaseBeforeStart, (reservation, error) -> releaseBeforeStart(reservation),
      reservation -> Mono.fromRunnable(() -> trackCleanup(releaseBeforeStart(reservation))))
      .takeUntilOther(stopped.asMono());
  }

  private Mono<Void> releaseBeforeStart(UsageReservation reservation) {
    synchronized (reservation) {
      if (reservation.claimed) return Mono.empty();
      reservation.claimed = true;
      return releaseUsageReservation(reservation);
    }
  }

  private Mono<ServerResponse> getJob(ServerRequest request) {
    var jobId = safeName("job", request.pathVariable("name"));
    return owner(request).flatMap(owner -> fetchJob(owner, jobId)
      .flatMap(job -> ServerResponse.ok().bodyValue(job))
      .switchIfEmpty(ServerResponse.notFound().build()));
  }

  /**
   * Returns the persisted Job state for the current owner after a browser reconnect. The Job
   * record, rather than an SSE connection, is the source of truth for recovery.
   */
  private Mono<ServerResponse> listRecoverableJobs(ServerRequest request) {
    return owner(request).flatMap(this::recoverableJobs)
      .flatMap(jobs -> ServerResponse.ok().bodyValue(jobs));
  }

  Mono<List<Map<String, Object>>> recoverableJobs(Account owner) {
    var cutoff = System.currentTimeMillis() - Duration.ofMinutes(10).toMillis();
    return jobRecordsForOwner(owner)
      .map(record -> record.job)
      .publish(records -> Flux.merge(
        records.filter(job -> JobLifecyclePolicy.isActive(job.get("status"))),
        newest(records.filter(job -> JobLifecyclePolicy.isTerminal(job.get("status")) && jobUpdatedAt(job) >= cutoff),
          100, this::jobUpdatedAt).flatMapMany(Flux::fromIterable)))
      .collectList();
  }

  private Mono<ServerResponse> jobEvents(ServerRequest request) {
    var jobId = safeName("job", request.pathVariable("name"));
    return owner(request).flatMap(owner -> fetchJob(owner, jobId).flatMap(initial -> {
      var key = runningJobKey(owner, jobId);
      var events = jobEvents.reconnectingStream(key, initial, () -> fetchJob(owner, jobId))
        .map(this::toJobSse);
      return ServerResponse.ok()
        .contentType(MediaType.TEXT_EVENT_STREAM)
        .body(events, new ParameterizedTypeReference<ServerSentEvent<Map<String, Object>>>() {});
    }).switchIfEmpty(ServerResponse.notFound().build()));
  }

  private ServerSentEvent<Map<String, Object>> toJobSse(Map<String, Object> job) {
    return ServerSentEvent.builder(job)
      .event("job")
      .id(stringValue(job.get("id")))
      .build();
  }

  private void emitJobEvent(Account owner, String jobId, Map<String, Object> job) {
    var key = runningJobKey(owner, jobId);
    jobEvents.emit(key, job);
  }

  private Map<String, Object> transientJobEvent(String jobId, Integer promptTokens, Map<String, Object> state,
    String status, String error) {
    var effectivePromptTokens = tokenValue(state.get("_actualInputTokens"), promptTokens);
    var completionTokens = completionTokens(state);
    var totalTokens = tokenValue(state.get("_actualTotalTokens"),
      effectivePromptTokens + completionTokens);
    var job = new LinkedHashMap<String, Object>();
    job.put("id", jobId);
    job.put("status", status);
    job.put("error", error);
    job.put("updatedAt", System.currentTimeMillis());
    job.put("content", state.get("content"));
    job.put("reasoning", state.get("reasoning"));
    job.put("reasoningOpen", state.get("reasoningOpen"));
    job.put("images", listOfStrings(state.get("images")));
    job.put("promptTokens", effectivePromptTokens);
    job.put("completionTokens", completionTokens);
    job.put("totalTokens", totalTokens);
    return job;
  }

  private boolean shouldPersistRunningState(Map<String, Object> state) {
    var now = System.currentTimeMillis();
    var last = nullToZero(longValue(state.get("_lastPersistAt")));
    if (last > 0 && now - last < 1500L) {
      return false;
    }
    state.put("_lastPersistAt", now);
    return true;
  }

  private Mono<ServerResponse> cancelJob(ServerRequest request) {
    var jobId = safeName("job", request.pathVariable("name"));
    return owner(request).flatMap(owner -> fetchJob(owner, jobId).flatMap(job -> {
      if (!JobLifecyclePolicy.isActive(job.get("status"))) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "任务已经结束，不能取消。");
      }
      var key = runningJobKey(owner, jobId);
      var execution = runningJobs.remove(key);
      if (execution != null) execution.handle().dispose();
      var state = execution == null ? cancellationState(job) : new LinkedHashMap<>(execution.state());
      state.put("reasoningOpen", false);
      var reservation = new UsageReservation(owner,
        dayKey(nullToZero(longValue(job.get("createdAt"))) > 0
          ? nullToZero(longValue(job.get("createdAt")))
          : System.currentTimeMillis()),
        intValue(job.get("promptTokens")) == null ? 0 : intValue(job.get("promptTokens")),
        intValue(job.get("reservedTokens")),
        jobId);
      return Flux.concatDelayError(
          updateJobAndSession(owner, jobId, state, "cancelled", "用户已停止生成。"),
          Mono.defer(() -> releaseUsageReservation(execution == null ? reservation : execution.reservation())))
        .then(fetchJob(owner, jobId))
        .flatMap(saved -> ServerResponse.ok().bodyValue(saved));
    }).switchIfEmpty(ServerResponse.notFound().build()));
  }

  private Map<String, Object> cancellationState(Map<String, Object> job) {
    var state = new LinkedHashMap<String, Object>();
    state.put("_type", stringValue(job.get("type")));
    state.put("_model", stringValue(job.get("model")));
    state.put("_sessionId", stringValue(job.get("sessionId")));
    state.put("_assistantId", stringValue(job.get("assistantId")));
    state.put("_jobId", stringValue(job.get("id")));
    state.put("_promptTokens", intValue(job.get("promptTokens")));
    state.put("_reservedTokens", intValue(job.get("reservedTokens")));
    state.put("content", job.get("content"));
    state.put("reasoning", job.get("reasoning"));
    state.put("reasoningOpen", false);
    state.put("images", listOfStrings(job.get("images")));
    return state;
  }

  Mono<Void> recoverJobs() {
    return jobRecords(true)
      .filter(record -> JobLifecyclePolicy.isActive(record.job.get("status"))
        || record.configMap.getData().containsKey("_pendingAudit"))
      .flatMap(record -> storage.account(stringValue(record.job.get("owner")))
        .flatMap(owner -> recoverJob(owner, record))
        .onErrorResume(error -> {
          log.warn("Job recovery pending for {} ({})", idOf(record.configMap), error.getClass().getSimpleName());
          return Mono.empty();
        }), 4).then();
  }

  private Mono<Void> recoverJob(Account owner, JobRecord record) {
    var job = record.job;
    var id = stringValue(job.get("id"));
    if (runningJobs.containsKey(runningJobKey(owner, id))) return Mono.empty();
    return storage.fetch(owner, JOB, id)
      .filter(item -> idOf(item).equals(idOf(record.configMap)))
      .flatMap(item -> {
        var latest = readMapValue(item.getData().get("job"));
        if (JobLifecyclePolicy.isTerminal(latest.get("status"))) {
          return settleJob(owner, id, item);
        }
        var instance = stringValue(latest.get("instanceId"));
        return isInstanceAlive(instance).flatMap(alive -> {
          if (!JobLifecyclePolicy.shouldInterrupt(alive, System.currentTimeMillis(),
            nullToZero(longValue(latest.get("heartbeatAt"))), Duration.ofMinutes(10).toMillis())) {
            return Mono.empty();
          }
          var created = nullToZero(longValue(latest.get("createdAt")));
          var reservation = new UsageReservation(owner, dayKey(created > 0 ? created : System.currentTimeMillis()),
            tokenValue(latest.get("promptTokens"), 0), intValue(latest.get("reservedTokens")), id);
          return updateJobAndSession(owner, id, cancellationState(latest), "interrupted",
              "Halo 重启或任务执行中断，请重新生成。")
            .then(releaseUsageReservation(reservation));
        });
      });
  }

  private Mono<Void> heartbeatInstance() {
    var name = instanceStoreName(instanceId);
    return client.fetch(ConfigMap.class, name)
      .switchIfEmpty(Mono.defer(() -> {
        var configMap = new ConfigMap();
        configMap.setMetadata(metadata(name));
        configMap.setData(new LinkedHashMap<>());
        return client.create(configMap);
      }))
      .flatMap(configMap -> {
        var data = configMap.getData() == null ? new LinkedHashMap<String, String>() : new LinkedHashMap<>(configMap.getData());
        data.put("instanceId", instanceId);
        data.put("heartbeatAt", String.valueOf(System.currentTimeMillis()));
        configMap.setData(data);
        return client.update(configMap);
      })
      .retryWhen(Retry.backoff(4, Duration.ofMillis(60)).filter(this::isOptimisticLockConflict))
      .then();
  }

  private Mono<Boolean> isInstanceAlive(String checkedInstanceId) {
    if (checkedInstanceId == null || checkedInstanceId.isBlank()) {
      return Mono.just(false);
    }
    return client.fetch(ConfigMap.class, instanceStoreName(checkedInstanceId))
      .map(configMap -> {
        var data = configMap.getData();
        var heartbeatAt = data == null ? 0L : nullToZero(longValue(data.get("heartbeatAt")));
        return System.currentTimeMillis() - heartbeatAt <= INSTANCE_HEARTBEAT_TTL_MS;
      })
      .defaultIfEmpty(false);
  }

  private Mono<ServerResponse> uploadAttachment(ServerRequest request) {
    return owner(request).flatMap(owner -> settingsFor(owner)
      .flatMap(settings -> throttleImageUpload(Mono.defer(request::multipartData).flatMap(parts -> {
        var file = firstFile(parts);
        var maxImageBytes = maxImageBytes(settings);
        if (file == null) {
          throw badRequest("请选择要上传的图片。");
        }
        var declaredLength = file.headers().getContentLength();
        if (declaredLength > maxImageBytes || declaredLength > HARD_MAX_IMAGE_BYTES) {
          throw badRequest("图片大小超过管理员配置的上限。");
        }
        return DataBufferUtils.join(file.content(), (int) Math.min(maxImageBytes, HARD_MAX_IMAGE_BYTES) + 1)
          .switchIfEmpty(Mono.error(badRequest("上传图片不能为空。")))
          .onErrorMap(DataBufferLimitException.class, e -> badRequest("图片大小超过管理员配置的上限。"))
          .flatMap(buffer -> {
            try {
              var bytes = new byte[buffer.readableByteCount()];
              buffer.read(bytes);
              if (bytes.length > maxImageBytes || bytes.length > HARD_MAX_IMAGE_BYTES) {
                throw badRequest("图片大小超过管理员配置的上限。");
              }
              return Mono.fromCallable(() -> ImageUploadPolicy.sanitize(bytes, maxImageBytes))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(ImageUploadPolicy.InvalidImageException.class,
                  error -> badRequest(error.getMessage()))
                .flatMap(image -> forwardAttachmentUpload(owner, image.bytes(),
                  MediaType.parseMediaType(image.mediaType())));
            } finally {
              DataBufferUtils.release(buffer);
            }
          });
      }))));
  }

  private Mono<ServerResponse> throttleImageUpload(Mono<ServerResponse> operation) {
    return Mono.defer(() -> {
      if (!IMAGE_UPLOAD_PERMITS.tryAcquire()) {
        return Mono.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
          "图片上传繁忙，请稍后重试。"));
      }
      return operation.timeout(Duration.ofMinutes(1))
        .onErrorMap(java.util.concurrent.TimeoutException.class, error ->
          new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "图片上传超时，请检查附件库后重试。"))
        .takeUntilOther(stopped.asMono())
        .doFinally(signal -> IMAGE_UPLOAD_PERMITS.release());
    });
  }

  Mono<ServerResponse> forwardAttachmentUpload(Account owner, byte[] bytes, MediaType mediaType) {
    var filename = "ai-upload-" + UUID.randomUUID() + ".png";
    return uploads.upload(owner, filename, bytes, mediaType)
      .flatMap(attachment -> attachmentService.getPermalink(attachment)
        .flatMap(permalink -> {
          // Halo metadata includes Java time values and internal storage annotations.
          // Only the public reference is needed by the chat client.
          var name = idOf(attachment);
          if (name.isBlank() || permalink.toString().isBlank()) {
            return Mono.error(new IllegalStateException("未能获取已上传附件的引用。"));
          }
          return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of(
            "metadata", Map.of("name", name),
            "spec", Map.of("mediaType", mediaType.toString(), "size", bytes.length, "displayName", filename),
            "status", Map.of("permalink", permalink.toString())));
        }))
      .switchIfEmpty(Mono.error(new IllegalStateException("附件服务未返回文件或访问链接。")))
      .doOnError(error -> log.warn("Halo Console attachment upload failed ({})", error.getClass().getSimpleName()))
      .onErrorMap(error -> new ResponseStatusException(HttpStatus.BAD_GATEWAY,
        "Halo 附件服务无法保存该图片，请检查附件存储策略后重试。", error));
  }

  Mono<ServerResponse> legacyMigrationStatus(ServerRequest request) {
    return requireAdminPermission(request).then(owner(request)).flatMap(owner -> fetchStore(owner)
      .flatMap(store -> {
        var result = new LinkedHashMap<String, Object>();
        var migration = store.getData().get(LEGACY_MIGRATION_KEY);
        if (migration != null && !migration.isBlank()) {
          result.put("sessions", 0);
          result.put("messages", 0);
          result.put("callLogs", 0);
          result.put("imageCaches", 0);
          result.put("total", 0);
          result.put("migrated", true);
          result.put("migration", readMapValue(migration));
          return ServerResponse.ok().bodyValue(result);
        }
        return Mono.zip(
            legacyRestItems(request, "halo-ai-sessions").map(items -> legacyItemsForOwner(items, owner.name()).size()),
            legacyRestItems(request, "halo-ai-messages").map(items -> legacyItemsForOwner(items, owner.name()).size()),
            legacyRestItems(request, "halo-ai-call-logs").map(items -> legacyItemsForOwner(items, owner.name()).size()),
            legacyRestItems(request, "halo-ai-image-caches").map(items -> legacyItemsForOwner(items, owner.name()).size())
          )
          .flatMap(tuple -> {
            result.put("sessions", tuple.getT1());
            result.put("messages", tuple.getT2());
            result.put("callLogs", tuple.getT3());
            result.put("imageCaches", tuple.getT4());
            result.put("total", tuple.getT1() + tuple.getT2() + tuple.getT3() + tuple.getT4());
            result.put("migrated", false);
            return ServerResponse.ok().bodyValue(result);
          })
          .onErrorResume(ResponseStatusException.class, failure -> {
            if (failure.getStatusCode() != HttpStatus.GONE) return Mono.error(failure);
            return ServerResponse.ok().bodyValue(Map.of(
              "available", false, "migrated", false,
              "warning", "旧版扩展索引不可用，无法确认数量。请从备份或旧版插件导出。"));
          });
      }));
  }

  private Mono<ServerResponse> migrateLegacyStorage(ServerRequest request) {
    return requireAdminPermission(request).then(owner(request)).flatMap(owner -> {
      var result = new LinkedHashMap<String, Object>();
      var warnings = new ArrayList<String>();
      result.put("deleteWarnings", warnings);
      result.put("legacyDeleteSkipped", true);
      warnings.add("Legacy extension objects were copied but not deleted because this Halo runtime reports missing indices for the old AI chat extension types.");
      return Mono.zip(
          legacyRestItems(request, "halo-ai-sessions").map(items -> legacyItemsForOwner(items, owner.name())),
          legacyRestItems(request, "halo-ai-messages").map(items -> legacyItemsForOwner(items, owner.name())),
          legacyRestItems(request, "halo-ai-call-logs").map(items -> legacyItemsForOwner(items, owner.name())),
          legacyRestItems(request, "halo-ai-image-caches").map(items -> legacyItemsForOwner(items, owner.name()))
        )
        .flatMap(tuple -> {
          var messages = tuple.getT2().stream()
            .map(this::legacyMessageToMap)
            .sorted((left, right) -> Long.compare(nullToZero(longValue(left.get("createdAt"))), nullToZero(longValue(right.get("createdAt")))))
            .collect(Collectors.toList());
          var sessions = tuple.getT1().stream()
            .map(session -> legacySessionToMap(session, messages.stream()
              .filter(message -> metadataName(session).equals(stringValue(message.get("sessionId"))))
              .collect(Collectors.toList())))
            .sorted((left, right) -> Long.compare(nullToZero(longValue(left.get("createdAt"))), nullToZero(longValue(right.get("createdAt")))))
            .collect(Collectors.toList());
          var callLogs = tuple.getT3().stream().map(this::legacySpecToMap).collect(Collectors.toList());
          var imageCaches = tuple.getT4().stream().map(this::legacySpecToMap).collect(Collectors.toList());
          result.put("sessions", sessions.size());
          result.put("messages", messages.size());
          result.put("callLogs", callLogs.size());
          result.put("imageCaches", imageCaches.size());
          var marker = new LinkedHashMap<String, Object>();
          marker.put("completedAt", System.currentTimeMillis());
          marker.put("sessions", result.get("sessions"));
          marker.put("messages", result.get("messages"));
          marker.put("callLogs", result.get("callLogs"));
          marker.put("imageCaches", result.get("imageCaches"));
          marker.put("legacyDeleteSkipped", result.get("legacyDeleteSkipped"));
          marker.put("deleteWarnings", result.get("deleteWarnings"));
          return updateStore(owner, data -> {
              for (var session : sessions) {
                data.put(sessionKey(stringValue(session.get("id"))), writeMapValue(session));
              }
              for (var log : callLogs) {
                data.put(LOG_KEY_PREFIX + safeName("log",
                  stringValue(log.get("time")) + "-" + stringValue(log.get("model"))), writeMapValue(log));
              }
              for (var image : imageCaches) {
                data.put(IMAGE_KEY_PREFIX + safeName("img",
                  stringValue(image.get("messageId")) + "-" + stringValue(image.get("sourceUrl"))), writeMapValue(image));
              }
              data.put(LEGACY_MIGRATION_KEY, writeMapValue(marker));
            })
            .thenReturn(result);
        })
        .flatMap(ignored -> ServerResponse.ok().bodyValue(result));
    });
  }

  private Mono<Account> owner(ServerRequest request) {
    return request.principal()
      .map(Principal::getName)
      .map(String::trim)
      .filter(name -> !name.isBlank())
      .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED,
        "请先登录后再使用 AI 聊天。")))
      .flatMap(storage::account)
      .map(account -> {
        var expected = request.headers().firstHeader("X-Halo-AI-Account");
        if (expected != null && !expected.equals(account.namespace())) {
          throw new ResponseStatusException(HttpStatus.CONFLICT, "账号已切换，请刷新页面后重试。");
        }
        return account;
      });
  }

  private Mono<List<Map<String, Object>>> legacyRestItems(ServerRequest request, String plural) {
    return Mono.error(new ResponseStatusException(HttpStatus.GONE,
      "旧版扩展数据无法在当前 Halo 运行时安全读取。请使用备份或在旧版插件环境中导出后再迁移。"));
  }

  private Mono<List<Map<String, Object>>> legacyRestItemsPage(ServerRequest request, String plural, int page,
    List<Map<String, Object>> accumulated) {
    return legacyRestItems(request, plural);
  }

  private List<Map<String, Object>> legacyItemsForOwner(List<Map<String, Object>> items, String owner) {
    return items.stream()
      .filter(item -> owner.equals(stringValue(legacySpecToMap(item).get("owner"))))
      .collect(Collectors.toList());
  }

  private Map<String, Object> legacySessionToMap(Map<String, Object> item, List<Map<String, Object>> messages) {
    var spec = legacySpecToMap(item);
    var session = new LinkedHashMap<String, Object>();
    session.put("id", metadataName(item));
    session.put("title", limitString(stringValue(spec.get("title")), MAX_TITLE_LENGTH));
    session.put("memory", limitString(stringValue(spec.get("memory")), MAX_MEMORY_LENGTH));
    session.put("tags", cleanTags(listOfStrings(spec.get("tags"))));
    session.put("contextClearedAt", longValue(spec.get("contextClearedAt")));
    session.put("createdAt", longOrNow(spec.get("createdAt")));
    session.put("updatedAt", longOrNow(spec.get("updatedAt")));
    session.put("messages", messages);
    return session;
  }

  private Map<String, Object> legacyMessageToMap(Map<String, Object> item) {
    var spec = legacySpecToMap(item);
    var message = new LinkedHashMap<String, Object>();
    message.put("id", emptyToDefault(stringValue(spec.get("id")), metadataName(item)));
    message.put("sessionId", stringValue(spec.get("sessionId")));
    message.put("role", stringValue(spec.get("role")));
    message.put("favorite", booleanValue(spec.get("favorite")));
    message.put("content", limitString(stringValue(spec.get("content")), MAX_CONTENT_LENGTH));
    message.put("reasoning", limitString(stringValue(spec.get("reasoning")), MAX_REASONING_LENGTH));
    message.put("reasoningOpen", booleanValue(spec.get("reasoningOpen")));
    message.put("createdAt", longOrNow(spec.get("createdAt")));
    message.put("updatedAt", longValue(spec.get("updatedAt")));
    message.put("promptTokens", intValue(spec.get("promptTokens")));
    message.put("completionTokens", intValue(spec.get("completionTokens")));
    message.put("totalTokens", intValue(spec.get("totalTokens")));
    message.put("files", listOfMaps(spec.get("files")));
    message.put("images", listOfStrings(spec.get("images")));
    return message;
  }

  private Map<String, Object> legacySpecToMap(Map<String, Object> item) {
    return castMapValue(item.get("spec"));
  }

  private String metadataName(Map<String, Object> item) {
    return stringValue(castMapValue(item.get("metadata")).get("name"));
  }

  private Flux<AiChatSession> legacySessions(String owner) {
    return client.listAll(AiChatSession.class, new ListOptions(), Sort.unsorted())
      .filter(session -> session.getSpec() != null && owner.equals(session.getSpec().getOwner()))
      .sort(Comparator.comparing(session -> nullToZero(session.getSpec().getCreatedAt())));
  }

  private Flux<Map<String, Object>> legacyMessages(String owner, String sessionId) {
    return client.listAll(AiChatMessage.class, new ListOptions(), Sort.unsorted())
      .filter(message -> message.getSpec() != null && owner.equals(message.getSpec().getOwner()))
      .filter(message -> sessionId == null || sessionId.isBlank()
        || sessionId.equals(message.getSpec().getSessionId()))
      .sort(Comparator.comparing(message -> nullToZero(message.getSpec().getCreatedAt())))
      .map(this::messageToMap);
  }

  private Flux<AiChatMessage> legacyMessageObjects(String owner, String sessionId) {
    return client.listAll(AiChatMessage.class, new ListOptions(), Sort.unsorted())
      .filter(message -> message.getSpec() != null && owner.equals(message.getSpec().getOwner()))
      .filter(message -> sessionId == null || sessionId.isBlank()
        || sessionId.equals(message.getSpec().getSessionId()))
      .sort(Comparator.comparing(message -> nullToZero(message.getSpec().getCreatedAt())));
  }

  private Flux<AiChatCallLog> legacyCallLogs(String owner) {
    return client.listAll(AiChatCallLog.class, new ListOptions(), Sort.unsorted())
      .filter(log -> log.getSpec() != null && owner.equals(log.getSpec().getOwner()))
      .sort(Comparator.comparing(log -> nullToZero(log.getSpec().getTime())));
  }

  private Flux<AiChatImageCache> legacyImageCaches(String owner) {
    return client.listAll(AiChatImageCache.class, new ListOptions(), Sort.unsorted())
      .filter(image -> image.getSpec() != null && owner.equals(image.getSpec().getOwner()))
      .sort(Comparator.comparing(image -> nullToZero(image.getSpec().getCreatedAt())));
  }

  private Mono<List<Map<String, Object>>> messagesFor(String owner, String sessionId) {
    return legacyMessages(owner, sessionId).collectList();
  }

  private Mono<Void> deleteStaleMessages(String owner, String sessionId, Set<String> keepNames) {
    return client.list(
        AiChatMessage.class,
        message -> owner.equals(message.getSpec().getOwner())
          && sessionId.equals(message.getSpec().getSessionId()),
        Comparator.comparing(message -> nullToZero(message.getSpec().getCreatedAt()))
      )
      .filter(message -> !keepNames.contains(idOf(message)))
      .flatMap(client::delete)
      .then();
  }

  private Mono<Void> deleteLegacyMessages(String owner, String sessionId) {
    return legacyMessageObjects(owner, sessionId)
      .flatMap(client::delete)
      .then();
  }

  private Mono<Map<String, Object>> migrateLegacyCallLogs(Account owner, Map<String, Object> result) {
    var warnings = migrationWarnings(result);
    return legacyCallLogs(owner.name())
      .flatMap(log -> {
        var map = callLogToMap(log);
        return updateStore(owner, data -> data.put(LOG_KEY_PREFIX + safeName("log",
            stringValue(map.get("time")) + "-" + idOf(log)), writeMapValue(map)))
          .thenReturn(1);
      })
      .reduce(0, Integer::sum)
      .map(count -> {
        result.put("callLogs", count);
        return result;
      });
  }

  private Mono<Map<String, Object>> migrateLegacyImageCaches(Account owner, Map<String, Object> result) {
    var warnings = migrationWarnings(result);
    return legacyImageCaches(owner.name())
      .flatMap(image -> {
        var map = imageCacheToMap(image);
        return updateStore(owner, data -> data.put(IMAGE_KEY_PREFIX + idOf(image), writeMapValue(map)))
          .thenReturn(1);
      })
      .reduce(0, Integer::sum)
      .map(count -> {
        result.put("imageCaches", count);
        return result;
      });
  }

  @SuppressWarnings("unchecked")
  private List<String> migrationWarnings(Map<String, Object> result) {
    var warnings = result.get("deleteWarnings");
    if (warnings instanceof List<?> list) {
      return (List<String>) list;
    }
    var next = new ArrayList<String>();
    result.put("deleteWarnings", next);
    return next;
  }

  void startExecution(UsageReservation reservation, Map<String, Object> state, Mono<Void> work) {
    var key = runningJobKey(reservation.owner, reservation.jobId);
    var execution = new Execution(reservation, state, reactor.core.Disposables.swap());
    synchronized (runningJobs) {
      if (shuttingDown.get()) throw new IllegalStateException("插件正在停止。");
      if (runningJobs.putIfAbsent(key, execution) != null) throw new IllegalStateException("任务已启动。");
      execution.handle().update(work.doFinally(signal -> {
        if (runningJobs.remove(key, execution)) {
          trackCleanup(releaseUsageReservation(reservation));
        }
      }).subscribe(null, error -> log.warn("Job {} requires recovery", reservation.jobId, error)));
    }
  }

  private void runChatJob(Account owner, String sessionId, String assistantId, String jobId, String model,
    List<Map<String, Object>> requestMessages, Integer promptTokens, Map<String, Object> globalSettings,
    UsageReservation reservation) {
    runChatJob(owner, sessionId, assistantId, jobId, model, requestMessages, promptTokens,
      globalSettings, reservation, CHAT_JOB_TIMEOUT);
  }

  void runChatJob(Account owner, String sessionId, String assistantId, String jobId, String model,
    List<Map<String, Object>> requestMessages, Integer promptTokens, Map<String, Object> globalSettings,
    UsageReservation reservation, Duration timeout) {
    var state = new LinkedHashMap<String, Object>();
    state.put("content", "");
    state.put("reasoning", "");
    state.put("reasoningOpen", true);
    state.put("maxOutputCharacters", clampInt(globalSettings.get("maxOutputCharacters"), 4000, MAX_STREAM_TEXT_LENGTH, MAX_STREAM_TEXT_LENGTH));
    state.put("_type", "chat");
    state.put("_model", model);
    state.put("_sessionId", sessionId);
    state.put("_assistantId", assistantId);
    state.put("_jobId", jobId);
    state.put("_promptTokens", promptTokens);
    state.put("_reservedTokens", reservation.reservedTokens);
    state.put("_usageDay", reservation.day);
    var work = Mono.defer(() -> modelInvoker.streamText(model, requestMessages, 4096))
      .switchIfEmpty(Mono.error(new JobFailure("无法获取模型响应，请确认模型已启用并支持对话。")))
      .flatMap(stream -> stream.deltas()
        .concatMap(delta -> applyChatDelta(owner, jobId, promptTokens, state, delta))
        .then(stream.result().doOnNext(result -> applyChatResult(state, result)).then()))
      .then(Mono.defer(() -> {
        if (stringValue(state.get("content")).isBlank()) {
          var message = stringValue(state.get("reasoning")).isBlank()
            ? "模型未返回回复正文，请稍后重试或更换模型。"
            : "模型仅返回了思考过程，未返回回复正文，请缩短提示词或更换模型。";
          return Mono.error(new JobFailure(message));
        }
        return updateJobAndSession(owner, jobId, state, "success", "");
      }))
      .timeout(timeout)
      .onErrorResume(error -> updateJobAndSession(owner, jobId, state, "error",
        jobFailureMessage(error, "对话生成超时，请缩短提示词或稍后重试。")).timeout(JOB_ERROR_WRITE_TIMEOUT));
    startExecution(reservation, state, work);
  }

  private void runImageJobV2(Account owner, String sessionId, String assistantId, String jobId, String model,
    Map<String, Object> payload, Integer promptTokens, Map<String, Object> globalSettings,
    UsageReservation reservation) {
    runImageJobV2(owner, sessionId, assistantId, jobId, model, payload, promptTokens, globalSettings,
      reservation, IMAGE_JOB_TIMEOUT);
  }

  void runImageJobV2(Account owner, String sessionId, String assistantId, String jobId, String model,
    Map<String, Object> payload, Integer promptTokens, Map<String, Object> globalSettings,
    UsageReservation reservation, Duration timeout) {
    var state = new LinkedHashMap<String, Object>();
    state.put("content", "正在生成图像...");
    state.put("images", List.of());
    state.put("_type", "image");
    state.put("_model", model);
    state.put("_sessionId", sessionId);
    state.put("_assistantId", assistantId);
    state.put("_jobId", jobId);
    state.put("_promptTokens", promptTokens);
    state.put("_reservedTokens", reservation.reservedTokens);
    state.put("_usageDay", reservation.day);
    var maxImageBytes = maxImageBytes(globalSettings);
    var batch = new GeneratedImageBatch(jobId);
    var work = updateJobAndSession(owner, jobId, state, "running", "")
      .then(Mono.defer(() -> modelInvoker.generateImage(model, payload)))
      .switchIfEmpty(Mono.error(new JobFailure("图像模型未返回图片，请修改提示词或更换模型后重试。")))
      .flatMap(result -> {
        state.put("_actualInputTokens", result.inputTokens());
        state.put("_actualOutputTokens", result.outputTokens());
        state.put("_actualTotalTokens", result.totalTokens());
        if (result.images() == null || result.images().isEmpty()) {
          return Mono.<Void>error(new JobFailure("图像模型未返回图片，请修改提示词或更换模型后重试。"));
        }
        if (result.images().size() > MAX_IMAGE_RESULTS_PER_REQUEST) {
          return Mono.<Void>error(new JobFailure("模型返回的图片数量超过限制，请减少生成数量后重试。"));
        }
        return Flux.fromIterable(result.images())
          .concatMap(image -> persistGeneratedImage(owner, image, maxImageBytes, batch))
          .collectList()
          .flatMap(images -> {
            state.put("images", images);
            state.put("content", "已生成图像：");
            return updateJobAndSession(owner, jobId, state, "success", "", batch);
          });
      })
      .timeout(timeout)
      .onErrorResume(error -> updateJobAndSession(owner, jobId, state, "error",
        jobFailureMessage(error, "图像生成或附件保存超时，请稍后重试，或联系管理员检查模型和存储。"))
        .timeout(JOB_ERROR_WRITE_TIMEOUT))
      .doFinally(signal -> batch.rollbackUnlessCommitted());
    startExecution(reservation, state, work);
  }

  private Mono<Void> applyChatDelta(Account owner, String jobId,
    Integer promptTokens, Map<String, Object> state,
    AiFoundationModelInvoker.TextDelta delta) {
    if ("error".equals(delta.type())) {
      return Mono.error(new IllegalStateException(delta.error().isBlank()
        ? "AI Foundation 流式生成失败。"
        : delta.error()));
    }
    var maxOutput = clampInt(state.get("maxOutputCharacters"), 4000,
      MAX_STREAM_TEXT_LENGTH, MAX_STREAM_TEXT_LENGTH);
    if ("reasoning".equals(delta.type())) {
      appendOutputLimited(state, "reasoning", delta.text(), maxOutput,
        "AI 输出超过最大长度限制。");
    } else if ("text".equals(delta.type())) {
      if (!stringValue(state.get("reasoning")).isBlank()) {
        state.put("reasoningOpen", false);
      }
      appendOutputLimited(state, "content", delta.text(), maxOutput,
        "AI 输出超过最大长度限制。");
    } else {
      return Mono.empty();
    }
    emitJobEvent(owner, jobId, transientJobEvent(jobId, promptTokens, state, "running", ""));
    if (!shouldPersistRunningState(state)) {
      return Mono.empty();
    }
    return updateJobAndSession(owner, jobId, state, "running", "");
  }

  private void applyChatResult(Map<String, Object> state,
    AiFoundationModelInvoker.TextResult result) {
    var reasoning = stringValue(result.reasoning());
    var content = stringValue(result.text());
    var maxOutput = clampInt(state.get("maxOutputCharacters"), 4000,
      MAX_STREAM_TEXT_LENGTH, MAX_STREAM_TEXT_LENGTH);
    if (reasoning.length() + content.length() > maxOutput) {
      throw new IllegalStateException("AI 输出超过最大长度限制。");
    }
    if (!reasoning.isBlank()) {
      state.put("reasoning", reasoning);
    }
    if (!content.isBlank()) {
      state.put("content", content);
    }
    state.put("_actualInputTokens", result.inputTokens());
    state.put("_actualOutputTokens", result.outputTokens());
    state.put("_actualTotalTokens", result.totalTokens());
  }

  // Only locally constructed messages may bypass provider error redaction.
  private static final class JobFailure extends RuntimeException {
    JobFailure(String message) {
      super(message);
    }
  }

  private String jobFailureMessage(Throwable error, String timeoutMessage) {
    if (error instanceof JobFailure) return error.getMessage();
    if (error instanceof java.util.concurrent.TimeoutException) return timeoutMessage;
    return cleanAiFoundationError(error);
  }

  // An uploaded attachment already exists while its permalink is still pending. Transfer
  // ownership to the persisted Job only when its success write is actually acknowledged.
  private final class GeneratedImageBatch {
    private final String jobId;
    private final List<Attachment> pending = new ArrayList<>();
    private boolean closed;

    GeneratedImageBatch(String jobId) {
      this.jobId = jobId;
    }

    synchronized void uploaded(Attachment attachment) {
      if (closed) trackCleanup(rollback(attachment));
      else pending.add(attachment);
    }

    synchronized void commit() {
      closed = true;
      pending.clear();
    }

    synchronized void rollbackUnlessCommitted() {
      if (closed) return;
      closed = true;
      if (!pending.isEmpty()) {
        trackCleanup(Flux.fromIterable(List.copyOf(pending)).flatMap(this::rollback,
          MAX_IMAGE_RESULTS_PER_REQUEST).then());
        pending.clear();
      }
    }

    private Mono<Void> rollback(Attachment attachment) {
      return Mono.defer(() -> attachmentService.delete(attachment))
        .timeout(IMAGE_ROLLBACK_TIMEOUT)
        .onErrorResume(error -> {
          log.warn("Job {} could not roll back attachment {} ({})", jobId, idOf(attachment),
            error.getClass().getSimpleName());
          return Mono.empty();
        }).then();
    }
  }

  private Mono<String> persistGeneratedImage(Account owner, AiFoundationModelInvoker.GeneratedImage image,
    long maxImageBytes, GeneratedImageBatch batch) {
    return generatedImageBytes(image, maxImageBytes)
      .publishOn(Schedulers.boundedElastic())
      .map(bytes -> ImageUploadPolicy.sanitize(bytes, maxImageBytes))
      .flatMap(sanitized -> uploads.upload(owner, "ai-generated-" + UUID.randomUUID() + ".png", sanitized.bytes(),
          MediaType.parseMediaType(sanitized.mediaType()))
        .doOnNext(batch::uploaded)
        .flatMap(attachmentService::getPermalink))
      .map(uri -> normalizeGeneratedImageReference(uri.toString(), maxImageBytes))
      .filter(link -> !link.isBlank())
      .switchIfEmpty(Mono.error(new JobFailure("无法获取生成图片的访问链接，请联系管理员检查附件存储。")))
      .onErrorMap(error -> !(error instanceof JobFailure) && !(error instanceof java.util.concurrent.TimeoutException),
        error -> new JobFailure("生成图片校验或保存失败，请检查图片格式、大小和 Halo 附件存储。"));
  }

  private Mono<byte[]> generatedImageBytes(AiFoundationModelInvoker.GeneratedImage image, long maxImageBytes) {
    var limit = Math.min(maxImageBytes, HARD_MAX_IMAGE_BYTES);
    var base64 = stringValue(image == null ? null : image.base64());
    if (!base64.isBlank()) {
      var value = base64.startsWith("data:") ? base64.substring(base64.indexOf(',') + 1) : base64;
      return Mono.fromCallable(() -> RemoteImageContentPolicy.decodeBase64(value, limit))
        .subscribeOn(Schedulers.boundedElastic());
    }
    return GeneratedImageDownload.fetch(stringValue(image == null ? null : image.url()), limit);
  }

  // Never count a placeholder, cancellation notice or error message as provider output.
  private int completionTokens(Map<String, Object> state) {
    var reasoning = stringValue(state.get("reasoning"));
    var content = stringValue(state.get("content"));
    var estimate = "image".equals(state.get("_type")) || (reasoning.isBlank() && content.isBlank())
      ? 0 : estimateTokens(reasoning + "\n" + content);
    return tokenValue(state.get("_actualOutputTokens"), estimate);
  }

  Mono<Void> updateJobAndSession(Account owner, String jobId, Map<String, Object> state, String status,
    String error) {
    return updateJobAndSession(owner, jobId, state, status, error, null);
  }

  private Mono<Void> updateJobAndSession(Account owner, String jobId, Map<String, Object> state, String status,
    String error, GeneratedImageBatch batch) {
    var terminal = JobLifecyclePolicy.isTerminal(status);
    var type = stringValue(state.get("_type"));
    var sessionId = stringValue(state.get("_sessionId"));
    var promptTokens = tokenValue(state.get("_actualInputTokens"), intValue(state.get("_promptTokens")));
    var completionTokens = completionTokens(state);
    var totalTokens = tokenValue(state.get("_actualTotalTokens"), saturatedTokenSum(promptTokens, completionTokens));
    return fetchJob(owner, jobId).flatMap(job -> {
      if (JobLifecyclePolicy.isTerminal(job.get("status"))) return Mono.empty();
      var now = System.currentTimeMillis();
      job.put("status", status);
      job.put("error", error);
      job.put("updatedAt", now);
      job.put("instanceId", instanceId);
      job.put("heartbeatAt", now);
      job.put("promptTokens", promptTokens);
      job.put("completionTokens", completionTokens);
      job.put("totalTokens", totalTokens);
      var content = stringValue(state.get("content"));
      if ("image".equals(type)) {
        var failed = terminal && !"success".equals(status);
        if (failed) content = "cancelled".equals(status) ? "已停止生成。" : error;
        job.put("images", failed ? List.of() : listOfStrings(state.get("images")));
      } else {
        var reasoning = stringValue(state.get("reasoning"));
        if (terminal && content.isBlank()) {
          content = "cancelled".equals(status) ? "已停止生成。" : error;
        }
        job.put("reasoning", reasoning);
        job.put("reasoningOpen", !terminal && Boolean.TRUE.equals(state.get("reasoningOpen")));
      }
      job.put("content", content);
      if (terminal && writeMapValue(job).getBytes(StandardCharsets.UTF_8).length > MAX_SESSION_JSON_LENGTH) {
        compactFailedResult(job, "回复内容过大，无法保存，请缩短输出后重试。");
      }
      return updateSessionResult(owner, job)
        .onErrorResume(failure -> {
          if (!terminal) return Mono.error(failure);
          // A full or unavailable session must not prevent the Job, SSE and audit from finishing.
          log.warn("Job {} cannot merge reply into session ({})", jobId, failure.getClass().getSimpleName());
          compactFailedResult(job, "会话超出限制或写入失败，请新建会话后重试，或联系管理员检查存储。");
          return updateSessionResult(owner, job).onErrorResume(retryFailure -> {
            log.warn("Job {} cannot update session status ({})", jobId, retryFailure.getClass().getSimpleName());
            return Mono.empty();
          });
        })
        .defaultIfEmpty(Map.of())
        .flatMap(session -> {
          if (!session.isEmpty()) job.put("sessionVersion", sessionVersion(session));
          var audit = terminal
            ? AuditRecordFactory.create(owner.name(), sessionId, stringValue(session.get("title")),
              type, type, job.get("model"), stringValue(job.get("status")), stringValue(job.get("error")),
              nullToZero(longValue(job.get("createdAt"))), now, promptTokens,
              completionTokens, totalTokens, job) : null;
          return persistJobProgress(owner, jobId, job, audit, batch);
        });
    });
  }

  private void compactFailedResult(Map<String, Object> job, String explanation) {
    if ("success".equals(job.get("status"))) job.put("status", "error");
    job.put("error", explanation);
    job.put("content", explanation);
    if ("image".equals(job.get("type"))) job.put("images", List.of());
    else job.put("reasoning", "");
  }

  private Mono<AiChatSession> upsertSession(AiChatSession session) {
    return client.fetch(AiChatSession.class, idOf(session))
      .flatMap(existing -> {
        existing.setSpec(session.getSpec());
        existing.setStatus(session.getStatus());
        return client.update(existing);
      })
      .switchIfEmpty(client.create(session));
  }

  private Mono<AiChatMessage> upsertMessage(AiChatMessage message) {
    return client.fetch(AiChatMessage.class, idOf(message))
      .flatMap(existing -> {
        existing.setSpec(message.getSpec());
        return client.update(existing);
      })
      .switchIfEmpty(client.create(message));
  }

  private AiChatSession sessionFromMap(String name, String owner, Map<String, Object> body) {
    var session = new AiChatSession();
    session.setMetadata(metadata(name));
    var spec = new AiChatSession.SessionSpec();
    spec.setOwner(owner);
    spec.setTitle(limitString(stringValue(body.get("title")), MAX_TITLE_LENGTH));
    spec.setMemory(limitString(stringValue(body.get("memory")), MAX_MEMORY_LENGTH));
    spec.setTags(cleanTags(listOfStrings(body.get("tags"))));
    spec.setContextClearedAt(longValue(body.get("contextClearedAt")));
    // Cache retention must use a server-authoritative creation time.
    spec.setCreatedAt(System.currentTimeMillis());
    spec.setUpdatedAt(System.currentTimeMillis());
    session.setSpec(spec);
    return session;
  }

  private AiChatMessage messageFromMap(String sessionId, String owner, Map<String, Object> body, long maxImageBytes) {
    if (body == null) throw badRequest("会话消息不能为空，请检查 messages 列表。");
    var id = stringValue(body.get("id"));
    if (id.isBlank()) {
      throw badRequest("缺少消息标识。");
    }
    var role = stringValue(body.get("role"));
    if (!ROLES.contains(role)) {
      throw badRequest("不支持该消息角色。");
    }
    var message = new AiChatMessage();
    message.setMetadata(metadata(messageName(sessionId, id)));
    var spec = new AiChatMessage.MessageSpec();
    spec.setId(id);
    spec.setOwner(owner);
    spec.setSessionId(sessionId);
    spec.setRole(role);
    var generation = castMapValue(body.get("generation"));
    spec.setGenerationType(limitString(stringValue(generation.get("type")), 32));
    spec.setGenerationModel(limitString(stringValue(generation.get("model")), 253));
    spec.setFavorite(booleanValue(body.get("favorite")));
    spec.setContent(limitString(stringValue(body.get("content")), MAX_CONTENT_LENGTH));
    spec.setReasoning(limitString(stringValue(body.get("reasoning")), MAX_REASONING_LENGTH));
    spec.setReasoningOpen(booleanValue(body.get("reasoningOpen")));
    spec.setCreatedAt(longOrNow(body.get("createdAt")));
    spec.setUpdatedAt(longValue(body.get("updatedAt")));
    spec.setPromptTokens(intValue(body.get("promptTokens")));
    spec.setCompletionTokens(intValue(body.get("completionTokens")));
    spec.setTotalTokens(intValue(body.get("totalTokens")));
    List<AiChatMessage.Attachment> files;
    List<String> images;
    try {
      files = objectMapper.convertValue(body.get("files"), new TypeReference<List<AiChatMessage.Attachment>>() {});
      images = objectMapper.convertValue(body.get("images"), new TypeReference<List<String>>() {});
    } catch (IllegalArgumentException malformed) {
      // Jackson errors can contain user content. Only describe the accepted request shape.
      throw badRequest("消息附件格式无效，请检查 files 和 images 列表。附件媒体类型请使用 mediaType 字段。");
    }
    spec.setFiles(validateAttachments(files, maxImageBytes));
    spec.setImages(validateImages(images, maxImageBytes));
    message.setSpec(spec);
    return message;
  }

  private AiChatCallLog callLogFromMap(String owner, Map<String, Object> body) {
    var log = new AiChatCallLog();
    log.setMetadata(metadata(safeName("log", String.valueOf(System.currentTimeMillis()) + "-" + Math.random())));
    var spec = new AiChatCallLog.CallLogSpec();
    spec.setOwner(owner);
    spec.setSessionId(limitString(stringValue(body.get("sessionId")), 120));
    spec.setSessionTitle(limitString(stringValue(body.get("sessionTitle")), MAX_TITLE_LENGTH));
    spec.setType(limitString(stringValue(body.get("type")), 32));
    spec.setOperation(limitString(emptyToDefault(stringValue(body.get("operation")), stringValue(body.get("type"))), 40));
    spec.setModel(limitString(stringValue(body.get("model")), 160));
    spec.setStatus(limitString(stringValue(body.get("status")), 32));
    spec.setError(limitString(stringValue(body.get("error")), 4000));
    spec.setIpAddress(limitString(stringValue(body.get("ipAddress")), 128));
    spec.setUserAgent(limitString(stringValue(body.get("userAgent")), 500));
    spec.setBrowser(limitString(stringValue(body.get("browser")), 80));
    spec.setOperatingSystem(limitString(stringValue(body.get("operatingSystem")), 80));
    spec.setTime(longOrNow(body.get("time")));
    spec.setDurationMs(longValue(body.get("durationMs")));
    spec.setPromptTokens(intValue(body.get("promptTokens")));
    spec.setCompletionTokens(intValue(body.get("completionTokens")));
    spec.setTotalTokens(intValue(body.get("totalTokens")));
    log.setSpec(spec);
    return log;
  }

  private AiChatImageCache imageCacheFromMap(String owner, Map<String, Object> body, long maxImageBytes) {
    var sourceUrl = stringValue(body.get("sourceUrl"));
    var messageId = stringValue(body.get("messageId"));
    var cache = new AiChatImageCache();
    cache.setMetadata(metadata(safeName("img", messageId + "-" + sourceUrl)));
    var spec = new AiChatImageCache.ImageCacheSpec();
    spec.setOwner(owner);
    spec.setSessionId(limitString(stringValue(body.get("sessionId")), 120));
    spec.setMessageId(limitString(messageId, 120));
    spec.setSourceUrl(limitString(sourceUrl, 2048));
    var dataUrl = stringValue(body.get("dataUrl"));
    validateDataUrlSize(dataUrl, maxImageBytes);
    spec.setDataUrl(limitString(dataUrl, MAX_DATA_URL_LENGTH));
    spec.setMediaType(validateMediaType(stringValue(body.get("mediaType"))));
    spec.setCreatedAt(System.currentTimeMillis());
    cache.setSpec(spec);
    return cache;
  }

  private Map<String, Object> sessionToMap(AiChatSession session, List<Map<String, Object>> messages) {
    var spec = session.getSpec();
    var item = new LinkedHashMap<String, Object>();
    item.put("id", idOf(session));
    item.put("title", spec.getTitle());
    item.put("memory", spec.getMemory());
    item.put("tags", cleanTags(spec.getTags()));
    item.put("contextClearedAt", spec.getContextClearedAt());
    item.put("createdAt", spec.getCreatedAt());
    item.put("updatedAt", spec.getUpdatedAt());
    item.put("messages", messages);
    return item;
  }

  private Map<String, Object> messageToMap(AiChatMessage message) {
    var spec = message.getSpec();
    var item = new LinkedHashMap<String, Object>();
    item.put("id", emptyToDefault(spec.getId(), idOf(message)));
    item.put("role", spec.getRole());
    if (!stringValue(spec.getGenerationType()).isBlank() && !stringValue(spec.getGenerationModel()).isBlank()) {
      item.put("generation", Map.of("type", spec.getGenerationType(), "model", spec.getGenerationModel()));
    }
    item.put("favorite", Boolean.TRUE.equals(spec.getFavorite()));
    item.put("content", spec.getContent());
    item.put("reasoning", spec.getReasoning());
    item.put("reasoningOpen", spec.getReasoningOpen());
    item.put("createdAt", spec.getCreatedAt());
    item.put("updatedAt", spec.getUpdatedAt());
    item.put("promptTokens", spec.getPromptTokens());
    item.put("completionTokens", spec.getCompletionTokens());
    item.put("totalTokens", spec.getTotalTokens());
    item.put("files", spec.getFiles());
    item.put("images", spec.getImages());
    return item;
  }

  private Map<String, Object> callLogToMap(AiChatCallLog log) {
    return objectMapper.convertValue(log.getSpec(), new TypeReference<Map<String, Object>>() {});
  }

  private Map<String, Object> imageCacheToMap(AiChatImageCache cache) {
    return objectMapper.convertValue(cache.getSpec(), new TypeReference<Map<String, Object>>() {});
  }

  private Mono<ConfigMap> fetchStore(Account owner) {
    return storage.fetch(owner, STORE, "").switchIfEmpty(Mono.fromSupplier(() -> {
      var empty = new ConfigMap();
      empty.setData(new LinkedHashMap<>());
      return empty;
    }));
  }

  private Mono<ConfigMap> mutateOwned(Account owner, String kind, String id,
    Consumer<Map<String, String>> mutator) {
    return Mono.defer(() -> storage.fetchForWrite(owner, kind, id)
      .flatMap(item -> {
        var data = new LinkedHashMap<>(item.getData());
        mutator.accept(data);
        item.setData(data);
        return client.update(item);
      })
      .switchIfEmpty(Mono.defer(() -> {
        var data = new LinkedHashMap<String, String>();
        mutator.accept(data);
        return storage.create(owner, kind, id, data);
      })))
      .retryWhen(Retry.backoff(6, Duration.ofMillis(50)).filter(this::isOptimisticLockConflict));
  }

  private Mono<Map<String, Object>> fetchSessionSnapshot(Account owner, String sessionId) {
    return storage.fetch(owner, SESSION, sessionId)
      .map(configMap -> {
        var data = configMap.getData();
        if (isSessionTombstoned(data)) {
          var deleted = new LinkedHashMap<String, Object>();
          deleted.put("id", sessionId);
          deleted.put("_deleted", true);
          deleted.put("_version", nullToZero(longValue(data.get("tombstoneVersion"))));
          return deleted;
        }
        return readMapValue(data == null ? null : data.get("session"));
      })
      .filter(session -> !stringValue(session.get("id")).isBlank())
      .switchIfEmpty(fetchStore(owner)
        .map(store -> readMapValue(store.getData().get(sessionKey(sessionId))))
        .filter(session -> !stringValue(session.get("id")).isBlank()))
      .switchIfEmpty(Mono.defer(() -> {
        var session = new LinkedHashMap<String, Object>();
        session.put("id", sessionId);
        session.put("_version", 0L);
        session.put("title", "Halo AI");
        session.put("memory", "");
        session.put("createdAt", System.currentTimeMillis());
        session.put("updatedAt", System.currentTimeMillis());
        session.put("messages", new ArrayList<Map<String, Object>>());
        return Mono.just(session);
      }));
  }

  private Mono<ConfigMap> updateStore(Account owner, Consumer<Map<String, String>> mutator) {
    return mutateOwned(owner, STORE, "", mutator);
  }

  private Mono<ConfigMap> updateSessionStore(Account owner, String sessionId, Consumer<Map<String, String>> mutator) {
    return mutateOwned(owner, SESSION, sessionId, mutator);
  }

  // A deleted or quarantined conversation must never be recreated by a late Job.
  private Mono<Map<String, Object>> updateSessionResult(Account owner, Map<String, Object> job) {
    return updateSessionResult(owner, job, null);
  }

  private Mono<Map<String, Object>> updateSessionResult(Account owner, Map<String, Object> job,
    Long expectedVersion) {
    var sessionId = stringValue(job.get("sessionId"));
    return storage.fetch(owner, SESSION, sessionId)
      .filter(item -> item.getData().containsKey("session"))
      .flatMap(item -> {
        var data = new LinkedHashMap<>(item.getData());
        var session = readMapValue(data.get("session"));
        if (expectedVersion != null && sessionVersion(session) != expectedVersion) return Mono.empty();
        mergeJobResult(session, job);
        data.put("session", writeMapValue(session));
        item.setData(data);
        return client.update(item).thenReturn(session);
      })
      .retryWhen(Retry.backoff(4, Duration.ofMillis(60)).filter(this::isOptimisticLockConflict));
  }

  private Mono<Map<String, Object>> saveSessionForJob(Account owner, String sessionId,
    Map<String, Object> session, String assistantId) {
    return updateSessionStore(owner, sessionId, data -> {
      if (isSessionTombstoned(data)) {
        throw new ResponseStatusException(HttpStatus.CONFLICT,
          "会话已删除，不能继续创建任务或写入回复。");
      }
      var existing = readMapValue(data.get("session"));
      var merged = mergeSessionForJob(existing, session);
      validateReplySlot(listOfMaps(merged.get("messages")), assistantId);
      merged.put("_version", sessionVersion(existing) + 1);
      enforceSessionSize(merged);
      data.put("session", writeMapValue(merged));
    }).map(updated -> readMapValue(updated.getData().get("session")));
  }

  private void validateReplySlot(List<Map<String, Object>> messages, String assistantId) {
    var matches = messages.stream().filter(message -> assistantId.equals(message.get("id"))).toList();
    if (matches.size() > 1 || (!matches.isEmpty() && !"assistant".equals(matches.getFirst().get("role")))) {
      throw badRequest("AI 回复标识与其他消息冲突，请刷新会话后重试。");
    }
    if (messages.size() + (matches.isEmpty() ? 1 : 0) > MAX_MESSAGES_PER_SESSION) {
      throw badRequest("当前会话没有足够空间保存新回复，请新建会话后重试。");
    }
  }

  private boolean isSessionTombstoned(Map<String, String> data) {
    return data != null && !data.containsKey("session")
      && nullToZero(longValue(data.get("tombstoneVersion"))) > 0;
  }

  private Map<String, Object> mergeSessionForJob(Map<String, Object> existing,
    Map<String, Object> incoming) {
    if (stringValue(existing.get("id")).isBlank()) {
      return new LinkedHashMap<>(incoming);
    }
    var merged = new LinkedHashMap<String, Object>(existing);
    var messages = new ArrayList<Map<String, Object>>(listOfMaps(existing.get("messages")));
    var knownMessageIds = messages.stream()
      .map(message -> stringValue(message.get("id")))
      .filter(id -> !id.isBlank())
      .collect(Collectors.toSet());
    for (var message : listOfMaps(incoming.get("messages"))) {
      var messageId = stringValue(message.get("id"));
      if (!messageId.isBlank() && knownMessageIds.add(messageId)) {
        messages.add(new LinkedHashMap<>(message));
      }
    }
    merged.put("messages", messages);
    if (messages.size() > listOfMaps(existing.get("messages")).size()) {
      merged.put("updatedAt", Math.max(
        nullToZero(longValue(existing.get("updatedAt"))),
        nullToZero(longValue(incoming.get("updatedAt")))));
    }
    return merged;
  }

  private void mergeJobResult(Map<String, Object> session, Map<String, Object> job) {
    var assistantId = stringValue(job.get("assistantId"));
    var messages = listOfMaps(session.get("messages"));
    validateReplySlot(messages, assistantId);
    var assistant = messages.stream().filter(message -> assistantId.equals(message.get("id")))
      .findFirst().orElseGet(() -> {
        var reply = new LinkedHashMap<String, Object>();
        reply.put("id", assistantId);
        reply.put("role", "assistant");
        reply.put("createdAt", job.get("updatedAt"));
        messages.add(reply);
        return reply;
      });
    for (var key : List.of("content", "reasoning", "reasoningOpen", "images", "status", "updatedAt",
      "promptTokens", "completionTokens", "totalTokens")) {
      if (job.containsKey(key)) assistant.put(key, job.get(key));
    }
    assistant.put("streaming", JobLifecyclePolicy.isActive(job.get("status")));
    if (!stringValue(job.get("type")).isBlank() && !stringValue(job.get("model")).isBlank()) {
      assistant.put("generation", Map.of("type", job.get("type"), "model", job.get("model")));
    }
    session.put("messages", messages);
    session.put("_version", sessionVersion(session) + 1);
    enforceSessionSize(session);
  }

  private Mono<Void> saveJob(Account owner, String jobId, Map<String, Object> job, String day) {
    return mutateOwned(owner, JOB, jobId, data -> {
      var serialized = writeMapValue(job);
      if (serialized.getBytes(StandardCharsets.UTF_8).length > MAX_SESSION_JSON_LENGTH) throw new IllegalStateException("Job 快照过大，无法安全保存。");
      data.put("job", serialized);
      data.put("_usageDay", day);
    }).then();
  }

  private Mono<Void> persistJobProgress(Account owner, String id, Map<String, Object> job,
    Map<String, Object> audit, GeneratedImageBatch batch) {
    return storage.fetch(owner, JOB, id).flatMap(item -> {
      var data = new LinkedHashMap<>(item.getData());
      var current = readMapValue(data.get("job"));
      if (JobLifecyclePolicy.isTerminal(current.get("status"))) {
        // A concurrent cancellation can win between the session write and the Job CAS.
        // Restore its result only if our provisional reply is still the latest snapshot.
        var version = longValue(job.get("sessionVersion"));
        return version == null ? Mono.empty() : updateSessionResult(owner, current, version).then(Mono.empty());
      }
      var serialized = writeMapValue(job);
      if (serialized.getBytes(StandardCharsets.UTF_8).length > MAX_SESSION_JSON_LENGTH) {
        return Mono.error(new IllegalStateException("Job 快照过大，无法安全保存。"));
      }
      data.put("job", serialized);
      if (audit != null) data.put("_pendingAudit", writeMapValue(audit));
      item.setData(data);
      var write = client.update(item)
        .switchIfEmpty(Mono.error(new JobFailure("任务保存失败，请稍后刷新页面检查结果。")));
      if (audit == null) return write;
      // A failed acknowledgement need not mean the write failed. Check the exact persisted
      // result before rolling back its attachments, emitting an error or abandoning settlement.
      return write.onErrorResume(error -> storage.fetch(owner, JOB, id)
        .filter(saved -> serialized.equals(saved.getData().get("job")))
        .switchIfEmpty(Mono.error(error)));
    }).retryWhen(Retry.backoff(4, Duration.ofMillis(60)).filter(this::isOptimisticLockConflict))
      .flatMap(item -> {
        if (batch != null && "success".equals(job.get("status"))) batch.commit();
        emitJobEvent(owner, id, job);
        if (audit == null) return Mono.empty();
        // A committed model result must not become a model error on an accounting failure.
        return settleJob(owner, id, item).onErrorResume(error -> {
          log.warn("Job {} pending audit settlement ({})", id, error.getClass().getSimpleName());
          return Mono.empty();
        });
      });
  }

  private Mono<Void> settleJob(Account owner, String id, ConfigMap item) {
    var pending = item.getData().get("_pendingAudit");
    if (pending == null) return Mono.empty();
    var audit = readMapValue(pending);
    if (!owner.name().equals(audit.get("owner")) || longValue(audit.get("time")) == null
      || intValue(audit.get("totalTokens")) == null) {
      return Mono.error(new IllegalStateException("任务结算数据无效，请联系管理员。"));
    }
    // New calls settle on their reservation day even across midnight. Older receipts
    // must keep the finish-day convention under which they may already have been applied.
    var day = item.getData().getOrDefault("_usageDay", dayKey(longValue(audit.get("time"))));
    var receipt = "_applied-" + id;
    // The receipt and counter share one optimistic write. Keep it until the Job acknowledges
    // both effects. A retry after any of the three writes can safely resume.
    return applyJobUsage(owner, id, day, receipt, intValue(audit.get("totalTokens")))
      .then(Mono.defer(() -> storage.fetch(owner, LOG, id)
        .switchIfEmpty(Mono.defer(() -> storage.create(owner, LOG, id, Map.of("log", pending))))
        .flatMap(saved -> pending.equals(saved.getData().get("log")) ? Mono.<Void>empty()
          : Mono.error(new IllegalStateException("任务审计记录不一致。")))))
      .then(Mono.defer(() -> storage.fetch(owner, JOB, id)
        .filter(saved -> pending.equals(saved.getData().get("_pendingAudit")))
        .flatMap(saved -> {
          var data = new LinkedHashMap<>(saved.getData());
          var job = readMapValue(data.get("job"));
          job.put("logged", true);
          data.put("job", writeMapValue(job));
          data.remove("_pendingAudit");
          data.put("_settlement", "done");
          if ("true".equals(data.get("_auxiliary"))) return client.delete(saved);
          saved.setData(data);
          return client.update(saved);
        })))
      .then(Mono.defer(() -> storage.fetch(owner, USAGE, day)
        .filter(usage -> usage.getData().containsKey(receipt))
        .flatMap(usage -> {
          var data = new LinkedHashMap<>(usage.getData());
          data.remove(receipt);
          usage.setData(data);
          return client.update(usage);
        }))).then()
      .retryWhen(Retry.backoff(4, Duration.ofMillis(60)).filter(this::isOptimisticLockConflict));
  }

  private Mono<Void> applyJobUsage(Account owner, String id, String day, String receipt, int tokens) {
    return storage.fetch(owner, USAGE, day)
      .switchIfEmpty(Mono.defer(() -> storage.create(owner, USAGE, day,
        Map.of("owner", owner.name(), "day", day, "tokens", "0"))))
      .flatMap(usage -> {
        var data = new LinkedHashMap<>(usage.getData());
        if (data.containsKey(receipt)) return Mono.empty();
        // Read the pending flag AFTER the usage version, so a competing acknowledgement
        // cannot race removal of its receipt and cause a second charge.
        return storage.fetch(owner, JOB, id)
          .filter(job -> job.getData().containsKey("_pendingAudit"))
          .flatMap(job -> {
            data.put(receipt, "1");
            this.usage.release(data, id, 0);
            data.put("tokens", String.valueOf(saturatedTokenSum(this.usage.tokens(data), tokens)));
            data.put("updatedAt", String.valueOf(System.currentTimeMillis()));
            usage.setData(data);
            return client.update(usage);
          });
      }).then();
  }

  private Mono<Map<String, Object>> fetchJob(Account owner, String jobId) {
    return storage.fetch(owner, JOB, jobId)
      .map(configMap -> readMapValue(configMap.getData() == null ? null : configMap.getData().get("job")))
      .filter(job -> jobId.equals(job.get("id"))
        && OwnerAccessPolicy.owns(owner.name(), job.get("owner")))
      .switchIfEmpty(fetchStore(owner)
        .map(store -> readMapValue(store.getData().get(jobKey(jobId))))
        .filter(job -> jobId.equals(job.get("id"))
          && OwnerAccessPolicy.owns(owner.name(), job.get("owner"))));
  }

  Mono<Void> saveAuthoritativeLog(UsageReservation reservation, String operation, String model,
    String status, String error, long startedAt, Integer actualInputTokens, Integer actualOutputTokens,
    Integer actualTotalTokens, Map<String, Object> metadata) {
    var owner = reservation.owner;
    var finishedAt = System.currentTimeMillis();
    var promptTokens = tokenValue(actualInputTokens, reservation.promptTokens);
    var completionTokens = tokenValue(actualOutputTokens, 0);
    var totalTokens = tokenValue(actualTotalTokens, promptTokens + completionTokens);
    var audit = AuditRecordFactory.create(owner.name(), "", "", "text", operation, model,
      status, error, startedAt, finishedAt, promptTokens, completionTokens, totalTokens, metadata);
    // A short-lived receipt, not a recoverable chat reply. Never persist the generated text.
    var job = Map.<String, Object>of("owner", owner.name(), "id", reservation.jobId,
      "type", "text", "status", status, "createdAt", startedAt, "updatedAt", finishedAt);
    return storage.create(owner, JOB, reservation.jobId, Map.of(
        "job", writeMapValue(job), "_pendingAudit", writeMapValue(audit), "_auxiliary", "true",
        "_usageDay", reservation.day))
      .flatMap(item -> settleJob(owner, reservation.jobId, item)
        .onErrorResume(failure -> {
          log.warn("Text operation {} pending audit settlement ({})", reservation.jobId,
            failure.getClass().getSimpleName());
          return Mono.empty();
        }));
  }

  private Mono<Void> cleanupExpiredRecords() {
    return globalSettings().flatMap(settings -> {
      var now = System.currentTimeMillis();
      var jobRetentionDays = clampInt(settings.get("jobRetentionDays"), 1, 365, 7);
      var logRetentionDays = clampInt(settings.get("logRetentionDays"), 7, 3650, 90);
      var imageCacheRetentionDays = clampInt(settings.get("imageCacheRetentionDays"), 1, 3650, 30);
      var maxJobsPerUser = clampInt(settings.get("maxJobsPerUser"), 50, 10000, 500);
      var jobCutoff = now - Duration.ofDays(jobRetentionDays).toMillis();
      var logCutoff = now - Duration.ofDays(logRetentionDays).toMillis();
      var imageCacheCutoff = now - Duration.ofDays(imageCacheRetentionDays).toMillis();
      return deleteExpiredJobs(jobCutoff)
        .then(deleteExcessJobs(maxJobsPerUser))
        .then(deleteExpiredLogs(logCutoff))
        .then(deleteExpiredImageCaches(imageCacheCutoff))
        .then(deleteExpiredSessionTombstones(now - SESSION_TOMBSTONE_RETENTION_MS))
        .then(deleteExpiredUsage(logCutoff));
    });
  }

  private Mono<Void> deleteExpiredJobs(long cutoff) {
    return jobRecords()
      .filter(record -> isTerminalJobStatus(record.job.get("status"))
        && !record.configMap.getData().containsKey("_pendingAudit"))
      .filter(record -> jobUpdatedAt(record.job) < cutoff)
      .flatMap(record -> client.delete(record.configMap).then())
      .then();
  }

  Mono<Void> deleteExcessJobs(int maxJobsPerUser) {
    return jobRecords()
      .filter(record -> isTerminalJobStatus(record.job.get("status"))
        && !record.configMap.getData().containsKey("_pendingAudit"))
      .collectMultimap(record -> stringValue(record.job.get("owner")))
      .flatMapMany(groups -> Flux.fromIterable(groups.entrySet()))
      .filter(group -> !group.getKey().isBlank() && group.getValue().size() > maxJobsPerUser)
      .flatMap(group -> storage.account(group.getKey())
        .onErrorResume(ResponseStatusException.class, failure -> {
          // Do not trim a removed user's records against a namesake's count budget.
          if (failure.getStatusCode() == HttpStatus.UNAUTHORIZED) return Mono.empty();
          return Mono.error(failure);
        })
        .flatMapMany(account -> Flux.fromIterable(group.getValue())
          .filter(record -> storage.owns(account, JOB, record.configMap))
          .sort((left, right) -> Long.compare(jobUpdatedAt(right.job), jobUpdatedAt(left.job)))
          .skip(maxJobsPerUser)), 4)
      .flatMap(record -> client.delete(record.configMap).then())
      .then();
  }

  private Mono<Void> deleteExpiredLogs(long cutoff) {
    return client.list(
        ConfigMap.class,
        item -> isKind(item, LOG),
        Comparator.comparing(this::idOf)
      )
      .filter(configMap -> {
        var log = readMapValue(configMap.getData() == null ? null : configMap.getData().get("log"));
        return nullToZero(longValue(log.get("time"))) < cutoff;
      })
      .flatMap(configMap -> client.delete(configMap).then())
      .then();
  }

  private Mono<Void> deleteExpiredUsage(long cutoff) {
    return client.list(
        ConfigMap.class,
        item -> isKind(item, USAGE),
        Comparator.comparing(this::idOf)
      )
      .filter(configMap -> {
        var data = configMap.getData();
        if (data == null || data.keySet().stream().anyMatch(key -> key.startsWith("_applied-"))
          || !"{}".equals(data.getOrDefault("reservations", "{}"))) return false;
        var updatedAt = nullToZero(longValue(data.get("updatedAt")));
        return updatedAt > 0 && updatedAt < cutoff;
      })
      .flatMap(configMap -> client.delete(configMap).then())
      .then();
  }

  private Mono<Void> deleteExpiredImageCaches(long cutoff) {
    return client.list(
        ConfigMap.class,
        item -> isKind(item, STORE),
        Comparator.comparing(this::idOf)
      )
      .flatMap(configMap -> {
        var data = configMap.getData() == null
          ? new LinkedHashMap<String, String>()
          : new LinkedHashMap<>(configMap.getData());
        var changed = data.entrySet().removeIf(entry -> {
          if (!entry.getKey().startsWith(IMAGE_KEY_PREFIX)) {
            return false;
          }
          var image = readMapValue(entry.getValue());
          var createdAt = longValue(image.get("createdAt"));
          return createdAt != null && createdAt < cutoff;
        });
        if (!changed) {
          return Mono.<Void>empty();
        }
        configMap.setData(data);
        return client.update(configMap)
          .retryWhen(Retry.backoff(4, Duration.ofMillis(60)).filter(this::isOptimisticLockConflict))
          .then();
      })
      .then();
  }

  Mono<Void> deleteExpiredSessionTombstones(long cutoff) {
    var accounts = Mono.defer(storage::accountsByNamespace).cache();
    return client.list(
        ConfigMap.class,
        item -> isKind(item, SESSION),
        Comparator.comparing(this::idOf)
      )
      .filter(configMap -> {
        var data = configMap.getData();
        if (!isSessionTombstoned(data)) return false;
        var deletedAt = longValue(data.get("deletedAt"));
        return deletedAt != null && deletedAt > 0 && deletedAt < cutoff;
      })
      // A legacy store may become readable after the snapshot was deleted. Keep
      // the marker until every matching store is verified and its copy is gone.
      .concatMap(marker -> {
        var annotations = marker.getMetadata().getAnnotations();
        var namespace = marker.getData().getOrDefault("_account",
          annotations == null ? null : annotations.get(VERIFIED));
        if (namespace == null) return Mono.empty();
        return accounts.flatMap(index -> Mono.justOrEmpty(index.get(namespace)))
          .filter(account -> storage.owns(account, SESSION, marker))
          .flatMap(account -> storage.clearVerifiedSessionCopies(account, storage.tombstoneId(account, marker)))
          .filter(Boolean::booleanValue)
          .flatMap(removed -> client.delete(marker))
          .onErrorResume(error -> {
            log.warn("Session marker cleanup deferred for {} ({})", idOf(marker), error.getClass().getSimpleName());
            return Mono.empty();
          });
      })
      .then();
  }

  private Flux<JobRecord> jobRecords() {
    return jobRecords(false);
  }

  private Flux<JobRecord> jobRecords(boolean recoveryOnly) {
    return client.list(
        ConfigMap.class,
        item -> isKind(item, JOB) && (!recoveryOnly || (item.getData() != null
          && (!"done".equals(item.getData().get("_settlement")) || item.getData().containsKey("_pendingAudit")))),
        Comparator.comparing(this::idOf)
      )
      .map(configMap -> new JobRecord(configMap,
        readMapValue(configMap.getData() == null ? null : configMap.getData().get("job"))))
      .filter(record -> !stringValue(record.job.get("id")).isBlank());
  }

  private boolean isTerminalJobStatus(Object status) {
    return JobLifecyclePolicy.isTerminal(status);
  }

  private long jobUpdatedAt(Map<String, Object> job) {
    var updatedAt = nullToZero(longValue(job.get("updatedAt")));
    if (updatedAt > 0) {
      return updatedAt;
    }
    return nullToZero(longValue(job.get("createdAt")));
  }

  private boolean isOptimisticLockConflict(Throwable error) {
    var message = error == null ? "" : String.valueOf(error.getMessage());
    return message.contains("versioned entity")
      || message.contains("updated or deleted concurrently")
      || message.contains("OptimisticLock")
      || message.contains("AlreadyExists")
      || message.contains("already exists")
      || message.contains("version");
  }

  private Mono<Void> deleteSessionStore(Account owner, String sessionId) {
    return updateSessionStore(owner, sessionId, data -> markSessionDeleted(data, sessionId)).then();
  }

  private void markSessionDeleted(Map<String, String> data, String sessionId) {
    var nextVersion = Math.max(sessionVersion(readMapValue(data.get("session"))),
      nullToZero(longValue(data.get("tombstoneVersion")))) + 1;
    data.remove("session");
    data.put("_recordId", sessionId);
    data.put("tombstoneVersion", String.valueOf(nextVersion));
    data.put("deletedAt", String.valueOf(System.currentTimeMillis()));
  }

  private long sessionVersion(Map<String, Object> session) {
    return Math.max(0L, nullToZero(longValue(session.get("_version"))));
  }

  Mono<List<Map<String, Object>>> sessionsForExport(Account owner) {
    return Mono.zip(
        fetchStore(owner).map(store -> store.getData().entrySet().stream()
          .filter(entry -> entry.getKey().startsWith(SESSION_KEY_PREFIX))
          .map(entry -> readMapValue(entry.getValue()))
          .collect(Collectors.toList())),
        storage.list(owner, SESSION).collectList()
      )
      .map(tuple -> {
        var sessions = new LinkedHashMap<String, Map<String, Object>>();
        tuple.getT1().forEach(session -> sessions.put(stringValue(session.get("id")), session));
        var deleted = new java.util.HashSet<String>();
        for (var record : tuple.getT2()) {
          if (isSessionTombstoned(record.getData())) {
            deleted.add(storage.tombstoneId(owner, record));
          } else {
            var session = readMapValue(record.getData().get("session"));
            var id = stringValue(session.get("id"));
            if (!id.isBlank()) sessions.put(id, session);
          }
        }
        deleted.forEach(sessions::remove);
        return sessions.values().stream()
          .sorted((left, right) -> Long.compare(
            nullToZero(longValue(right.get("updatedAt"))),
            nullToZero(longValue(left.get("updatedAt")))))
          .collect(Collectors.toList());
      });
  }

  private Flux<JobRecord> jobRecordsForOwner(Account owner) {
    return storage.list(owner, JOB)
      .filter(item -> !"true".equals(item.getData().get("_auxiliary")))
      .map(item -> new JobRecord(item, readMapValue(item.getData().get("job"))));
  }

  private List<Map<String, Object>> attachmentReferences(List<Map<String, Object>> sessions) {
    var references = new ArrayList<Map<String, Object>>();
    for (var session : sessions) {
      var sessionId = stringValue(session.get("id"));
      for (var message : listOfMaps(session.get("messages"))) {
        for (var file : listOfMaps(message.get("files"))) {
          var reference = new LinkedHashMap<String, Object>();
          reference.put("sessionId", sessionId);
          reference.put("messageId", stringValue(message.get("id")));
          file.forEach((key, value) -> {
            if ("data".equals(key) || "dataUrl".equals(key)) {
              reference.put(key + "Length", stringValue(value).length());
            } else {
              reference.put(key, value);
            }
          });
          references.add(reference);
        }
        for (var image : listOfStrings(message.get("images"))) {
          var reference = new LinkedHashMap<String, Object>();
          reference.put("sessionId", sessionId);
          reference.put("messageId", stringValue(message.get("id")));
          if (image.startsWith("data:")) {
            reference.put("dataUrlLength", image.length());
          } else {
            reference.put("url", image);
          }
          references.add(reference);
        }
      }
    }
    return references;
  }

  private Mono<Void> cancelOwnerJobs(Account owner) {
    return Flux.fromIterable(List.copyOf(runningJobs.entrySet()))
      .filter(entry -> owner.equals(entry.getValue().reservation().owner))
      .concatMap(entry -> {
        var execution = entry.getValue();
        if (!runningJobs.remove(entry.getKey(), execution)) return Mono.empty();
        execution.handle().dispose();
        var reservation = execution.reservation();
        return Flux.concatDelayError(
          updateJobAndSession(owner, reservation.jobId, execution.state(), "cancelled", "已停止生成。"),
          Mono.defer(() -> releaseUsageReservation(reservation))).then();
      })
      .thenMany(Flux.defer(() -> storage.list(owner, JOB)))
      .concatMap(item -> {
        var job = readMapValue(item.getData().get("job"));
        if (JobLifecyclePolicy.isActive(job.get("status"))) {
          return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "仍有任务运行，请停止生成后重试。"));
        }
        return settleJob(owner, stringValue(job.get("id")), item);
      })
      .then(Mono.fromRunnable(() -> {
        jobEvents.completeMatching(key -> key.startsWith(owner.namespace() + "/"));
      }));
  }

  Flux<ConfigMap> deleteOwnedConfigMaps(Account owner, String kind) {
    var guard = SESSION.equals(kind) ? storage.mayHaveSessionCopies(owner) : Mono.just(false);
    return guard.flatMapMany(keepMarkers -> storage.list(owner, kind).concatMap(item -> {
      if (!keepMarkers) return client.delete(item).thenReturn(item);
      // The store step failed or was skipped. Do not expose a stale copy when an
      // administrator later verifies the store or before the next deletion retry.
      if (isSessionTombstoned(item.getData())) return Mono.empty();
      var data = new LinkedHashMap<>(item.getData());
      markSessionDeleted(data, stringValue(readMapValue(data.get("session")).get("id")));
      var marker = new ConfigMap();
      marker.setMetadata(item.getMetadata());
      marker.setData(data);
      return client.update(marker).thenReturn(item);
    }));
  }

  private Mono<Map<String, Object>> deletionStep(String resource, Map<String, Integer> totals,
    Flux<Map<String, Integer>> deletions) {
    return Mono.defer(() -> {
      var counts = new LinkedHashMap<String, Integer>();
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("resource", resource);
      result.put("success", true);
      // Only count acknowledged writes, including those before a later failure.
      return deletions.doOnNext(removed -> removed.forEach((key, n) -> counts.merge(key, n, Integer::sum)))
        .onErrorResume(error -> {
          result.put("success", false);
          result.put("errorType", error.getClass().getSimpleName());
          result.put("error", error instanceof ResponseStatusException status
            ? limitString(status.getReason(), 500) : "暂时无法完成该步骤，请稍后重试。");
          return Flux.empty();
        })
        .then(Mono.fromSupplier(() -> {
          counts.forEach((key, n) -> totals.merge(key, n, Integer::sum));
          result.put("deleted", counts.values().stream().mapToInt(Integer::intValue).sum());
          result.put("deletedByResource", counts);
          return result;
        }));
    });
  }

  private Flux<Map<String, Integer>> clearOwnStore(Account owner, boolean deleteAuditLogs) {
    return storage.list(owner, STORE)
      .concatMap(configMap -> {
        var data = new LinkedHashMap<>(configMap.getData());
        Map<String, Integer> counts = new LinkedHashMap<>();
        data.keySet().removeIf(key -> {
          if (key.startsWith("_") || (!deleteAuditLogs && key.startsWith(LOG_KEY_PREFIX))) return false;
          String resource;
          if (key.startsWith(SESSION_KEY_PREFIX)) resource = "sessions";
          else if (key.startsWith(LOG_KEY_PREFIX)) resource = "auditLogs";
          else if (key.startsWith(IMAGE_KEY_PREFIX)) resource = "imageCaches";
          else if (key.startsWith(JOB_KEY_PREFIX)) resource = "jobs";
          else if (key.equals(SETTINGS_KEY)) resource = "settings";
          else resource = "other";
          counts.merge(resource, 1, Integer::sum);
          return true;
        });
        if (deleteAuditLogs) return client.delete(configMap).thenReturn(counts);
        if (counts.isEmpty()) return Mono.empty();
        configMap.setData(data);
        return client.update(configMap).thenReturn(counts);
      });
  }

  private String instanceStoreName(String checkedInstanceId) {
    return INSTANCE_CONFIG_MAP_PREFIX + safeName("instance", checkedInstanceId);
  }

  private String sessionKey(String sessionId) {
    return SESSION_KEY_PREFIX + safeName("chat", sessionId);
  }

  private String jobKey(String jobId) {
    return JOB_KEY_PREFIX + safeName("job", jobId);
  }

  private String runningJobKey(Account owner, String jobId) {
    return owner.namespace() + "/" + safeName("job", jobId);
  }

  private String dayKey(long time) {
    return Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toString();
  }

  private Mono<List<Map<String, Object>>> logsFor(Account owner) {
    return newest(logFluxFor(owner), 300, item -> nullToZero(longValue(item.get("time"))));
  }

  private <T> Mono<List<T>> newest(Flux<T> source, int limit, java.util.function.ToLongFunction<T> time) {
    var order = Comparator.comparingLong(time);
    return source.collect(() -> new java.util.PriorityQueue<T>(limit, order), (queue, item) -> {
      queue.add(item);
      if (queue.size() > limit) queue.remove();
    }).map(queue -> queue.stream().sorted(order.reversed()).toList());
  }

  private Flux<Map<String, Object>> logFluxFor(Account owner) {
    var currentLogs = storage.list(owner, LOG)
      .map(configMap -> readMapValue(configMap.getData() == null ? null : configMap.getData().get("log")));
    var legacyLogs = fetchStore(owner)
      .flatMapMany(store -> Flux.fromIterable(store.getData().entrySet()))
      .filter(entry -> entry.getKey().startsWith(LOG_KEY_PREFIX))
      .map(entry -> readMapValue(entry.getValue()))
      .filter(record -> OwnerAccessPolicy.owns(owner.name(), record.get("owner")));
    return currentLogs.concatWith(legacyLogs);
  }

  private Mono<Integer> currentDailyUsage(Account owner, String day) {
    return storage.fetch(owner, USAGE, day)
      .map(configMap -> usage.tokens(configMap.getData()))
      .switchIfEmpty(sumDailyTokensFromLogs(owner, day));
  }

  private Mono<Integer> sumDailyTokensFromLogs(Account owner, String day) {
    var start = LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    var end = LocalDate.parse(day).plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    return logFluxFor(owner)
      .filter(log -> {
        var time = nullToZero(longValue(log.get("time")));
        return time >= start && time < end;
      })
      .map(log -> tokenValue(log.get("totalTokens"), 0))
      .reduce(0, this::saturatedTokenSum);
  }

  private Mono<ConfigMap> updateUsageRecord(Account owner, String day, Consumer<Map<String, String>> mutator) {
    return mutateOwned(owner, USAGE, day, data -> {
      data.put("owner", owner.name());
      data.put("day", day);
      data.putIfAbsent("tokens", "0");
      data.putIfAbsent("requestTimes", "[]");
      data.putIfAbsent("reservations", "{}");
      mutator.accept(data);
    });
  }


  private Mono<Map<String, Object>> settingsFor(Account owner) {
    return Mono.zip(fetchStore(owner), globalSettings())
      .map(tuple -> {
        var settings = validateSettings(readMapValue(tuple.getT1().getData().get(SETTINGS_KEY)));
        var policy = userModelPolicy(tuple.getT2());
        settings.put("modelPolicy", policy);
        settings.put("imageMaxSizeMb", policy.get("imageMaxSizeMb"));
        return settings;
      });
  }

  private Map<String, Object> userModelPolicy(Map<String, Object> globalSettings) {
    var policy = new LinkedHashMap<String, Object>();
    for (var key : List.of("defaultLanguageModelMode", "defaultLanguageModel",
      "defaultMultimodalModelMode", "defaultMultimodalModel", "defaultImageModelMode",
      "defaultImageModel", "allowedModels")) {
      policy.put(key, globalSettings.get(key));
    }
    policy.put("imageMaxSizeMb", clampInt(globalSettings.get("imageMaxSizeMb"), 1, 10, 8));
    return policy;
  }

  private Mono<Map<String, Object>> globalSettings() {
    return client.fetch(ConfigMap.class, GLOBAL_CONFIG_MAP)
      .map(configMap -> {
        var data = configMap.getData();
        if (data == null) {
          return validateGlobalSettings(new LinkedHashMap<>());
        }
        if (data.containsKey(GLOBAL_CONFIG_GROUP)) {
          var grouped = readRequiredGlobalSettings(data.get(GLOBAL_CONFIG_GROUP));
          return validateGlobalSettings(grouped);
        }
        var flat = new LinkedHashMap<String, Object>();
        data.forEach(flat::put);
        return validateGlobalSettings(flat);
      })
      .switchIfEmpty(Mono.fromSupplier(() -> validateGlobalSettings(new LinkedHashMap<>())));
  }

  private Map<String, Object> readRequiredGlobalSettings(String value) {
    if (value == null || value.isBlank()) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
        "全局插件设置为空或损坏，请由管理员检查并重新保存设置。" );
    }
    try {
      var parsed = objectMapper.readValue(value, new TypeReference<Map<String, Object>>() {});
      if (parsed == null) {
        throw new IOException("empty settings map");
      }
      return parsed;
    } catch (IOException | IllegalArgumentException error) {
      log.error("Global Halo AI Console settings are invalid", error);
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
        "全局插件设置损坏，请由管理员检查并重新保存设置。", error);
    }
  }

  private Map<String, Object> validateGlobalSettings(Map<String, Object> source) {
    var settings = new LinkedHashMap<String, Object>();
    settings.put("defaultLanguageModelMode", normalizeModelMode(source.get("defaultLanguageModelMode")));
    settings.put("defaultLanguageModel", limitString(stringValue(source.get("defaultLanguageModel")), 160));
    settings.put("defaultMultimodalModelMode", normalizeModelMode(source.get("defaultMultimodalModelMode")));
    settings.put("defaultMultimodalModel", limitString(stringValue(source.get("defaultMultimodalModel")), 160));
    settings.put("defaultImageModelMode", normalizeModelMode(source.get("defaultImageModelMode")));
    settings.put("defaultImageModel", limitString(stringValue(source.get("defaultImageModel")), 160));
    settings.put("allowedModels", cleanModelNames(source.get("allowedModels")));
    settings.put("imageMaxSizeMb", clampInt(source.get("imageMaxSizeMb"), 1, 10, 8));
    settings.put("maxConcurrentJobs", clampInt(source.get("maxConcurrentJobs"), 1, 20, 2));
    settings.put("requestsPerMinute", clampInt(source.get("requestsPerMinute"), 1, 300, 12));
    settings.put("dailyTokenLimit", clampInt(source.get("dailyTokenLimit"), 1000, 10_000_000, 200_000));
    settings.put("maxContextMessages", clampInt(source.get("maxContextMessages"), 4, 100, MAX_REQUEST_MESSAGES));
    settings.put("maxContextCharacters", clampInt(source.get("maxContextCharacters"), 4000, 200_000, MAX_REQUEST_CHARS));
    settings.put("maxOutputCharacters", clampInt(source.get("maxOutputCharacters"), 4000, MAX_STREAM_TEXT_LENGTH, MAX_STREAM_TEXT_LENGTH));
    settings.put("maxImagesPerRequest", clampInt(source.get("maxImagesPerRequest"), 0, 50, MAX_REQUEST_IMAGES));
    settings.put("jobRetentionDays", clampInt(source.get("jobRetentionDays"), 1, 365, 7));
    settings.put("logRetentionDays", clampInt(source.get("logRetentionDays"), 7, 3650, 90));
    settings.put("imageCacheRetentionDays", clampInt(source.get("imageCacheRetentionDays"), 1, 3650, 30));
    settings.put("maxJobsPerUser", clampInt(source.get("maxJobsPerUser"), 50, 10000, 500));
    settings.put("allowUserAuditLogDeletion", Boolean.TRUE.equals(booleanValue(source.get("allowUserAuditLogDeletion"))));
    return settings;
  }

  private String normalizeModelMode(Object value) {
    return "custom".equals(stringValue(value)) ? "custom" : "default";
  }

  private List<String> cleanModelNames(Object value) {
    var names = new ArrayList<String>();
    if (value instanceof List<?> list) {
      list.forEach(item -> names.add(stringValue(item)));
    } else {
      for (var item : stringValue(value).split("[,\\r\\n]+")) {
        names.add(item);
      }
    }
    return names.stream()
      .map(name -> limitString(name.trim(), 160))
      .filter(name -> !name.isBlank())
      .distinct()
      .limit(200)
      .collect(Collectors.toList());
  }

  private void enforceAllowedModel(String model, Map<String, Object> globalSettings) {
    var allowedModels = listOfStrings(globalSettings.get("allowedModels"));
    if (!allowedModels.isEmpty() && !allowedModels.contains(model)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "插件设置不允许使用该模型，请联系管理员。");
    }
  }

  Mono<UsageReservation> reserveUsage(Account owner, Map<String, Object> globalSettings, Integer promptTokens,
    int maxOutputTokens, String jobId) {
    var maxConcurrent = clampInt(globalSettings.get("maxConcurrentJobs"), 1, 20, 2);
    var perMinute = clampInt(globalSettings.get("requestsPerMinute"), 1, 300, 12);
    var dailyLimit = clampInt(globalSettings.get("dailyTokenLimit"), 1000, 10_000_000, 200_000);
    var prompt = Math.max(0, promptTokens == null ? 0 : promptTokens);
    var reserved = saturatedTokenSum(prompt, maxOutputTokens);
    var now = System.currentTimeMillis();
    var day = dayKey(now);
    var reservation = new UsageReservation(owner, day, prompt, reserved, jobId);
    var limits = new QuotaPolicy.Limits(maxConcurrent, perMinute, dailyLimit);
    return currentDailyUsage(owner, day).flatMap(consumed -> updateUsageRecord(owner, day,
      data -> usage.reserve(data, limits, consumed, reserved, now, jobId, instanceId))
      .thenReturn(reservation));
  }

  Mono<Void> releaseUsageReservation(UsageReservation reservation) {
    return storage.fetch(reservation.owner, USAGE, reservation.day)
      .flatMap(configMap -> {
        var data = configMap.getData() == null
          ? new LinkedHashMap<String, String>()
          : new LinkedHashMap<>(configMap.getData());
        var id = reservation.jobId;
        if ("{}".equals(data.getOrDefault("reservations", "{}"))) return Mono.empty();
        // A failed usage write must free concurrency, but keep the actual token cost
        // reserved. The versioned usage write races safely with applyJobUsage.
        return storage.fetch(reservation.owner, JOB, id)
          .filter(job -> job.getData().containsKey("_pendingAudit") && !data.containsKey("_applied-" + id))
          .map(job -> tokenValue(readMapValue(job.getData().get("_pendingAudit")).get("totalTokens"),
            reservation.reservedTokens))
          .defaultIfEmpty(0)
          .flatMap(cost -> {
            if (!usage.release(data, id, cost)) return Mono.empty();
            configMap.setData(data);
            return client.update(configMap);
          });
      })
      .retryWhen(Retry.backoff(6, Duration.ofMillis(50)).filter(this::isOptimisticLockConflict))
      .then()
      .onErrorResume(error -> {
        log.warn("Reservation release pending for Job {} ({})", reservation.jobId, error.getClass().getSimpleName());
        return Mono.empty();
      });
  }

  record Permissions(boolean admin, boolean audit) {
    static Permissions from(Set<String> names) {
      var admin = names.stream().anyMatch(ADMIN_AUTHORITIES::contains);
      return new Permissions(admin, admin || names.contains("plugin:halo-ai-console:audit")
        || names.contains("role-template-halo-ai-console-audit")
        || names.contains("ROLE_role-template-halo-ai-console-audit"));
    }
  }

  private Mono<Permissions> permissions(ServerRequest request) {
    return request.principal().ofType(Authentication.class)
      .filter(Authentication::isAuthenticated)
      .flatMap(auth -> {
        var names = auth.getAuthorities().stream().map(a -> a.getAuthority())
          .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        var direct = Permissions.from(names);
        if (direct.admin()) return Mono.just(direct);
        var assigned = names.stream().filter(name -> name.startsWith("ROLE_"))
          .map(name -> name.substring(5)).collect(Collectors.toSet());
        if (assigned.isEmpty()) return Mono.just(direct);
        return roles.listDependenciesFlux(assigned).map(this::idOf)
          .collect(Collectors.toSet()).map(dependencies -> {
            dependencies.addAll(names);
            return Permissions.from(dependencies);
          });
      }).defaultIfEmpty(new Permissions(false, false));
  }

  private Mono<Void> requireAdminPermission(ServerRequest request) {
    return permissions(request).filter(Permissions::admin)
      .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "该操作需要 AI 聊天管理权限。")))
      .then();
  }


  private String nextJobId() {
    return safeName("job", "job-" + UUID.randomUUID());
  }

  private String auxiliaryOperation(Object value) {
    var operation = stringValue(value);
    if (!AUXILIARY_OPERATIONS.contains(operation)) {
      throw badRequest("不支持的辅助调用类型。");
    }
    return operation;
  }

  Map<String, Object> normalizeSessionSnapshot(String sessionId, String owner, Map<String, Object> body,
    long maxImageBytes) {
    List<Map<String, Object>> messages;
    try {
      messages = listOfMaps(body.get("messages"));
    } catch (IllegalArgumentException malformed) {
      throw badRequest("会话格式无效，messages 必须是消息对象列表。");
    }
    if (messages.size() > MAX_MESSAGES_PER_SESSION) {
      throw badRequest("单个会话中的消息数量超过限制，请新建会话后重试。");
    }
    var session = sessionFromMap(sessionId, owner, body);
    var savedMessages = messages.stream()
      .map(message -> messageToMap(messageFromMap(sessionId, owner, message, maxImageBytes)))
      .collect(Collectors.toList());
    var snapshot = sessionToMap(session, savedMessages);
    enforceSessionSize(snapshot);
    return snapshot;
  }

  private Map<String, Object> requestAuditMeta(ServerRequest request) {
    var meta = new LinkedHashMap<String, Object>();
    var userAgent = limitString(stringValue(request.headers().firstHeader(HttpHeaders.USER_AGENT)), 500);
    meta.put("ipAddress", clientIp(request));
    meta.put("userAgent", userAgent);
    meta.put("browser", browserName(userAgent));
    meta.put("operatingSystem", operatingSystem(userAgent));
    return meta;
  }

  private String clientIp(ServerRequest request) {
    return request.remoteAddress().map(address -> address.getAddress().getHostAddress()).orElse("");
  }

  private String browserName(String userAgent) {
    var ua = stringValue(userAgent);
    if (ua.contains("Edg/")) return "Edge";
    if (ua.contains("Chrome/")) return "Chrome";
    if (ua.contains("Firefox/")) return "Firefox";
    if (ua.contains("Safari/") && !ua.contains("Chrome/")) return "Safari";
    return ua.isBlank() ? "" : "Other";
  }

  private String operatingSystem(String userAgent) {
    var ua = stringValue(userAgent);
    if (ua.contains("Windows")) return "Windows";
    if (ua.contains("Mac OS X") || ua.contains("Macintosh")) return "macOS";
    if (ua.contains("Android")) return "Android";
    if (ua.contains("iPhone") || ua.contains("iPad")) return "iOS";
    if (ua.contains("Linux")) return "Linux";
    return ua.isBlank() ? "" : "Other";
  }

  private String cleanAiFoundationError(Throwable error) {
    var message = error == null ? "" : stringValue(error.getMessage());
    var parsed = readMapValue(message);
    var detail = stringValue(firstNonBlank(parsed.get("detail"), parsed.get("title"), parsed.get("message")));
    var source = stringValue(firstNonBlank(detail, message)).toLowerCase();
    if (source.contains("no static resource") || source.contains("not found")) {
      return "当前 AI Foundation 版本没有提供该接口，或所选模型不支持此能力。";
    }
    if (source.contains("timeout") || source.contains("timed out")) {
      return "模型响应超时，请稍后重试或选择其他模型。";
    }
    if (source.contains("unauthorized") || source.contains("forbidden")
      || source.contains("authentication") || source.contains("api key")) {
      return "模型服务认证失败，请联系站点管理员检查 AI Foundation 配置。";
    }
    if (source.contains("rate limit") || source.contains("too many requests") || source.contains(" 429")) {
      return "模型服务当前限流，请稍后重试。";
    }
    if (source.contains("unavailable") || source.contains("bad gateway")
      || source.contains("service unavailable") || source.contains(" 502") || source.contains(" 503")) {
      return "模型服务暂时不可用，请稍后重试。";
    }
    return "AI Foundation 请求失败，请检查模型配置后重试。";
  }

  private void appendOutputLimited(Map<String, Object> state, String field, String delta, int maxLength, String error) {
    var reasoning = stringValue(state.get("reasoning"));
    var content = stringValue(state.get("content"));
    var text = stringValue(delta);
    if (reasoning.length() + content.length() + text.length() > maxLength) {
      throw new IllegalStateException(error);
    }
    if ("reasoning".equals(field)) {
      state.put("reasoning", reasoning + text);
    } else {
      state.put("content", content + text);
    }
  }

  private String normalizeGeneratedImageReference(String value, long maxImageBytes) {
    var text = value == null ? "" : value.trim();
    if (text.isBlank()) {
      return "";
    }
    if (text.startsWith("http://") || text.startsWith("https://") || text.startsWith("/")) {
      if (text.length() > 2048) {
        throw new IllegalStateException("生成图片的访问地址超过最大长度限制。");
      }
      return text;
    }
    if (text.startsWith("data:image/")) {
      if (text.length() > MAX_DATA_URL_LENGTH) {
        throw new IllegalStateException("生成图片的数据超过最大长度限制。");
      }
      validateDataUrlSize(text, maxImageBytes);
      return text;
    }
    if (text.length() <= 200) {
      return "";
    }
    if (text.length() > MAX_DATA_URL_LENGTH) {
      throw new IllegalStateException("生成图片的数据超过最大长度限制。");
    }
    if (!text.matches("^[A-Za-z0-9+/=\\r\\n]+$")) {
      return "";
    }
    var payloadLength = text.codePoints().filter(code -> !Character.isWhitespace(code)).count();
    if (payloadLength * 3L / 4L > maxImageBytes || payloadLength * 3L / 4L > HARD_MAX_IMAGE_BYTES) {
      throw new IllegalStateException("生成图片的数据超过管理员配置的大小上限。");
    }
    return text;
  }

  private Object firstNonBlank(Object... values) {
    for (var value : values) {
      if (value != null && !String.valueOf(value).isBlank()) {
        return value;
      }
    }
    return "";
  }

  private int estimateTokens(String value) {
    var text = stringValue(value);
    var cjk = text.codePoints().filter(code -> code >= 0x3400 && code <= 0x9fff).count();
    var asciiWords = java.util.regex.Pattern.compile("[A-Za-z0-9_]+").matcher(text.replaceAll("[\\u3400-\\u9fff]", " "));
    var words = 0;
    while (asciiWords.find()) {
      words++;
    }
    return Math.max(0, (int) Math.ceil(cjk * 0.75 + words * 1.25 + text.length() / 12.0));
  }

  private int tokenValue(Object actual, Integer fallback) {
    var value = intValue(actual);
    return value == null
      ? Math.max(0, fallback == null ? 0 : fallback)
      : Math.max(0, value);
  }

  private int estimateRequestTokens(List<Map<String, Object>> messages) {
    var total = 0;
    for (var message : messages) {
      total += 4;
      total += estimateTokens(stringValue(message.get("role")));
      for (var part : listOfMaps(message.get("parts"))) {
        var type = stringValue(part.get("type"));
        total += estimateTokens(stringValue(firstNonBlank(part.get("text"), part.get("title"), part.get("name"))));
        if (part.containsKey("data") || part.containsKey("url")) {
          total += stringValue(part.get("mediaType")).startsWith("image/") ? 1024 : 128;
        }
        if ("file".equals(type) || "image".equals(type)) {
          total += 128;
        }
      }
    }
    return Math.max(0, total);
  }

  private int estimateImagePromptTokens(String prompt, Map<String, Object> payload) {
    var total = estimateTokens(prompt) + 16;
    var imageSource = payload.containsKey("images") ? payload.get("images") : payload.get("inputImages");
    for (var image : listOfMaps(imageSource)) {
      total += stringValue(image.get("mediaType")).startsWith("image/") ? 1024 : 128;
      total += estimateTokens(stringValue(firstNonBlank(image.get("filename"), image.get("name"))));
    }
    return Math.max(0, total);
  }

  private FilePart firstFile(MultiValueMap<String, Part> parts) {
    var named = parts.getFirst("file");
    if (named instanceof FilePart filePart) {
      return filePart;
    }
    return parts.values().stream()
      .flatMap(List::stream)
      .filter(FilePart.class::isInstance)
      .map(FilePart.class::cast)
      .findFirst()
      .orElse(null);
  }

  private Mono<Void> ensureActive() {
    if (shuttingDown.get()) {
      return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
        "插件正在停止，暂时不能创建新的 AI 任务。"));
    }
    return Mono.empty();
  }

  private Map<String, Object> validateSettings(Map<String, Object> source) {
    var settings = new LinkedHashMap<String, Object>();
    settings.put("lazyBatchSize", clampInt(source.get("lazyBatchSize"), 20, 200, 60));
    settings.put("olderBatchSize", clampInt(source.get("olderBatchSize"), 10, 100, 40));
    settings.put("autoCompressPercent", clampInt(source.get("autoCompressPercent"), 50, 98, 85));
    settings.put("memoryText", limitString(stringValue(source.get("memoryText")), 20000));
    return settings;
  }

  /**
   * Replaces a browser-provided media URL with a permalink resolved from an attachment owned by
   * the current user. The boolean marker is internal only and is required by the SDK adapter.
   */
  private Mono<List<Map<String, Object>>> canonicalizeMessageAttachmentUrls(String owner,
    List<Map<String, Object>> messages) {
    return Flux.fromIterable(messages)
      .concatMap(message -> {
        var canonicalMessage = new LinkedHashMap<String, Object>(message);
        return Flux.fromIterable(listOfMaps(message.get("parts")))
          .concatMap(part -> canonicalizeAttachmentReference(owner, part))
          .collectList()
          .map(parts -> {
            canonicalMessage.put("parts", parts);
            return (Map<String, Object>) canonicalMessage;
          });
      })
      .collectList();
  }

  private Mono<Map<String, Object>> canonicalizeImagePayload(String owner, Map<String, Object> payload) {
    var canonical = new LinkedHashMap<String, Object>(payload);
    var imagesKey = payload.containsKey("images") ? "images" : "inputImages";
    return Flux.fromIterable(listOfMaps(payload.get(imagesKey)))
      .concatMap(image -> canonicalizeAttachmentReference(owner, image))
      .collectList()
      .flatMap(images -> {
        canonical.put(imagesKey, images);
        var mask = castMapValue(payload.get("mask"));
        if (mask.isEmpty()) {
          return Mono.just(canonical);
        }
        return canonicalizeAttachmentReference(owner, mask)
          .map(canonicalMask -> {
            canonical.put("mask", canonicalMask);
            return canonical;
          });
      });
  }

  private Mono<Map<String, Object>> canonicalizeAttachmentReference(String owner,
    Map<String, Object> source) {
    var canonical = new LinkedHashMap<String, Object>(source);
    canonical.remove("_trustedAttachmentUrl");
    if (!stringValue(canonical.get("data")).isBlank()) {
      // Data is validated separately and takes precedence in the AI Foundation SDK.
      canonical.remove("url");
      return Mono.just(canonical);
    }
    if (stringValue(canonical.get("url")).isBlank()) {
      return Mono.just(canonical);
    }
    var attachmentName = limitString(stringValue(canonical.get("attachmentName")), 120);
    if (attachmentName.isBlank()) {
      return Mono.error(badRequest("媒体地址必须引用当前用户已上传的 Halo 附件。"));
    }
    return client.fetch(Attachment.class, attachmentName)
      .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
        "引用的 Halo 附件不存在或已被删除。")))
      .flatMap(attachment -> {
        var spec = attachment.getSpec();
        if (spec == null || !owner.equals(spec.getOwnerName())) {
          return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
            "不能使用其他用户的 Halo 附件。"));
        }
        var requestedMediaType = stringValue(canonical.get("mediaType"));
        var attachmentMediaType = spec.getMediaType();
        if (!requestedMediaType.isBlank() && attachmentMediaType != null
          && !attachmentMediaType.isBlank()
          && !requestedMediaType.equalsIgnoreCase(attachmentMediaType)) {
          return Mono.error(badRequest("附件媒体类型与上传记录不一致。"));
        }
        return attachmentService.getPermalink(attachment)
          .map(permalink -> {
            canonical.put("url", permalink.toString());
            canonical.put("_trustedAttachmentUrl", true);
            if (requestedMediaType.isBlank() && attachmentMediaType != null) {
              canonical.put("mediaType", attachmentMediaType);
            }
            return canonical;
          });
      });
  }

  private void validateAiRequestMessages(List<Map<String, Object>> messages, Map<String, Object> globalSettings) {
    var maxMessages = clampInt(globalSettings.get("maxContextMessages"), 4, 100, MAX_REQUEST_MESSAGES);
    var maxChars = clampInt(globalSettings.get("maxContextCharacters"), 4000, 200_000, MAX_REQUEST_CHARS);
    var maxImages = clampInt(globalSettings.get("maxImagesPerRequest"), 0, 50, MAX_REQUEST_IMAGES);
    var maxImageBytes = maxImageBytes(globalSettings);
    try {
      ConversationRequestPolicy.validate(messages, new ConversationRequestPolicy.Limits(
        maxMessages, maxChars, maxImages, MAX_REQUEST_ATTACHMENTS, MAX_CONTENT_LENGTH, 2048,
        MAX_DATA_URL_LENGTH));
    } catch (ConversationRequestPolicy.Violation violation) {
      throw badRequest(violation.getMessage());
    }
    for (var message : messages) {
      for (var part : listOfMaps(message.get("parts"))) {
        validateDataUrlSize(stringValue(part.get("data")), maxImageBytes);
      }
    }
  }

  private void validateImagePayload(Map<String, Object> payload, Map<String, Object> globalSettings) {
    var maxImages = clampInt(globalSettings.get("maxImagesPerRequest"), 0, 50, MAX_REQUEST_IMAGES);
    var maxImageBytes = maxImageBytes(globalSettings);
    var prompt = stringValue(payload.get("prompt"));
    if (prompt.length() > 12_000) {
      throw badRequest("图像生成提示词超过长度限制。");
    }
    var inputImages = listOfMaps(payload.containsKey("images") ? payload.get("images") : payload.get("inputImages"));
    if (inputImages.size() > maxImages) {
      throw badRequest("输入图片数量超过限制。");
    }
    for (var image : inputImages) {
      validateImageInput(image, maxImageBytes);
    }
    var mask = castMapValue(payload.get("mask"));
    if (!mask.isEmpty()) {
      validateImageInput(mask, maxImageBytes);
    }
    for (var forbidden : List.of("headers", "providerOptions", "maxRetries", "maxParallelCalls")) {
      if (payload.containsKey(forbidden)) {
        throw badRequest("图像生成不允许客户端设置 " + forbidden + "。");
      }
    }
    var n = intValue(payload.get("n"));
    if (n != null && (n < 1 || n > MAX_IMAGE_RESULTS_PER_REQUEST)) {
      throw badRequest("单次图像生成数量必须在 1 到 " + MAX_IMAGE_RESULTS_PER_REQUEST + " 之间。");
    }
    var size = stringValue(payload.get("size"));
    if (!size.isBlank()) {
      validateImageSize(size);
    }
    var width = intValue(payload.get("width"));
    var height = intValue(payload.get("height"));
    if ((width == null) != (height == null)) {
      throw badRequest("图像宽度和高度必须同时提供。");
    }
    if (width != null) {
      validateImageDimensions(width, height);
    }
    var responseFormat = stringValue(payload.get("responseFormat"));
    if (!responseFormat.isBlank() && !"URL".equalsIgnoreCase(responseFormat)
      && !"BASE64".equalsIgnoreCase(responseFormat)) {
      throw badRequest("图像响应格式只能是 URL 或 BASE64。");
    }
  }

  private void validateImageInput(Map<String, Object> image, long maxImageBytes) {
    if (stringValue(image.get("url")).length() > 2048) {
        throw badRequest("输入图片的访问地址超过最大长度限制。");
    }
    if (stringValue(image.get("data")).length() > MAX_DATA_URL_LENGTH) {
        throw badRequest("输入图片数据超过最大长度限制。");
    }
    validateDataUrlSize(stringValue(image.get("data")), maxImageBytes);
    if (!stringValue(image.get("url")).isBlank() && stringValue(image.get("attachmentName")).isBlank()) {
      throw badRequest("输入图片地址必须引用当前用户已上传的 Halo 附件。");
    }
  }

  private void validateImageSize(String size) {
    if (!size.matches("\\d{2,4}x\\d{2,4}")) {
      throw badRequest("图像尺寸必须采用 宽x高 格式。");
    }
    var parts = size.split("x", 2);
    validateImageDimensions(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
  }

  private void validateImageDimensions(int width, int height) {
    if (width < 64 || height < 64 || width > MAX_IMAGE_DIMENSION || height > MAX_IMAGE_DIMENSION
      || (long) width * height > MAX_IMAGE_PIXELS) {
      throw badRequest("图像尺寸超出允许范围。");
    }
  }

  private Map<String, Object> toAiFoundationImagePayload(Map<String, Object> payload) {
    var normalized = new LinkedHashMap<String, Object>();
    normalized.put("prompt", limitString(stringValue(payload.get("prompt")), 12_000));
    var imageSource = payload.containsKey("images") ? payload.get("images") : payload.get("inputImages");
    var images = listOfMaps(imageSource).stream()
      .map(image -> {
        var item = new LinkedHashMap<String, Object>();
        putIfNotBlank(item, "url", stringValue(image.get("url")));
        putIfNotBlank(item, "data", stringValue(image.get("data")));
        putIfNotBlank(item, "mediaType", stringValue(image.get("mediaType")));
        putIfNotBlank(item, "filename", stringValue(firstNonBlank(image.get("filename"), image.get("name"))));
        if (Boolean.TRUE.equals(image.get("_trustedAttachmentUrl"))) {
          item.put("_trustedAttachmentUrl", true);
        }
        return item;
      })
      .filter(image -> !stringValue(image.get("url")).isBlank() || !stringValue(image.get("data")).isBlank())
      .limit(MAX_IMAGES_PER_MESSAGE)
      .collect(Collectors.toList());
    normalized.put("images", images);
    var mask = castMapValue(payload.get("mask"));
    if (!mask.isEmpty()) {
      var normalizedMask = new LinkedHashMap<String, Object>();
      putIfNotBlank(normalizedMask, "url", stringValue(mask.get("url")));
      putIfNotBlank(normalizedMask, "data", stringValue(mask.get("data")));
      putIfNotBlank(normalizedMask, "mediaType", stringValue(mask.get("mediaType")));
      putIfNotBlank(normalizedMask, "filename", stringValue(firstNonBlank(mask.get("filename"), mask.get("name"))));
      if (Boolean.TRUE.equals(mask.get("_trustedAttachmentUrl"))) {
        normalizedMask.put("_trustedAttachmentUrl", true);
      }
      normalized.put("mask", normalizedMask);
    }
    for (var key : List.of("n", "size", "width", "height", "aspectRatio", "seed", "responseFormat")) {
      if (payload.containsKey(key) && payload.get(key) != null) {
        normalized.put(key, payload.get(key));
      }
    }
    if (!normalized.containsKey("responseFormat")) {
      normalized.put("responseFormat", "URL");
    }
    return normalized;
  }

  private void putIfNotBlank(Map<String, Object> target, String key, String value) {
    if (value != null && !value.isBlank()) {
      target.put(key, value);
    }
  }

  private void enforceSessionSize(Map<String, Object> session) {
    var messages = listOfMaps(session.get("messages"));
    if (messages.size() > MAX_MESSAGES_PER_SESSION) {
      throw badRequest("单个会话中的消息数量超过限制。");
    }
    session.put("memory", limitString(stringValue(session.get("memory")), MAX_MEMORY_LENGTH));
    var serialized = writeMapValue(session);
    if (serialized.getBytes(StandardCharsets.UTF_8).length > MAX_SESSION_JSON_LENGTH) {
      throw badRequest("会话数据过大，无法安全保存。");
    }
  }

  private int clampInt(Object value, int min, int max, int fallback) {
    var parsed = intValue(value);
    var number = parsed == null ? fallback : parsed;
    return Math.max(min, Math.min(max, number));
  }

  private int saturatedTokenSum(int left, int right) {
    var total = (long) Math.max(0, left) + Math.max(0, right);
    return total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total;
  }

  private long maxImageBytes(Map<String, Object> settings) {
    var mb = clampInt(settings.get("imageMaxSizeMb"), 1, 10, 8);
    return Math.min(HARD_MAX_IMAGE_BYTES, mb * 1024L * 1024L);
  }

  private Map<String, Object> readMapValue(String value) {
    try {
      return objectMapper.readValue(value, new TypeReference<Map<String, Object>>() {});
    } catch (Exception e) {
      return new LinkedHashMap<>();
    }
  }


  private String writeMapValue(Map<String, Object> value) {
    try {
      return objectMapper.writeValueAsString(value);
    } catch (Exception e) {
      throw badRequest("会话快照序列化失败，无法保存。");
    }
  }

  private Metadata metadata(String name) {
    var metadata = new Metadata();
    metadata.setName(name);
    return metadata;
  }

  private String idOf(run.halo.app.extension.Extension extension) {
    return extension.getMetadata().getName();
  }

  private String messageName(String sessionId, String id) {
    return safeName("msg", sessionId + "-" + emptyToDefault(id, "message"));
  }

  private String safeName(String prefix, String raw) {
    return KubernetesNamePolicy.canonicalName(prefix, raw);
  }

  private List<Map<String, Object>> listOfMaps(Object value) {
    if (value == null) {
      return new ArrayList<>();
    }
    return objectMapper.convertValue(value, new TypeReference<List<Map<String, Object>>>() {});
  }

  private List<String> listOfStrings(Object value) {
    if (value == null) {
      return new ArrayList<>();
    }
    return objectMapper.convertValue(value, new TypeReference<List<String>>() {});
  }

  private List<String> cleanTags(List<String> tags) {
    return tags.stream()
      .map(tag -> limitString(tag, 40).trim())
      .filter(tag -> !tag.isBlank())
      .distinct()
      .limit(MAX_TAGS_PER_SESSION)
      .collect(Collectors.toList());
  }

  private Map<String, Object> castMap(Map<?, ?> value) {
    var result = new LinkedHashMap<String, Object>();
    if (value == null) {
      return result;
    }
    value.forEach((key, val) -> result.put(String.valueOf(key), val));
    return result;
  }

  private Map<String, Object> castMapValue(Object value) {
    if (value instanceof Map<?, ?> map) {
      return castMap(map);
    }
    if (value == null) {
      return new LinkedHashMap<>();
    }
    return objectMapper.convertValue(value, new TypeReference<Map<String, Object>>() {});
  }

  private List<AiChatMessage.Attachment> validateAttachments(List<AiChatMessage.Attachment> files, long maxImageBytes) {
    if (files == null) {
      return List.of();
    }
    if (files.size() > MAX_ATTACHMENTS_PER_MESSAGE) {
      throw badRequest("单条消息中的附件数量超过限制。");
    }
    files.forEach(file -> {
      if (file == null) throw badRequest("附件列表包含空项，请移除后重试。");
      if (file.getSize() != null && file.getSize() < 0) throw badRequest("附件大小不能为负数。");
      file.setName(limitString(file.getName(), 240));
      file.setMediaType(validateMediaType(file.getMediaType()));
      file.setUrl(limitString(file.getUrl(), 2048));
      file.setAttachmentName(limitString(file.getAttachmentName(), 120));
      if (file.getSize() != null && (file.getSize() > maxImageBytes || file.getSize() > HARD_MAX_IMAGE_BYTES)) {
        throw badRequest("图片大小超过管理员配置的上限。");
      }
      validateDataUrlSize(file.getData(), maxImageBytes);
      file.setData(limitString(file.getData(), MAX_DATA_URL_LENGTH));
    });
    return files;
  }

  private List<String> validateImages(List<String> images, long maxImageBytes) {
    if (images == null) {
      return List.of();
    }
    if (images.size() > MAX_IMAGES_PER_MESSAGE) {
      throw badRequest("单条消息中的图片数量超过限制。");
    }
    return images.stream()
      .map(image -> {
        if (image == null) throw badRequest("图片列表包含空项，请移除后重试。");
        validateDataUrlSize(image, maxImageBytes);
        return limitString(image, MAX_DATA_URL_LENGTH);
      })
      .collect(Collectors.toList());
  }

  private void validateDataUrlSize(String value, long maxImageBytes) {
    if (value == null || value.isBlank() || !value.startsWith("data:")) {
      return;
    }
    var comma = value.indexOf(',');
    var payloadLength = comma >= 0 ? value.length() - comma - 1 : value.length();
    var estimatedBytes = value.contains(";base64,") ? (payloadLength * 3L / 4L) : payloadLength;
    if (estimatedBytes > maxImageBytes || estimatedBytes > HARD_MAX_IMAGE_BYTES) {
      throw badRequest("图片数据超过管理员配置的大小上限。");
    }
  }

  private String validateMediaType(String mediaType) {
    var value = limitString(mediaType, 120);
    if (!value.isBlank() && !value.startsWith("image/") && !"application/octet-stream".equals(value)) {
      throw badRequest("不支持该媒体类型。");
    }
    return value;
  }

  private String stringValue(Object value) {
    return value == null ? "" : String.valueOf(value);
  }

  private String limitString(String value, int maxLength) {
    var text = value == null ? "" : value;
    if (text.length() > maxLength) {
      return text.substring(0, maxLength);
    }
    return text;
  }

  private ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private String emptyToDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  private Long longOrNow(Object value) {
    var parsed = longValue(value);
    return parsed == null ? System.currentTimeMillis() : parsed;
  }

  private Long longValue(Object value) {
    if (value instanceof Number number) {
      return number.longValue();
    }
    if (value == null || String.valueOf(value).isBlank()) {
      return null;
    }
    try {
      return Long.parseLong(String.valueOf(value));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private long nullToZero(Long value) {
    return value == null ? 0L : value;
  }

  private Integer intValue(Object value) {
    if (value instanceof Number number) {
      return number.intValue();
    }
    if (value == null || String.valueOf(value).isBlank()) {
      return null;
    }
    try {
      return Integer.parseInt(String.valueOf(value));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private Boolean booleanValue(Object value) {
    if (value instanceof Boolean bool) {
      return bool;
    }
    if (value == null) {
      return null;
    }
    return Boolean.parseBoolean(String.valueOf(value));
  }
}
