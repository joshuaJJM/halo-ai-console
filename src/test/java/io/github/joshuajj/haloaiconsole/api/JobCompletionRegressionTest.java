package io.github.joshuajj.haloaiconsole.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.joshuajj.haloaiconsole.service.AiFoundationModelInvoker;
import io.github.joshuajj.haloaiconsole.service.AiFoundationModelInvoker.GeneratedImage;
import io.github.joshuajj.haloaiconsole.service.AiFoundationModelInvoker.ImageResult;
import io.github.joshuajj.haloaiconsole.service.AiFoundationModelInvoker.StreamingText;
import io.github.joshuajj.haloaiconsole.service.AiFoundationModelInvoker.TextDelta;
import io.github.joshuajj.haloaiconsole.service.AiFoundationModelInvoker.TextResult;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class JobCompletionRegressionTest {
  private static final String LINK = "/upload/generated.png";
  private static final Duration WAIT = Duration.ofSeconds(5);
  private final Account owner = new Account("team", Instant.parse("2025-01-01T00:00:00Z"));
  private final String day = LocalDate.now().toString();
  private final ObjectMapper json = new ObjectMapper();
  private final Map<String, ConfigMap> db = new ConcurrentHashMap<>();
  private volatile boolean failCommit;
  private volatile boolean loseAcknowledgement;
  private final AtomicInteger deleted = new AtomicInteger();
  private final CountDownLatch waitingForLink = new CountDownLatch(1);
  private Mono<URI> link = Mono.just(URI.create(LINK));
  private Mono<ImageResult> result = Mono.empty();
  private Mono<StreamingText> stream = Mono.empty();
  private String policyName = "site-uploads";
  private Instant created = owner.created();

  private final ReactiveExtensionClient client = (ReactiveExtensionClient) Proxy.newProxyInstance(
    getClass().getClassLoader(), new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) ->
      Mono.defer(() -> {
        if (method.getName().equals("fetch")) {
          if (args[0] == run.halo.app.core.extension.User.class) {
            var user = new run.halo.app.core.extension.User();
            user.setMetadata(new Metadata());
            user.getMetadata().setName(owner.name());
            user.getMetadata().setCreationTimestamp(created);
            return Mono.just(user);
          }
          if ("system".equals(args[1]) && "default-policy".equals(policyName)) return Mono.empty();
          if ("system".equals(args[1]) || "system-default".equals(args[1])) {
            var settings = new ConfigMap();
            settings.setData(Map.of("attachment", "{\"console\":{\"policyName\":\"" + policyName + "\"}}"));
            return Mono.just(settings);
          }
          return Mono.justOrEmpty(db.get(args[1])).map(this::copy);
        }
        var item = (ConfigMap) args[0];
        if (failCommit && item.getData().getOrDefault("job", "").contains("\"status\":\"success\"")) {
          failCommit = false;
          return Mono.error(new IllegalStateException("write unavailable"));
        }
        db.put(item.getMetadata().getName(), copy(item));
        if (loseAcknowledgement && item.getData().getOrDefault("job", "").contains("\"status\":\"success\"")) {
          loseAcknowledgement = false;
          return Mono.error(new IllegalStateException("acknowledgement unavailable"));
        }
        return Mono.just(item);
      }));
  private final OwnedConfigMaps storage = new OwnedConfigMaps(client, json);
  private final AttachmentService attachments = (AttachmentService) Proxy.newProxyInstance(
    getClass().getClassLoader(), new Class<?>[] {AttachmentService.class}, (proxy, method, args) -> {
      return switch (method.getName()) {
        case "upload" -> {
          assertThat(args[0]).isEqualTo(owner.name());
          assertThat(args[1]).isEqualTo(policyName);
          assertThat(args[3]).isInstanceOf(org.springframework.http.codec.multipart.FilePart.class);
          var attachment = new Attachment();
          attachment.setMetadata(new Metadata());
          attachment.getMetadata().setName("generated");
          attachment.getMetadata().setCreationTimestamp(Instant.now());
          attachment.getMetadata().setAnnotations(Map.of("internal", "storage-only"));
          yield Mono.just(attachment);
        }
        case "getPermalink" -> link.doOnSubscribe(ignored -> waitingForLink.countDown());
        case "delete" -> Mono.fromSupplier(() -> {
          deleted.incrementAndGet();
          return (Attachment) args[0];
        });
        default -> throw new UnsupportedOperationException(method.getName());
      };
    });
  private final HaloAiConsoleEndpoint api = new HaloAiConsoleEndpoint(client,
    new AiFoundationModelInvoker(null) {
      @Override public Mono<ImageResult> generateImage(String modelName, Map<String, Object> payload) {
        return result;
      }

      @Override public Mono<StreamingText> streamText(String model, List<Map<String, Object>> messages, int maxTokens) {
        return stream;
      }
    }, attachments, null, false);

  @Test
  void uploadReturnsOnlyTheAttachmentReferenceEvenWithRealisticHaloTimestamps() {
    var response = (org.springframework.web.reactive.function.server.EntityResponse<?>)
      api.forwardAttachmentUpload(owner, new byte[5], org.springframework.http.MediaType.IMAGE_PNG).block(WAIT);
    assertThat(response.statusCode().value()).isEqualTo(200);
    var body = (Map<?, ?>) response.entity();
    assertThat(body.get("metadata")).isEqualTo(Map.of("name", "generated"));
    assertThat(body.get("status")).isEqualTo(Map.of("permalink", LINK));
    assertThat(((Map<?, ?>) body.get("spec")).get("mediaType")).isEqualTo("image/png");
    assertThat(body.toString()).doesNotContain("storage-only", "creationTimestamp");
  }

  @Test
  void uploadUsesTheDefaultConsolePolicyButRejectsARecreatedAccount() {
    policyName = "default-policy";
    assertThat(api.forwardAttachmentUpload(owner, new byte[5], org.springframework.http.MediaType.IMAGE_PNG)
      .block(WAIT).statusCode().value()).isEqualTo(200);
    created = created.plusSeconds(1);
    assertThatThrownBy(() -> api.forwardAttachmentUpload(owner, new byte[5],
      org.springframework.http.MediaType.IMAGE_PNG).block(WAIT))
      .isInstanceOf(ResponseStatusException.class).hasMessageContaining("502");
  }

  private ConfigMap copy(ConfigMap item) {
    var copy = new ConfigMap();
    copy.setMetadata(item.getMetadata());
    copy.setData(new HashMap<>(item.getData()));
    return copy;
  }

  private void seed(String type, List<?> messages) throws Exception {
    var job = Map.of("type", type, "id", "job-1", "owner", owner.name(), "status", "running",
      "assistantId", "reply", "sessionId", "chat-1", "createdAt", System.currentTimeMillis(),
      "model", "test", "promptTokens", 5);
    storage.create(owner, OwnedConfigMaps.JOB, "job-1", Map.of("job", json.writeValueAsString(job))).block();
    storage.create(owner, OwnedConfigMaps.SESSION, "chat-1",
      Map.of("session", json.writeValueAsString(Map.of("id", "chat-1", "messages", messages)))).block();
    storage.create(owner, OwnedConfigMaps.USAGE, day, Map.of("owner", owner.name(), "day", day,
      "tokens", "0", "reservations", "{\"job-1\":{}}")).block();
  }

  private Map<String, Object> state(String type, String content) {
    return Map.of("_type", type, "_sessionId", "chat-1", "_assistantId", "reply",
      "_promptTokens", 5, "content", content, "reasoning", "");
  }

  private String record(String kind, String id) {
    return storage.fetch(owner, kind, id).block(WAIT).getData().get(kind);
  }

  private void startImageJob(Duration timeout) throws Exception {
    seed("image", List.of());
    var reservation = new HaloAiConsoleEndpoint.UsageReservation(owner, day, 5, 100, "job-1");
    api.runImageJobV2(owner, "chat-1", "reply", "job-1", "test", Map.of(), 5, Map.of(), reservation, timeout);
  }

  private void startChatJob(Duration timeout) throws Exception {
    seed("chat", List.of());
    var reservation = new HaloAiConsoleEndpoint.UsageReservation(owner, day, 5, 100, "job-1");
    api.runChatJob(owner, "chat-1", "reply", "job-1", "test", List.of(), 5, Map.of(), reservation, timeout);
  }

  private void useImage() throws Exception {
    var png = new ByteArrayOutputStream();
    ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", png);
    var image = new GeneratedImage("", Base64.getEncoder().encodeToString(png.toByteArray()), "image/png", "");
    result = Mono.just(new ImageResult(List.of(image), 5, 10, 15));
  }

  private void awaitCompletion(String status, int expectedDeletes) throws Exception {
    var until = System.nanoTime() + WAIT.toNanos();
    while (System.nanoTime() < until) {
      var usage = storage.fetch(owner, OwnedConfigMaps.USAGE, day).block(WAIT).getData();
      if ("{}".equals(usage.get("reservations")) && deleted.get() == expectedDeletes) break;
      Thread.sleep(10);
    }
    assertThat(storage.fetch(owner, OwnedConfigMaps.USAGE, day).block(WAIT).getData())
      .containsEntry("reservations", "{}");
    assertThat(deleted.get()).isEqualTo(expectedDeletes);
    var expected = "\"status\":\"" + status + "\"";
    assertThat(record("log", "job-1")).contains(expected);
    for (String entry : List.of(record("job", "job-1"), record("session", "chat-1"))) {
      assertThat(entry).contains(expected).doesNotContain("正在生成图像");
      if (!"success".equals(status)) assertThat(entry).doesNotContain(LINK);
    }
  }

  @Test
  void rejectsTooManyMessagesBeforeSilentlyDroppingTheAssistant() {
    var messages = new ArrayList<Map<String, String>>();
    for (int i = 0; i < 300; i++) messages.add(Map.of("id", "message-" + i, "role", "user"));
    messages.add(Map.of("id", "reply", "role", "assistant"));
    assertThatThrownBy(() -> api.normalizeSessionSnapshot("chat-1", owner.name(), Map.of("messages", messages), 1024))
      .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
  }

  @Test
  void oversizedReplyStillFinishesAndSettlesTheJob() throws Exception {
    var messages = new ArrayList<Map<String, String>>();
    for (int i = 0; i < 5; i++) {
      messages.add(Map.of("id", "message-" + i, "role", "user", "content", "x".repeat(179_600)));
    }
    seed("chat", messages);
    var events = api.jobEvents.sink(owner.namespace() + "/job-1").asFlux().collectList().toFuture();
    api.updateJobAndSession(owner, "job-1", state("chat", "x".repeat(3500)), "success", "").block(WAIT);
    assertThat(record("job", "job-1")).contains("\"status\":\"error\"", "会话");
    assertThat(record("log", "job-1")).contains("\"status\":\"error\"");
    assertThat(events.get(2, TimeUnit.SECONDS)).singleElement()
      .satisfies(event -> assertThat(event.get("status")).isEqualTo("error"));
  }

  @Test
  void emptyCancellationDoesNotChargeForUiText() throws Exception {
    seed("chat", List.of());
    api.updateJobAndSession(owner, "job-1", state("chat", ""), "cancelled", "停止").block(WAIT);
    assertThat(record("job", "job-1")).contains("已停止生成", "\"completionTokens\":0");
    assertThat(record("log", "job-1")).contains("\"completionTokens\":0", "\"totalTokens\":5");
  }

  @Test
  void missingChatModelDoesNotSucceed() throws Exception {
    startChatJob(WAIT);
    awaitCompletion("error", 0);
    assertThat(record("job", "job-1")).contains("确认模型已启用", "\"completionTokens\":0");
  }

  @Test
  void emptyChatDeltasAndEmptyFinalResultDoNotSucceed() throws Exception {
    stream = Mono.just(new StreamingText(Flux.empty(), Mono.empty()));
    startChatJob(WAIT);
    awaitCompletion("error", 0);
    assertThat(record("job", "job-1")).contains("未返回回复正文", "\"completionTokens\":0");
  }

  @Test
  void reasoningAloneIsNotAFinalAnswerAndPreservesReportedUsage() throws Exception {
    stream = Mono.just(new StreamingText(Flux.empty(), Mono.just(new TextResult(" ", "thinking", 5, 10, 15))));
    startChatJob(WAIT);
    awaitCompletion("error", 0);
    assertThat(record("job", "job-1")).contains("仅返回了思考过程", "thinking", "\"totalTokens\":15");
  }

  @Test
  void deltasWithoutSeparateResultStillSucceed() throws Exception {
    stream = Mono.just(new StreamingText(Flux.just(new TextDelta("text", "streamed", "")), Mono.empty()));
    startChatJob(WAIT);
    awaitCompletion("success", 0);
    assertThat(record("job", "job-1")).contains("streamed");
  }

  @Test
  void finalTextWithoutDeltasStillSucceeds() throws Exception {
    stream = Mono.just(new StreamingText(Flux.empty(), Mono.just(new TextResult("final", "", 5, 3, 8))));
    startChatJob(WAIT);
    awaitCompletion("success", 0);
    assertThat(record("job", "job-1")).contains("final", "\"totalTokens\":8");
  }

  @Test
  void activeChatStreamHasAnOverallDeadlineAndRetainsPartialText() throws Exception {
    stream = Mono.just(new StreamingText(Flux.interval(Duration.ofMillis(25))
      .map(tick -> new TextDelta("text", "partial", "")), Mono.never()));
    startChatJob(Duration.ofSeconds(1));
    awaitCompletion("error", 0);
    assertThat(record("job", "job-1")).contains("超时", "partial");
  }

  @Test
  void emptyPublisherIsAnAuditedFailure() throws Exception {
    startImageJob(WAIT);
    awaitCompletion("error", 0);
    assertThat(record("job", "job-1")).contains("未返回");
  }

  @Test
  void emptyImageListIsAnAuditedFailureAndKeepsProviderUsage() throws Exception {
    result = Mono.just(new ImageResult(List.of(), 5, 10, 15));
    startImageJob(WAIT);
    awaitCompletion("error", 0);
    assertThat(record("log", "job-1")).contains("\"totalTokens\":15");
  }

  @Test
  void successfulJobRetainsTheAttachment() throws Exception {
    useImage();
    startImageJob(WAIT);
    awaitCompletion("success", 0);
    assertThat(record("job", "job-1")).contains(LINK);
    assertThat(record("session", "chat-1")).contains(LINK);
  }

  @Test
  void durableSuccessWithLostAcknowledgementStillRetainsTheAttachment() throws Exception {
    useImage();
    loseAcknowledgement = true;
    startImageJob(WAIT);
    awaitCompletion("success", 0);
    assertThat(record("job", "job-1")).contains(LINK);
    assertThat(record("session", "chat-1")).contains(LINK);
  }

  @Test
  void failedJobWriteClearsTheRolledBackReference() throws Exception {
    useImage();
    failCommit = true;
    startImageJob(WAIT);
    awaitCompletion("error", 1);
  }

  @Test
  void emptyPermalinkRollsBackTheUpload() throws Exception {
    useImage();
    link = Mono.empty();
    startImageJob(WAIT);
    awaitCompletion("error", 1);
  }

  @Test
  void deadlineIncludesAttachmentService() throws Exception {
    useImage();
    link = Mono.never();
    startImageJob(Duration.ofSeconds(1));
    awaitCompletion("error", 1);
    assertThat(record("job", "job-1")).contains("超时");
  }

  @Test
  void shutdownWhileWaitingForPermalinkRollsBackTheUpload() throws Exception {
    useImage();
    link = Mono.never();
    startImageJob(WAIT);
    assertThat(waitingForLink.await(2, TimeUnit.SECONDS)).isTrue();
    api.destroy();
    awaitCompletion("interrupted", 1);
  }

  @Test
  void cancellationByAnotherInstanceCannotCommitAttachments() throws Exception {
    useImage();
    var pending = Sinks.<URI>one();
    link = pending.asMono();
    startImageJob(WAIT);
    assertThat(waitingForLink.await(2, TimeUnit.SECONDS)).isTrue();
    new HaloAiConsoleEndpoint(client, null, null, null, false)
      .updateJobAndSession(owner, "job-1", state("image", ""), "cancelled", "停止").block(WAIT);
    pending.tryEmitValue(URI.create(LINK));
    awaitCompletion("cancelled", 1);
  }
}
