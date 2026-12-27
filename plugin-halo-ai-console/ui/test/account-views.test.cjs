const test = require("node:test");
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const vm = require("node:vm");

const entry = ["src/owner-cache.cjs", "src/account-client.cjs", "src/personal-data.cjs", "src/session-target.cjs", "src/session-version.cjs",
  "src/job-status.cjs", "src/model-selection.cjs", "main.js"].map((name) => readFileSync(join(__dirname, "..", name), "utf8")).join("\n");
const idle = () => new Promise((resolve) => setImmediate(resolve));
const key = (id, name) => `halo-ai-console-v2:key-${id}:${name}`;

// Exercise the real registered route components. Model Vue's deferred selectedId watcher,
// browser focus, local storage and pending requests without a browser or real account.
function consoleHost({ blockedStorage = false } = {}) {
  const host = { owner: "alice", handlers: {}, requests: [], downloads: [], alerts: [], reloads: 0, storage: new Map() };
  const timers = new Set();
  const focus = new Set();
  let hooks;
  const Vue = {
    h(type, props, children) {
      if (typeof props === "string" || Array.isArray(props)) return { type, props: {}, children: props };
      return { type, props: props || {}, children: typeof children === "function" ? children() : children };
    },
    ref(value) {
      const watches = [];
      return {
        watches,
        get value() { return value; },
        set value(next) {
          if (next === value) return;
          value = next;
          watches.forEach((watch) => queueMicrotask(watch));
        },
      };
    },
    computed: (get) => ({ get value() { return get(); } }),
    watch(ref, callback) {
      ref.watches?.push(callback);
      if (Array.isArray(ref)) hooks.updateContext = callback;
    },
    nextTick: queueMicrotask,
    markRaw: (value) => value,
    onMounted: (callback) => { hooks.mount = callback; },
    onActivated: (callback) => { hooks.activate = callback; },
    onBeforeUnmount: (callback) => { hooks.unmount = callback; },
  };
  const request = async (method, url, body, options) => {
    const path = url.split("/v1alpha1/")[1];
    const owner = host.owner;
    const name = method + " " + path;
    const record = { name, owner, body, options };
    host.requests.push(record);
    if (host.handlers[name]) return { data: await host.handlers[name](record) };
    if (name === "GET me/identity") {
      if (!owner) throw { response: { status: 401 } };
      return { data: { owner, accountKey: "key-" + owner } };
    }
    if (name === "GET settings") return { data: { memoryText: owner + "-memory" } };
    if (name === "GET sessions-with-messages") return { data: [{
      id: "shared-id", title: owner + "-title", messages: [], createdAt: 1, updatedAt: 5, _version: 1,
    }] };
    if (name === "GET model-options?enabled=true") return { data: [{ name: "test", modelType: "language" }] };
    if (name === "GET default-model-slots") return { data: { languageModelName: "test" } };
    if (name === "PUT settings" || name === "PUT sessions/shared-id/snapshot") return { data: body };
    if (name === "GET jobs/recoverable" || name === "GET call-logs") return { data: [] };
    throw new Error("Unhandled " + name);
  };
  const axiosInstance = {
    get: (url, options) => request("GET", url, null, options),
    delete: (url, options) => request("DELETE", url, null, options),
    put: (url, body, options) => request("PUT", url, body, options),
    post: (url, body, options) => request("POST", url, body, options),
  };
  const context = {
    Vue, HaloUiShared: { definePlugin: (plugin) => plugin }, HaloApiClient: { axiosInstance },
    DOMPurify: { sanitize() {} }, Blob, AbortController,
    URL: { createObjectURL: (blob) => blob, revokeObjectURL() {} },
    document: {
      addEventListener() {}, removeEventListener() {},
      createElement: () => ({ click() { host.downloads.push(this.href); } }),
    },
    get localStorage() {
      if (blockedStorage) throw new DOMException("disabled", "SecurityError");
      return {
        getItem: (name) => host.storage.get(name) ?? null,
        setItem: (name, value) => host.storage.set(name, value),
        removeItem: (name) => host.storage.delete(name),
      };
    },
    addEventListener: (name, fn) => { if (name === "focus") focus.add(fn); },
    removeEventListener: (name, fn) => { if (name === "focus") focus.delete(fn); },
    requestAnimationFrame: (fn) => fn(),
    setTimeout: (fn) => { timers.add(fn); return fn; },
    clearTimeout: (fn) => timers.delete(fn),
    alert: (text) => host.alerts.push(text),
    confirm: () => true,
    location: { reload: () => host.reloads++ },
  };
  context.window = context;
  vm.runInNewContext(entry, context);
  host.focus = async (owner) => {
    host.owner = owner;
    focus.forEach((fn) => fn());
    await idle();
  };
  host.tick = async () => {
    const due = [...timers];
    timers.clear();
    due.forEach((fn) => fn());
    await idle();
  };
  host.mount = async (name) => {
    hooks = {};
    const render = context["halo-ai-console"].routes.find(({ route }) => route.name === name).route.component.setup();
    hooks.mount();
    await idle();
    const nodes = () => {
      const result = [];
      function visit(node) {
        if (!node || typeof node !== "object") return;
        result.push(node);
        if (Array.isArray(node.children)) node.children.forEach(visit);
      }
      visit(render());
      return result;
    };
    const find = (match) => {
      const node = nodes().find(match);
      assert.ok(node, "Missing node: " + match);
      return node.props;
    };
    return {
      ...hooks, find,
      text: () => nodes().filter((n) => n.type !== "style" && typeof n.children === "string")
        .map((n) => n.children).join(" "),
      button: (label) => find((n) => n.children === label),
      input: (cls) => find((n) => n.props.class === cls),
      memory: () => find((n) => n.type === "textarea"),
    };
  };
  return host;
}

