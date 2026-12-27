# Halo AI Console

AI-powered chat, image generation, audit, and model management for Halo Console.

Halo AI Console is a community-maintained Halo Console plugin backed by AI Foundation. It adds a modern AI workspace to the Halo admin console, including streaming chat, image generation, multimodal input, persisted conversation history, context management, model policy, and audit logs.

This project is not an official Halo project and does not use the official Halo logo or branding assets.

## Features

- Requires AI Foundation `>= 1.0.1`. The plugin descriptor declares this dependency directly, and a startup compatibility verifier independently enforces the same minimum before the plugin can start.
- Adds a `Halo AI` console route and a settings / call-log route.
- Uses the AI Foundation Java SDK for chat, multimodal input, summaries, and image generation. The Console API provides read-only discovery of enabled models and default model names.
- Model selection respects explicit choices, plugin defaults and AI Foundation defaults, in that order. AI Foundation 1.0.1 has a shared language slot for chat and image input. A photo requires a model that accepts images. If no usable default can be verified, select an enabled, permitted model manually.
- Administrators can configure global model policy in the Halo plugin settings: keep capability defaults, specify model names, and restrict the list of models users may select. The backend also rejects chat/image jobs that use a model outside the allow-list.
- Chat and image jobs are now pushed back to the browser through the plugin job SSE endpoint, with throttled running-state persistence to avoid excessive Kubernetes API writes during long streaming replies.
- Editing a user message supports saving only or saving and regenerating the following assistant response.
- Stores each conversation snapshot in its own Halo ConfigMap and keeps per-user settings, jobs, call logs, and image cache records in user-scoped plugin storage. Browser localStorage is only a fallback cache.
- Supports session rename, delete, global session/message/tag/favorite search, conversation-level tags, favorites, message editing, stop generation, retry, Markdown/plain-text copy, export, drag-and-drop upload, simple text-file ingestion, token estimates, conversation summaries, and context compression.
- Uploads sanitized PNGs through Halo's attachment service. User uploads and background generations use the site Console policy, group and verified account. The response includes the attachment name, media type, size, display name and permalink.
- Context compression preserves the original conversation. Manual summaries update session memory. Model calls use a bounded selection of messages.
- Migration from legacy extension objects is blocked on runtimes without a supported export path. Existing objects are not deleted. This is separate from the historical ConfigMap verification procedure.
- Renders Markdown, code blocks, lightweight Mermaid flowcharts, and common LaTeX fragments with local bundled assets. Rendered HTML is sanitized before insertion with bundled official DOMPurify `3.4.15` and falls back to a strict allow-list sanitizer before the script finishes loading; no external MathJax, highlight.js, or DOMPurify CDN is used.
- Backend jobs enforce model, context, output and image limits. Per-account daily ConfigMaps track concurrent reservations, request times and token usage. Unsettled charges keep their token cost until the counter is updated. Corrupt usage data pauses model calls. Requests over quota return 429.
- The optional `X-Halo-AI-Account` request header must match the authenticated account when provided. A mismatch returns 409. On an identity change the UI clears synced caches and retains pending drafts in their original namespace. Chat generation has a five-minute limit. Image generation and attachment submission share a four-minute limit. SSE connections recheck stored state every ten seconds.
- Personal exports distinguish `jobsTruncated`, `logsTruncated` and `unverifiedResources`. Deletion responses include per-step counts, `auditLogsRetained` and `attachmentsRetained`. Session markers remain for at least 30 days and longer when legacy copies cannot be ruled out.
- Session attachments in `messages[].files[]` use `name`, `mediaType`, `size`, `attachmentName`, `url` or `data`. Do not copy the request part's `type` into a session attachment. Malformed attachment structures return 400. The composer and retry action check whether a model accepts uploaded image URLs when the provider declares input sources.

## Source build and review

The repository root contains the Gradle Wrapper, dependency lock, frontend package lock, Java/frontend tests, and CI workflow. With Java 21 and Node.js 22, run `./gradlew clean build` from the repository root. The browser entry is assembled from the owner-cache and asynchronous session-target modules before it is packaged as `ui/main.js`.

Policy logic for model request envelopes, quotas, Job lifecycle, and persisted-owner checks is separated from the HTTP endpoint and covered by unit tests. Automated checks do not replace human review; release reviewers should complete the repository `REVIEW-CHECKLIST.md`, especially its ordinary-user, cross-user, and plugin-lifecycle scenarios.

## Permissions

The plugin installs these role templates:

