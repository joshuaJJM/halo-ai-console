package io.github.joshuajj.haloaiconsole.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.joshuajj.haloaiconsole.security.KubernetesNamePolicy;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/** Only the candidate search uses prefixes. Reads and deletes share the same record-level check. */
final class OwnedConfigMaps {
  static final String STORE = "store";
  static final String SESSION = "session";
  static final String JOB = "job";
  static final String LOG = "log";
  static final String USAGE = "usage";
  static final String SESSION_KEY_PREFIX = "session:";
  static final String VERIFIED = "halo-ai-console.halo.run/verified-account";
  private static final String LEGACY = "halo-ai-console-";
  private static final String CURRENT = "halo-ai-console-v2-";
  private final ReactiveExtensionClient client;
  private final ObjectMapper mapper;

  OwnedConfigMaps(ReactiveExtensionClient client, ObjectMapper mapper) {
    this.client = client;
    this.mapper = mapper;
  }

  Mono<Account> account(String name) {
    return client.fetch(User.class, name)
      .filter(user -> user.getMetadata() != null && name.equals(user.getMetadata().getName())
        && user.getMetadata().getCreationTimestamp() != null && user.getMetadata().getDeletionTimestamp() == null)
      .map(user -> new Account(name, user.getMetadata().getCreationTimestamp()))
      .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录账号已失效，请重新登录。")))
      .onErrorMap(error -> !(error instanceof ResponseStatusException), error ->
        new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法核验账号，请稍后重试。", error));
  }

  static boolean isKind(ConfigMap item, String kind) {
    if (item.getMetadata() == null || item.getMetadata().getName() == null || deleting(item)) return false;
    var key = item.getMetadata().getName();
    return key.startsWith(CURRENT + kind + "-") || key.startsWith(LEGACY + kind + "-");
  }

  // Halo acknowledges a delete before its garbage collector removes the ConfigMap.
  private static boolean deleting(ConfigMap item) {
    return item.getMetadata().getDeletionTimestamp() != null;
  }

  private String key(Account account, String kind, String id) {
    return CURRENT + kind + "-" + account.namespace() + (STORE.equals(kind) ? "" : "-" + id);
  }

  private List<String> historicBases(Account account, String kind) {
    var name = account.name();
    var prefix = LEGACY + kind + "-";
    return List.of(prefix + KubernetesNamePolicy.canonicalOwnerName(name),
      prefix + KubernetesNamePolicy.canonicalName("owner", name),
      prefix + KubernetesNamePolicy.legacyName("owner", name));
  }

  private Flux<ConfigMap> candidates(Account account, String kind) {
    var base = key(account, kind, "");
    var older = historicBases(account, kind);
    return client.list(ConfigMap.class, item -> {
      if (!isKind(item, kind)) return false;
      var name = item.getMetadata().getName();
      if (name.startsWith(CURRENT)) {
        return STORE.equals(kind) ? name.equals(base) : name.startsWith(base);
      }
      return older.stream().anyMatch(old -> STORE.equals(kind) ? name.equals(old) : name.startsWith(old + "-"));
    }, Comparator.comparing(item -> item.getMetadata().getName()));
  }

  private enum Match { OWN, OTHER, UNKNOWN }

  boolean owns(Account account, String kind, ConfigMap item) {
    return !deleting(item) && match(account, kind, item, null) == Match.OWN;
  }

  // Older markers contained only the version and time. Resolve the suffix only after
  // administrator verification, and never accept an ambiguous historical prefix.
  String tombstoneId(Account account, ConfigMap item) {
    var data = item.getData();
    if (data.containsKey("_recordId")) return data.get("_recordId");
    var meta = item.getMetadata();
    if (meta.getAnnotations() == null || !account.namespace().equals(meta.getAnnotations().get(VERIFIED))
      || !data.keySet().equals(java.util.Set.of("tombstoneVersion", "deletedAt"))) return null;
    try {
      if (Long.parseLong(data.get("tombstoneVersion")) <= 0 || Long.parseLong(data.get("deletedAt")) <= 0) {
        return null;
      }
    } catch (NumberFormatException invalid) {
      return null;
    }
    var name = meta.getName();
    var ids = historicBases(account, SESSION).stream().distinct()
      .filter(base -> name.startsWith(base + "-"))
      .map(base -> name.substring(base.length() + 1))
      .filter(id -> !id.isBlank() && id.equals(KubernetesNamePolicy.canonicalName("chat", id))).toList();
    return ids.size() == 1 ? ids.getFirst() : null;
  }

  private Match match(Account account, String kind, ConfigMap item, String expectedId) {
    var meta = item.getMetadata();
    var name = meta.getName();
    var data = item.getData();
    if (data == null) return Match.UNKNOWN;
    var current = name.startsWith(CURRENT);
    var id = data.get("_recordId");
    var owner = data.get("_owner");
    var marker = meta.getAnnotations() == null ? null : meta.getAnnotations().get(VERIFIED);
    if (current && (!account.namespace().equals(data.get("_account"))
      || !account.name().equals(owner) || id == null)) return Match.UNKNOWN;
    if (!current && marker != null && !account.namespace().equals(marker)) return Match.OTHER;

    // Legacy sessions and stores had no authenticated owner field. Only a verified
    // administrator annotation can make them eligible, never a username lookup.
    if (STORE.equals(kind)) {
      if (!current && marker == null) return Match.UNKNOWN;
      id = "";
    } else if (USAGE.equals(kind)) {
      owner = data.get("owner");
      id = data.get("day");
    } else if (!SESSION.equals(kind) || data.containsKey("session")) {
      try {
        var record = mapper.readTree(data.get(kind));
        if (!SESSION.equals(kind)) owner = record.path("owner").asText("");
        if (!LOG.equals(kind)) id = record.path("id").asText("");
      } catch (Exception invalid) {
        return Match.UNKNOWN;
      }
    } else if (!current && id == null) {
      id = tombstoneId(account, item);
    }
    if (!current && LOG.equals(kind)) {
      // Older log IDs are timestamp + UUID. The stored server-authored owner is mandatory.
      for (var base : historicBases(account, kind)) {
        if (name.startsWith(base + "-")) {
          id = name.substring(base.length() + 1);
          break;
        }
      }
    }
    if (id == null || (!STORE.equals(kind) && id.isBlank())) return Match.UNKNOWN;
    if (expectedId != null && !expectedId.equals(id)) return Match.OTHER;
    if (current) {
      if (!id.equals(data.get("_recordId")) || !name.equals(key(account, kind, id))) return Match.UNKNOWN;
    } else {
      var suffix = STORE.equals(kind) ? "" : "-" + id;
      if (historicBases(account, kind).stream().noneMatch(base -> name.equals(base + suffix))) return Match.OTHER;
      if (SESSION.equals(kind) && marker == null) return Match.UNKNOWN;
    }
    if (!current && (SESSION.equals(kind) || STORE.equals(kind))) return Match.OWN;
    if (owner == null || owner.isBlank()) return Match.UNKNOWN;
    if (!owner.equals(account.name())) return current ? Match.UNKNOWN : Match.OTHER;
    if (!current && marker == null && (meta.getCreationTimestamp() == null
      || meta.getCreationTimestamp().isBefore(account.created()))) return Match.UNKNOWN;
    return Match.OWN;
  }

  Mono<ConfigMap> fetch(Account account, String kind, String id) {
    return fetch(account, kind, id, false);
  }

  Mono<ConfigMap> fetchForWrite(Account account, String kind, String id) {
    return fetch(account, kind, id, true);
  }

  private Mono<ConfigMap> fetch(Account account, String kind, String id, boolean writing) {
    var primary = key(account, kind, id);
    var suffix = STORE.equals(kind) ? "" : "-" + id;
    return Mono.defer(() -> client.fetch(ConfigMap.class, primary))
      .flatMap(item -> deleting(item) || match(account, kind, item, id) == Match.OWN
        ? Mono.just(item) : Mono.error(conflict()))
      .switchIfEmpty(Flux.fromIterable(historicBases(account, kind)).distinct()
        .concatMap(base -> client.fetch(ConfigMap.class, base + suffix))
        .handle((item, sink) -> {
          if (deleting(item)) {
            if (writing) sink.error(deletionInProgress());
            return;
          }
          var match = match(account, kind, item, id);
          if (match == Match.OWN) sink.next(item);
          else if (match == Match.UNKNOWN && (writing || USAGE.equals(kind))) sink.error(conflict());
        }).cast(ConfigMap.class).take(2).collectList()
        .flatMap(items -> items.size() > 1 ? Mono.error(conflict()) : Mono.justOrEmpty(items.stream().findFirst())))
      // Filter here so a pending primary deletion cannot reactivate a historic fallback.
      .flatMap(item -> {
        if (!deleting(item)) return Mono.just(item);
        return writing ? Mono.error(deletionInProgress()) : Mono.empty();
      });
  }

  private ResponseStatusException deletionInProgress() {
    return new ResponseStatusException(HttpStatus.CONFLICT, "该记录正在删除，暂时无法写入，请稍后重试。");
  }

  private ResponseStatusException conflict() {
    return new ResponseStatusException(HttpStatus.CONFLICT, "存储记录归属无法确认，已暂停写入。请联系管理员核验历史数据。");
  }

  Mono<ConfigMap> create(Account account, String kind, String id, Map<String, String> values) {
    var item = new ConfigMap();
    var meta = new Metadata();
    meta.setName(key(account, kind, id));
    item.setMetadata(meta);
    var data = new LinkedHashMap<>(values);
    data.put("_owner", account.name());
    data.put("_account", account.namespace());
    data.put("_recordId", id);
    item.setData(data);
    return client.create(item);
  }

  Flux<ConfigMap> list(Account account, String kind) {
    return candidates(account, kind)
      .filter(item -> owns(account, kind, item));
  }

  // Lazy global sweep, once per cleanup pass with expired markers. Legacy markers
  // may have a verified namespace but no account name to look up individually.
  Mono<Map<String, Account>> accountsByNamespace() {
    return client.list(User.class, user -> user.getMetadata() != null
        && user.getMetadata().getName() != null && !user.getMetadata().getName().isBlank()
        && user.getMetadata().getCreationTimestamp() != null && user.getMetadata().getDeletionTimestamp() == null,
        Comparator.comparing(user -> user.getMetadata().getName()))
      .map(user -> new Account(user.getMetadata().getName(), user.getMetadata().getCreationTimestamp()))
      .collectMap(Account::namespace);
  }

  Mono<Boolean> clearVerifiedSessionCopies(Account account, String sessionId) {
    var stores = Flux.concat(Mono.just(key(account, STORE, "")), Flux.fromIterable(historicBases(account, STORE)));
    return stores.distinct().concatMap(name -> client.fetch(ConfigMap.class, name))
      .concatMap(store -> {
        if (deleting(store)) return Mono.just(false);
        var ownership = match(account, STORE, store, null);
        if (ownership == Match.UNKNOWN) return Mono.just(false);
        if (ownership == Match.OTHER) return Mono.just(true);
        var data = new LinkedHashMap<>(store.getData());
        var key = SESSION_KEY_PREFIX + sessionId;
        if (!data.containsKey(key)) return Mono.just(true);
        try {
          if (!sessionId.equals(mapper.readTree(data.get(key)).path("id").asText())) return Mono.just(false);
        } catch (Exception malformed) {
          return Mono.just(false);
        }
        data.remove(key);
        store.setData(data);
        return client.update(store).map(saved -> !saved.getData().containsKey(key)).defaultIfEmpty(false);
      })
      .all(Boolean::booleanValue);
  }

  Mono<Boolean> mayHaveSessionCopies(Account account) {
    return candidates(account, STORE).any(store -> switch (match(account, STORE, store, null)) {
      case UNKNOWN -> true;
      case OTHER -> false;
      case OWN -> store.getData().keySet().stream().anyMatch(key -> key.startsWith(SESSION_KEY_PREFIX));
    });
  }

  Flux<String> unverified(Account account) {
    return Flux.fromIterable(List.of(STORE, SESSION, JOB, LOG, USAGE))
      .concatMap(kind -> candidates(account, kind)
        .any(item -> match(account, kind, item, null) == Match.UNKNOWN)
        .filter(Boolean::booleanValue).map(ignored -> kind));
  }
}