function modelHost({ policy = {}, withImage = false } = {}) {
  const host = consoleHost();
  host.handlers["GET settings"] = () => ({ modelPolicy: policy });
  host.handlers["GET model-options?enabled=true"] = () => [
    { name: "plain-name", modelId: "plain", modelType: "language", enabled: true, available: true },
    { name: "vision-name", modelId: "vision", modelType: "language", enabled: true, available: true,
      features: ["streaming", "vision"], capabilities: { language: { imageInput: true } } },
    { name: "image-first", modelType: "image-generation" },
    { name: "image-second", modelType: "image-generation" },
  ];
  host.handlers["GET default-model-slots"] = () => ({
    languageModelName: "vision-name", imageGenerationModelName: "image-second",
  });
  if (withImage) host.handlers["GET sessions-with-messages"] = () => [{
    id: "shared-id", title: "图文", createdAt: 1, updatedAt: 2, _version: 1,
    messages: [{ id: "pic", role: "user", content: "previous",
      files: [{ name: "sample.png", mediaType: "image/png", attachmentName: "sample" }] }],
  }];
  host.handlers["POST jobs/chat"] = host.handlers["POST jobs/image"] = () => ({ id: "job" });
  host.handlers["GET jobs/job"] = () => ({ id: "job", status: "success", content: "response" });
  return host;
}

function selectModel(chat, name) {
  chat.find((node) => node.props["aria-label"] === "使用模型").onChange({ target: { value: name } });
}

for (const [prompt, expected, endpoint] of [["hello", "vision-name", "chat"], ["/image test", "image-second", "image"]]) {
  test("the displayed " + endpoint + " default follows its slot and uses the metadata name in the Job", async () => {
    const host = modelHost();
    const chat = await host.mount("HaloAiConsole");
    chat.memory().onInput({ target: { value: prompt } });
    assert.ok(chat.text().includes("默认（" + expected + "）"));
    await chat.button("发送").onClick();
    assert.equal(host.requests.find((r) => r.name === "POST jobs/" + endpoint).body.model, expected);
  });
}

test("explicit choice overrides custom plugin defaults, which override Foundation slots", async () => {
  const host = modelHost({ policy: { defaultLanguageModelMode: "custom", defaultLanguageModel: "plain-name" } });
  const chat = await host.mount("HaloAiConsole");
  assert.match(chat.text(), /默认（plain-name）/);
  selectModel(chat, "vision-name");
  await chat.button("刷新模型").onClick();
  chat.memory().onInput({ target: { value: "hello" } });
  await chat.button("发送").onClick();
  assert.equal(host.requests.find((r) => r.name === "POST jobs/chat").body.model, "vision-name");
});