- `Halo AI`: can open and use the AI chat UI, manage its own sessions/messages/favorites, upload images through the plugin proxy, view its own call logs, and save personal rendering/context settings.
- `View own AI audit logs`: can view the audit-log view for the current user.
- `Manage Halo AI Console`: can read all users' logs, run legacy migration, and access admin-only console endpoints. All-log and migration endpoints also perform backend permission checks in addition to Halo RBAC.
- Global plugin settings are exposed through Halo's plugin settings page via `settingName` / `configMapName` and should be managed by users who already have Halo plugin management permission.
- `GET /me/export` exports the current user's sessions, personal settings, logs, jobs, and attachment references as JSON. The UI states that logs and jobs are each capped at 10,000 records. `DELETE /me/data` returns per-resource `steps`, `failures`, `success`, and `partialFailure` fields so callers can distinguish a complete deletion from a partial deletion; audit-log deletion follows the administrator policy `allowUserAuditLogDeletion`, and Halo attachments are not deleted by the plugin.

## Privacy and Data Processing

- Conversation snapshots, message content, user settings, job records, image cache metadata, usage counters, and audit logs are stored in Halo-managed ConfigMaps.
- Chat, image, and file inputs are forwarded to AI Foundation and then to the model provider configured by the Halo administrator. The plugin itself does not hard-code provider credentials.
- Uploaded images pass through the plugin backend proxy and are then stored by the configured Halo attachment storage.
- Image-cache ConfigMap entries are cleaned using the administrator-configured `imageCacheRetentionDays` value, defaulting to 30 days. This removes plugin cache entries only; it does not delete the corresponding Halo attachments.
- Audit logs may contain user identifiers, model names, token estimates, timestamps, request duration, IP address, browser, operating system, operation status, and error messages.
- The plugin does not include telemetry, analytics SDKs, external CDN scripts, or hard-coded third-party API keys.
- Administrators should review the enabled AI Foundation providers, retention settings, and attachment storage policy before granting the plugin roles to other users.

## APIs Used

- AI Foundation model discovery: `/apis/console.api.aifoundation.halo.run/v1alpha1/model-options?enabled=true`
- AI Foundation default model names (read-only): `GET /apis/console.api.aifoundation.halo.run/v1alpha1/default-model-slots`
- Model invocation: AI Foundation Java SDK through `ExtensionGetter`, `AiModelService`, `LanguageModel`, and `ImageGenerationModel`; no Console `test-*` endpoint is used.
- Plugin text-generation bridge for titles and summaries: `/apis/console.api.halo-ai-console.halo.run/v1alpha1/models/{model}/generate-text`
- Plugin attachment upload proxy: `/apis/console.api.halo-ai-console.halo.run/v1alpha1/attachments/upload`
- Plugin global model/settings policy: `/apis/console.api.halo-ai-console.halo.run/v1alpha1/global-settings`
- Bundled DOMPurify asset: `/apis/console.api.halo-ai-console.halo.run/v1alpha1/assets/dompurify.min.js`
- Legacy storage migration: `/apis/console.api.halo-ai-console.halo.run/v1alpha1/migration/legacy/status` and `/migration/legacy`
- Personal data export/deletion: `/apis/console.api.halo-ai-console.halo.run/v1alpha1/me/export` and `/me/data`
- Plugin storage: `/apis/console.api.halo-ai-console.halo.run/v1alpha1/*`

## Notes

- Chat and image requests use backend job endpoints. The backend owns the AI Foundation stream and writes partial/final assistant output back into the session store, so closing the browser does not lose the model response.
- `POST /jobs/{name}/cancel` cancels the running backend subscription when the user clicks stop.
- The upload proxy prevents oversized images on the normal plugin path. Users who independently have direct Halo attachment upload permission may still call Halo's attachment API outside this plugin; enforce a Halo-level upload limit too if that must be impossible.
- Job state and call logs are written to separate ConfigMaps. Only verified legacy records are eligible for access. Job settlement retries use a stable log ID and a per-day receipt to avoid duplicate charges.
- Prompt token usage is estimated on the backend from the actual request messages sent to AI Foundation. The frontend estimate is only for display.
- Daily token usage is maintained in per-user/per-day usage records, so quota checks do not depend on the visible call-log page size.
- Per-minute request windows, running-job reservations, and daily token usage are persisted in Halo ConfigMaps and updated with optimistic-lock retries, so limits also apply across multiple Halo instances.
- Each plugin instance writes a heartbeat. On startup, jobs left in `running` or `pending` by an inactive instance are marked as `interrupted` with a retry hint and their persisted reservations are released. Completed, errored, cancelled, and interrupted jobs/logs are periodically cleaned according to the plugin global settings.
- Background jobs resolve AI Foundation's enabled `AiModelService` extension and continue independently of the browser session. User cookies are not retained or replayed for model calls.

