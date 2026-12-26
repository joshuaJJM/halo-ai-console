package io.github.joshuajj.haloaiconsole.api;

import io.github.joshuajj.haloaiconsole.security.KubernetesNamePolicy;
import java.time.Instant;
import java.util.Objects;

/** Halo's metadata creation time distinguishes successive accounts with the same login. */
record Account(String name, Instant created) {
  Account {
    if (name == null || name.isBlank()) throw new IllegalArgumentException("缺少登录账号。");
    Objects.requireNonNull(created, "缺少账号创建时间。");
  }

  String namespace() {
    return KubernetesNamePolicy.canonicalOwnerName(name + "\u0000" + created);
  }
}