test("slot lookup failure requires manual choice, preserves input and never posts to the first model", async () => {
  const host = modelHost();
  host.handlers["GET default-model-slots"] = () => { throw { response: { status: 403 } }; };
  const chat = await host.mount("HaloAiConsole");
  chat.memory().onInput({ target: { value: "typed" } });
  assert.match(chat.text(), /无法读取 AI Foundation 默认模型.*手动选择/);
  assert.ok(chat.button("发送").disabled);
  await chat.button("发送").onClick();
  assert.equal(chat.memory().value, "typed");
  assert.ok(!host.requests.some((r) => r.name.startsWith("POST ")));
  selectModel(chat, "plain-name");
  assert.doesNotMatch(chat.text(), /无法读取 AI Foundation 默认模型/);
  await chat.button("发送").onClick();
  assert.equal(host.requests.find((r) => r.name === "POST jobs/chat").body.model, "plain-name");
});

test("a plain language slot cannot handle prior image context without an explicit or custom vision model", async () => {
  const host = modelHost({ withImage: true });
  host.handlers["GET default-model-slots"] = () => ({ languageModelName: "plain-name" });
  const chat = await host.mount("HaloAiConsole");
  chat.memory().onInput({ target: { value: "next" } });
  assert.match(chat.text(), /手动选择支持图片输入的语言模型/);
  assert.ok(chat.button("发送").disabled);
  selectModel(chat, "vision-name");
  await chat.button("发送").onClick();
  assert.equal(host.requests.find((r) => r.name === "POST jobs/chat").body.model, "vision-name");
});

function imageSourceHost({ url = "/upload/sample.png", inputSources = ["data"], retry = false } = {}) {
  const host = modelHost({ withImage: true });
  const sessions = host.handlers["GET sessions-with-messages"];
  const options = host.handlers["GET model-options?enabled=true"];
  host.handlers["GET sessions-with-messages"] = () => {
    const [session] = sessions();
    session.messages[0].files[0].url = url;
    if (retry) session.messages.push({ id: "answer", role: "assistant", content: "prior result",
      generation: { type: "chat", model: "vision-name" } });
    return [session];
  };
  host.handlers["GET model-options?enabled=true"] = () => {
    const items = options();
    items[1].capabilities.language.inputSources = inputSources;
    items.push({ name: "accepts-urls", modelType: "language",
      capabilities: { language: { imageInput: true, inputSources: ["data", "url"] } } });
    return items;
  };
  return host;
}

test("a data-only vision model blocks uploaded URLs without losing the draft or creating a Job", async () => {
  const host = imageSourceHost();
  const chat = await host.mount("HaloAiConsole");
  chat.memory().onInput({ target: { value: "describe" } });
  assert.match(chat.text(), /请选择支持图片 URL 的模型/);
  assert.ok(chat.button("发送").disabled);
  await chat.button("发送").onClick();
  chat.memory().onKeydown({ key: "Enter", ctrlKey: true });
  assert.equal(chat.memory().value, "describe");
  assert.ok(!host.requests.some((r) => r.name.startsWith("POST ") || r.name.startsWith("PUT ")));
  selectModel(chat, "accepts-urls");
  assert.doesNotMatch(chat.text(), /请选择支持图片 URL 的模型/);
  assert.equal(chat.button("发送").disabled, false);
  await chat.button("发送").onClick();
  assert.equal(host.requests.find((r) => r.name === "POST jobs/chat").body.model, "accepts-urls");
});

test("retry checks the original model before altering messages, even if the current selection accepts URLs", async () => {
  const host = imageSourceHost({ retry: true });
  const chat = await host.mount("HaloAiConsole");
  selectModel(chat, "accepts-urls");
  await chat.button("🔄 重试").onClick();
  await host.tick();
  assert.match(chat.text(), /请选择支持图片 URL 的模型/);
  assert.ok(chat.button("🔄 重试"));
  assert.ok(!host.requests.some((r) => r.name.startsWith("POST ") || r.name.startsWith("PUT ")));
});

