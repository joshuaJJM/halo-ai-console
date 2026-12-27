package io.github.joshuajj.haloaiconsole.api;

import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.endpoint.SimpleFilePart;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.SystemSetting;

/** Upload sanitized bytes with the Console storage policy, including from background subscriptions. */
final class ConsoleAttachmentStore {
  private final ReactiveExtensionClient client;
  private final AttachmentService service;
  private final OwnedConfigMaps accounts;

  ConsoleAttachmentStore(ReactiveExtensionClient client, AttachmentService service, OwnedConfigMaps accounts) {
    this.client = client;
    this.service = service;
    this.accounts = accounts;
  }

  Mono<Attachment> upload(Account owner, String filename, byte[] bytes, MediaType mediaType) {
    return options(SystemSetting.SYSTEM_CONFIG)
      .switchIfEmpty(Mono.defer(() -> options(SystemSetting.SYSTEM_CONFIG_DEFAULT)))
      .switchIfEmpty(Mono.error(new IllegalStateException("请先配置 Halo 控制台附件存储策略。")))
      .flatMap(options -> accounts.account(owner.name()).filter(owner::equals)
        .switchIfEmpty(Mono.error(new IllegalStateException("上传账号已变化，请重新登录。")))
        .flatMap(verified -> {
          var part = new SimpleFilePart(filename,
            Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)), mediaType);
          // The Flux overload depends on the request's security context. A background
          // Job only retains the original, server-verified account.
          return service.upload(verified.name(), options.policyName(), options.groupName(), part, null);
        }));
  }

  private Mono<SystemSetting.Attachment.UploadOptions> options(String key) {
    return client.fetch(ConfigMap.class, key)
      .filter(item -> item.getData() != null && item.getData().containsKey(SystemSetting.Attachment.GROUP))
      .map(item -> SystemSetting.get(item.getData(), SystemSetting.Attachment.GROUP, SystemSetting.Attachment.class))
      .mapNotNull(SystemSetting.Attachment::console)
      .filter(options -> options.policyName() != null && !options.policyName().isBlank());
  }
}
