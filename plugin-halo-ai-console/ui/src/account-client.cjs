(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  if (root) root.HaloAiAccountClient = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  const LOGIN_EXPIRED = "登录已失效，已隐藏本地数据。请重新登录。";

  function browserStorage() {
    try {
      return window.localStorage;
    } catch (_) {
      // Some browsers throw SecurityError even when accessing the property.
      return null;
    }
  }

  function createAccountClient(axios, base, createOwnerCache) {
    let current = null;
    let identityRequest = null;
    const resetViews = new Set();

    function forgetSynced(cache) {
      ["selected", "settings", "call-logs"].forEach(cache.remove);
      // Older versions kept pending bodies only in the recent sessions list.
      // Keep the minimum recovery copy when an account leaves this browser.
      try {
        const pending = JSON.parse(cache.read("pending-session-sync") || "{}");
        const recent = JSON.parse(cache.read("sessions") || "[]");
        const drafts = recent.filter((session) => Object.hasOwn(pending, session.id));
        if (drafts.length) cache.write("sessions", JSON.stringify(drafts));
        else cache.remove("sessions");
      } catch (_) {
        // Unreadable browser state cannot safely be classified as synced.
        // The old namespace stays inaccessible to the new login.
      }
    }

    function resetAccount(reason = "") {
      if (current) forgetSynced(current.cache);
      current = null;
      identityRequest = null;
      resetViews.forEach((reset) => reset(reason));
    }

    // A new login always gets a distinct object, even when the same person signs back in.
    function bindAccount(owner, key) {
      const cache = createOwnerCache(browserStorage(), "halo-ai-console-v2");
      cache.setOwner(key);
      const account = Object.freeze({
        owner, key, cache,
        get: (path) => request("get", path),
        delete: (path) => request("delete", path),
        post: (path, body, headers) => request("post", path, body, headers),
        put: (path, body) => request("put", path, body),
      });

      async function request(method, path, body, headers) {
        if (account !== current) throw new Error("账号已变化，请刷新页面。");
        const config = { headers: { ...headers, "X-Halo-AI-Account": key } };
        try {
          return method === "get" || method === "delete"
            ? await axios[method](base + path, config)
            : await axios[method](base + path, body, config);
        } catch (cause) {
          if (account === current && cause?.response?.status === 401) resetAccount(LOGIN_EXPIRED);
          throw cause;
        }
      }
      return account;
    }

    // Share only the identity lookup. A stalled data request must not block a login check.
    function identify() {
      if (identityRequest) return identityRequest;
      const pending = axios.get(`${base}/me/identity`, { timeout: 15000 }).then(({ data }) => {
        if (pending !== identityRequest) return null;
        const owner = String(data?.owner || "").trim();
        const key = String(data?.accountKey || "").trim();
        if (!owner || !key) {
          resetAccount("账号校验信息缺失，请刷新插件后重试。");
          return null;
        }
        if (current?.key !== key || current.owner !== owner) {
          resetAccount();
          current = bindAccount(owner, key);
        }
        return { account: current, canViewAllLogs: Boolean(data.canViewAllLogs), canViewAudit: Boolean(data.canViewAudit) };
      }).catch((cause) => {
        if (pending !== identityRequest) return null;
        if (cause?.response?.status !== 401) throw cause;
        resetAccount(LOGIN_EXPIRED);
        return null;
      }).finally(() => {
        if (pending === identityRequest) identityRequest = null;
      });
      identityRequest = pending;
      return pending;
    }

    return { get current() { return current; }, identify, resetAccount, resetViews };
  }

  return { createAccountClient };
});