test("embedded data and cleared image history remain compatible with data-only models", async () => {
  for (const embedded of [true, false]) {
    const host = imageSourceHost(embedded ? { url: "data:image/png;base64,AA==" } : {});
    const chat = await host.mount("HaloAiConsole");
    if (!embedded) chat.button("清除上下文").onClick();
    chat.memory().onInput({ target: { value: "continue" } });
    assert.equal(chat.button("发送").disabled, false);
    await chat.button("发送").onClick();
    const request = host.requests.find((r) => r.name === "POST jobs/chat");
    assert.equal(request.body.model, "vision-name");
    const file = request.body.requestMessages.flatMap((message) => message.parts).find((part) => part.type === "file");
    if (embedded) assert.ok(file.data && !file.url);
    else assert.equal(file, undefined);
  }
});

test("models with unspecified image sources retain compatibility with attachment URLs", async () => {
  const host = imageSourceHost({ inputSources: null });
  const chat = await host.mount("HaloAiConsole");
  chat.memory().onInput({ target: { value: "continue" } });
  assert.equal(chat.button("发送").disabled, false);
  await chat.button("发送").onClick();
  assert.equal(host.requests.find((r) => r.name === "POST jobs/chat").body.model, "vision-name");
});

test("an unavailable or forbidden slot cannot silently select a different model", async () => {
  const host = modelHost({ policy: { allowedModels: ["plain-name", "disabled"] } });
  const options = host.handlers["GET model-options?enabled=true"];
  host.handlers["GET model-options?enabled=true"] = () => [...options(), { name: "disabled", modelType: "language", available: false }];
  const chat = await host.mount("HaloAiConsole");
  chat.memory().onInput({ target: { value: "typed" } });
  assert.ok(chat.button("发送").disabled);
  assert.doesNotMatch(chat.text(), /vision-name|disabled/);
  selectModel(chat, "disabled");
  await chat.button("发送").onClick();
  assert.ok(!host.requests.some((r) => r.name.startsWith("POST ")));
});

test("legacy default markers are used only if unambiguous and no slot is configured", async () => {
  const host = modelHost();
  const options = host.handlers["GET model-options?enabled=true"];
  host.handlers["GET model-options?enabled=true"] = () => options().map((item) => ({ ...item, default: item.name === "plain-name" }));
  const chat = await host.mount("HaloAiConsole");
  assert.match(chat.text(), /默认（vision-name）/);
  host.handlers["GET default-model-slots"] = () => ({});
  await chat.button("刷新模型").onClick();
  assert.match(chat.text(), /默认（plain-name）/);
  host.handlers["GET model-options?enabled=true"] = () => options().map((item) => ({ ...item, isDefault: true }));
  await chat.button("刷新模型").onClick();
  assert.match(chat.text(), /默认（不可用）/);
});

function longConversation(host) {
  const messages = Array.from({ length: 28 }, (_, i) => ({
    id: "turn-" + i,
    role: i % 2 ? "assistant" : "user",
    content: `<turn-${i}>` + "正文".repeat(1800),
    ...(i % 2 ? { generation: { model: "test", type: "chat" }, reasoning: "private-reasoning" } : {}),
    favorite: i === 1,
    createdAt: 100 + i,
  }));
  host.handlers["GET sessions-with-messages"] = () => [{
    id: "shared-id", title: "长对话", createdAt: 100, updatedAt: 130, messages: structuredClone(messages), _version: 1,
  }];
  host.handlers["GET model-options?enabled=true"] = () => [{ name: "test", modelType: "language", contextWindow: 16000 }];
  return messages;
}