## Build Artifact

Current plugin version: `0.4.1-beta.4`.

Next packaged jar: `halo-ai-console-0.4.1-beta.4.jar`.

Historical packaged jars are committed under the repository `dist/` directory for quick download and regression comparison.

## 中文说明

Halo AI Console 是社区维护的 Halo Console 插件。用户选择“默认”时优先使用插件管理员指定的模型，未指定时读取 AI Foundation 的语言或图像生成默认配置。AI Foundation 1.0.1 没有单独的多模态默认项，带图输入需要支持图片的语言模型。无法确认可用默认项时请手动选择模型。

升级到 `0.4.1-beta.4` 前请备份数据库并完成个人导出，重载插件后刷新所有旧页面。会话快照仍要求 `_baseVersion`。新数据使用独立 v2 键，旧数据需按[隐私说明](../PRIVACY.md#旧数据核验与回滚)核验。普通用户调用摘要使用 `GET /call-logs`，审计详情和全站日志需要相应角色。该预发布版本仅用于测试，不能替换已发布制品。

插件本身免费。使用模型可能产生由 AI Foundation 中配置的第三方服务商收取的 API 费用，费用由 Halo 站点管理员承担。停用相关模型、删除 API 配置或禁用插件即可停止新的调用。

聊天历史、后台任务、调用日志、图片缓存和个人设置使用 Halo ConfigMap 存储。设置页提供“导出我的数据”和“删除我的数据”：删除会话、后台任务、图片缓存、用量记录和个人设置；审计日志是否删除由管理员策略决定，Halo 附件仍需在附件管理中单独删除。完整说明见仓库根目录的 [`PRIVACY.md`](../PRIVACY.md)。

### AI Foundation 模型调用

从 `0.3.0` 开始，聊天、多模态、摘要和图像生成均通过 AI Foundation Java SDK 的 `AiModelService` 调用，不再依赖 Console `test-*` 接口，也不再由后台 Job 保存或重放用户 Cookie。模型列表仍通过 AI Foundation 的只读 `model-options` Console API 获取。

### 本地打包资源和许可证

- `assets/dompurify.min.js`：DOMPurify `3.4.15`，上游许可证为 Apache License 2.0 或 Mozilla Public License 2.0，详见 [DOMPurify LICENSE](https://github.com/cure53/DOMPurify/blob/3.4.15/LICENSE)。
- JAR 内同时包含根目录 `LICENSE`、`THIRD-PARTY-NOTICES.md` 和 `licenses/DOMPURIFY-LICENSE.txt`，便于离线查看许可证和归属信息。
- Markdown：优先使用 Halo Console 已提供的 `RichTextEditor.defaultMarkdownParser`；没有该运行时能力时使用插件内置的最小 Markdown 解析器。插件没有打包 `marked` 或 `markdown-it`。
- Mermaid：没有打包 Mermaid 官方库；`main.js` 中的是只支持常见流程图箭头语法的轻量兼容渲染器，属于本项目代码。
- 代码高亮：`assets/highlight-lite.js` 和 `highlight-lite.css` 是本项目的轻量高亮实现，不是 `highlight.js` 的再分发版本，也没有引入 highlight.js 的许可证义务。
- LaTeX：没有打包 MathJax。当前仅使用本项目的有限格式处理逻辑，不能视为完整 TeX/LaTeX 引擎；不保证复杂宏包、环境或公式都能渲染。
- 图标：使用 Halo Console 运行时提供的图标组件；没有额外打包图标库。
- Java 依赖：使用 Halo 和 AI Foundation 运行时提供的 API/依赖，不在插件中重复打包；具体许可证由对应运行时项目负责。
- 本插件自身许可证：GNU Affero General Public License v3.0（`AGPL-3.0-only`），见 [`LICENSE`](../LICENSE)。

## Support

Report issues at [GitHub Issues](https://github.com/joshuaJJM/halo-ai-console/issues).

## Requirements

- Halo `>= 2.25.0`
- AI Foundation `>= 1.0.1` installed and enabled; the startup verifier enforces this minimum in addition to the descriptor requirement
- At least one enabled language / multimodal model for chat
- At least one enabled image generation model for image mode
- Halo attachment storage configured for image upload