for (const automatic of [false, true]) {
  test((automatic ? "automatic" : "manual") + " compression chunks old messages and preserves the original history", async () => {
    const host = consoleHost();
    const original = longConversation(host);
    const inputs = [];
    host.handlers["POST models/test/generate-text"] = ({ body, options }) => {
      assert.equal(options.headers["X-Halo-AI-Account"], "key-alice");
      assert.equal(body.operation, "context-compression");
      const text = body.messages[0].parts[0].text;
      inputs.push(text);
      return { text: text.startsWith("请合并") ? "合并后的摘要" : "分段摘要" };
    };
    const chat = await host.mount("HaloAiConsole");
    if (automatic) chat.updateContext();
    else await chat.input("context-meter").onClick();
    await idle();
    await host.tick();
    assert.ok(inputs.length >= 3);
    assert.match(inputs.at(-1), /分段摘要/);
    const covered = inputs.join("\n");
    for (let i = 0; i < original.length; i++) {
      assert.equal(covered.includes(`<turn-${i}>`), i < original.length - 8);
    }
    assert.doesNotMatch(covered, /private-reasoning/);
    const cached = JSON.parse(host.storage.get(key("alice", "sessions")))[0];
    const saved = host.requests.find((r) => r.name === "PUT sessions/shared-id/snapshot").body;
    assert.equal(cached.memory, "合并后的摘要");
    assert.equal(saved.memory, "合并后的摘要");
    assert.deepEqual(cached.messages, original);
    assert.deepEqual(structuredClone(saved.messages), original);
  });
}

test("an account change during compression cannot send the remaining chunks as the next login", async () => {
  const host = consoleHost();
  longConversation(host);
  const first = Promise.withResolvers();
  host.handlers["POST models/test/generate-text"] = () => first.promise;
  const chat = await host.mount("HaloAiConsole");
  const compress = chat.input("context-meter").onClick();
  await host.focus("bob");
  first.resolve({ text: "private" });
  await compress;
  await host.tick();
  assert.equal(host.requests.filter((r) => r.name === "POST models/test/generate-text").length, 1);
  assert.ok(!host.requests.some((r) => r.name.startsWith("PUT ")));
  assert.doesNotMatch(chat.text(), /账号已变化|压缩失败/);
});

test("site storage can be completely unavailable while chat and settings still load", async () => {
  const host = consoleHost({ blockedStorage: true });
  const chat = await host.mount("HaloAiConsole");
  const settings = await host.mount("HaloAiConsoleSettings");
  assert.match(chat.text(), /alice-title/);
  assert.equal(settings.memory().value, "alice-memory");
  assert.equal(host.storage.size, 0);
});

test("switching accounts removes synced conversations, preferences and call summaries", async () => {
  const host = consoleHost();
  await host.mount("HaloAiConsole");
  for (const entry of ["settings", "selected", "call-logs"]) host.storage.set(key("alice", entry), "private");
  host.storage.set(key("alice", "sessions"), JSON.stringify([{ id: "already-synced", title: "private" }]));
  await host.focus("bob");
  for (const entry of ["sessions", "settings", "selected", "call-logs"]) {
    assert.equal(host.storage.has(key("alice", entry)), false);
  }
});

test("a 401 hides the chat but preserves and retries a failed rename even after recent-cache eviction", async () => {
  const host = consoleHost();
  const chat = await host.mount("HaloAiConsole");
  const save = "PUT sessions/shared-id/snapshot";
  const pending = key("alice", "pending-session-sync");
  host.handlers[save] = () => { throw new Error("offline"); };
  chat.button("重命名").onClick({ stopPropagation() {} });
  chat.input("session-rename").onInput({ target: { value: "unsaved" } });
  chat.input("session-rename").onBlur();
  await host.tick();
  await host.focus(null);
  assert.doesNotMatch(chat.text(), /unsaved/);
  assert.equal(JSON.parse(host.storage.get(key("alice", "sessions")))[0].title, "unsaved");
  assert.equal(JSON.parse(host.storage.get(pending))["shared-id"].draft.title, "unsaved");
  host.storage.delete(key("alice", "sessions"));
  delete host.handlers[save];
  await host.focus("alice");
  assert.match(chat.text(), /unsaved/);
  const requests = host.requests.filter(({ name }) => name === save);
  assert.equal(requests.length, 2);
  assert.equal(requests[1].body.title, "unsaved");
  assert.equal(requests[1].body._expectedOwner, "key-alice");
  assert.equal(requests[1].options.headers["X-Halo-AI-Account"], "key-alice");
  assert.equal(host.storage.has(pending), false);
});

test("kept-alive routes reset independently, including the query, favorites, file input and memory", async () => {
  const host = consoleHost();
  const chat = await host.mount("HaloAiConsole");
  const settings = await host.mount("HaloAiConsoleSettings");
  chat.input("session-search").onInput({ target: { value: "alice" } });
  chat.button("收藏消息").onClick();
  const file = Promise.withResolvers();
  const picking = chat.find((n) => n.props.type === "file").onChange({ target: { files: [{
    name: "old.txt", type: "text/plain", size: 4, slice: () => ({ text: () => file.promise }),
  }] } });
  await host.focus("bob");
  file.resolve("private");
  await picking;
  assert.equal(chat.input("session-search").value, "");
  assert.doesNotMatch(chat.text(), /全部消息|alice/);
  assert.match(chat.text(), /bob-title/);
  assert.equal(chat.memory().value, "");
  assert.equal(settings.memory().value, "bob-memory");
});

test("a 401 during a normal API call resets both routes and invalidates late exports even after re-login", async () => {
  const host = consoleHost();
  const chat = await host.mount("HaloAiConsole");
  const settings = await host.mount("HaloAiConsoleSettings");
  const prior = Promise.withResolvers();
  host.handlers["GET me/export"] = () => prior.promise;
  const exporting = settings.button("导出我的数据").onClick();
  host.handlers["GET call-logs"] = () => { throw { response: { status: 401 } }; };
  await settings.button("刷新").onClick();
  assert.match(chat.text(), /登录已失效/);
  assert.match(settings.text(), /登录已失效/);
  assert.doesNotMatch(chat.text(), /alice-title/);
  assert.equal(settings.memory().value, "");
  assert.ok(settings.button("保存设置").disabled);
  delete host.handlers["GET call-logs"];
  await host.focus("alice");
  prior.resolve({ owner: "alice" });
  await exporting;
  assert.equal(host.downloads.length, 0);
  assert.equal(settings.memory().value, "alice-memory");
});

test("unmount only flushes this view's edits and can still acknowledge its own matching token", async () => {
  const host = consoleHost();
  const chat = await host.mount("HaloAiConsole");
  const pending = key("alice", "pending-session-sync");
  chat.button("重命名").onClick({ stopPropagation() {} });
  chat.input("session-rename").onInput({ target: { value: "local edit" } });
  chat.input("session-rename").onBlur();
  const edits = JSON.parse(host.storage.get(pending));
  edits.other = { owner: "key-alice", token: "another-tab", draft: { id: "other" } };
  host.storage.set(pending, JSON.stringify(edits));
  chat.unmount();
  await idle();
  assert.deepEqual(host.requests.filter((r) => r.name.startsWith("PUT ")).map((r) => r.body.title), ["local edit"]);
  assert.deepEqual(Object.keys(JSON.parse(host.storage.get(pending))), ["other"]);
});

test("a failed optimistic favorite is rolled back without leaving a draft to retry", async () => {
  const host = consoleHost();
  longConversation(host);
  host.handlers["PUT sessions/shared-id/snapshot"] = () => { throw new Error("offline"); };
  const chat = await host.mount("HaloAiConsole");
  chat.button("⭐ 取消收藏").onClick();
  await idle();
  assert.match(chat.text(), /已恢复原状态/);
  assert.ok(chat.button("⭐ 取消收藏"));
  assert.equal(host.storage.has(key("alice", "pending-session-sync")), false);
});

test("a slow settings request does not block rechecking the account or replace the new memory", async () => {
  const host = consoleHost();
  const pending = Promise.withResolvers();
  host.handlers["GET settings"] = () => pending.promise;
  const settings = await host.mount("HaloAiConsoleSettings");
  assert.ok(settings.button("保存设置").disabled);
  delete host.handlers["GET settings"];
  await host.focus("bob");
  pending.resolve({ memoryText: "alice-memory" });
  await idle();
  assert.equal(settings.memory().value, "bob-memory");
  assert.equal(JSON.parse(host.storage.get(key("bob", "settings"))).memoryText, "bob-memory");
});

test("successful log refresh cannot mask settings failure or enable overwriting with defaults", async () => {
  const host = consoleHost();
  host.handlers["GET settings"] = () => { throw { response: { status: 503 } }; };
  const settings = await host.mount("HaloAiConsoleSettings");
  await settings.button("刷新").onClick();
  assert.ok(settings.memory().disabled);
  assert.ok(settings.button("保存设置").disabled);
  assert.ok(settings.find((n) => n.props.role === "alert"));
  await settings.button("保存设置").onClick();
  assert.ok(!host.requests.some(({ name }) => name === "PUT settings"));
  delete host.handlers["GET settings"];
  await settings.button("重新加载").onClick();
  assert.equal(settings.button("保存设置").disabled, false);
  await settings.button("保存设置").onClick();
  const save = host.requests.find(({ name }) => name === "PUT settings");
  assert.equal(save.body.memoryText, "alice-memory");
  assert.equal(save.options.headers["X-Halo-AI-Account"], "key-alice");
});

for (const [name, label] of [["GET me/export", "导出我的数据"], ["DELETE me/data", "删除我的数据"]]) {
  test(name + " never downloads, notifies or clears the new account on a late response", async () => {
    const host = consoleHost();
    const pending = Promise.withResolvers();
    host.handlers[name] = () => pending.promise;
    const settings = await host.mount("HaloAiConsoleSettings");
    const action = settings.button(label).onClick();
    assert.equal(host.requests.at(-1).options.headers["X-Halo-AI-Account"], "key-alice");
    await host.focus("bob");
    host.storage.set(key("bob", "pending-session-sync"), "important");
    const before = [...host.storage].filter(([id]) => id.includes("key-bob"));
    pending.resolve({ success: true, owner: "alice", failures: [] });
    await action;
    assert.equal(host.downloads.length, 0);
    assert.equal(host.reloads, 0);
    assert.equal(host.alerts.length, 0);
    assert.deepEqual([...host.storage].filter(([id]) => id.includes("key-bob")), before);
    assert.equal(host.storage.has(key("alice", "settings")), false);
    assert.doesNotMatch(settings.text(), /导出完成|删除完成/);
  });
}

test("export distinguishes the two truncation limits from unverified records", async () => {
  const host = consoleHost();
  host.handlers["GET me/export"] = () => ({
    owner: "alice", logsTruncated: true, jobsTruncated: true, logsLimit: 10000, jobsLimit: 10000,
    partialExport: true, unverifiedResources: ["session"],
  });
  const settings = await host.mount("HaloAiConsoleSettings");
  await settings.button("导出我的数据").onClick();
  assert.match(settings.text(), /日志仅导出 10000 条.*Job 仅导出 10000 条.*未核验/);
  assert.doesNotMatch(settings.text(), /导出完成/);
  assert.match(host.downloads[0].type, /application\/json/);
  host.handlers["GET me/export"] = () => ({ owner: "bob" });
  await settings.button("导出我的数据").onClick();
  assert.equal(host.downloads.length, 1);
});

test("partial deletion keeps the recovery cache and reports failed resources and retained data", async () => {
  const host = consoleHost();
  host.handlers["DELETE me/data"] = () => ({
    success: false, partialFailure: true, sessionsDeleted: 1, auditLogsRetained: true,
    failures: [{ resource: "sessions", error: "暂时不可用" }],
  });
  const settings = await host.mount("HaloAiConsoleSettings");
  await settings.button("删除我的数据").onClick();
  assert.match(settings.text(), /未全部删除.*会话 1 条.*保留审计日志.*附件仍保留.*暂时不可用/);
  assert.ok(host.storage.has(key("alice", "settings")));
  assert.equal(host.reloads, 0);
});

for (const retained of [true, false]) {
  test("complete deletion reports the audit retention policy: " + retained, async () => {
    const host = consoleHost();
    host.handlers["DELETE me/data"] = () => ({
      success: true, failures: [], auditLogsRetained: retained, auditLogsDeleted: retained ? 0 : 3,
    });
    const settings = await host.mount("HaloAiConsoleSettings");
    await settings.button("删除我的数据").onClick();
    assert.match(host.alerts[0], retained ? /保留审计日志/ : /已删除 3 条审计日志/);
    assert.match(host.alerts[0], /附件仍保留/);
    assert.equal(host.storage.size, 0);
    assert.equal(host.reloads, 1);
  });
}
