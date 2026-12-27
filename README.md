# Halo AI Console

AI-powered chat, image generation, audit, and model management for Halo Console.

Halo AI Console 是一个由社区维护的 Halo Console 插件，基于 AI Foundation 提供聊天、图像生成、多模态输入、会话历史、上下文管理、模型策略和审计日志能力。

本项目不是 Halo 官方项目，不使用 Halo 官方 Logo 或品牌资源。

## Highlights

- AI chat workspace inside Halo Console
- AI Foundation model discovery and capability-aware default model selection
- Chat, multimodal input, and image generation through backend jobs
- Server-sent events with persisted Job recovery and fallback polling
- Persisted conversation history, favorites, tags, search, and message editing
- Context compression, session memory, and token usage estimates
- User-scoped settings plus administrator model policy and usage limits
- Audit logs for user, model, token usage, timing, IP, browser, and operating system
- Markdown rendering with local bundled sanitization assets

## Repository

The plugin source lives in [`plugin-halo-ai-console`](plugin-halo-ai-console/).

Current plugin version: `0.4.1-beta.4`.

Back up the database and export personal data before upgrading. New records use account-bound v2 keys. Unverified older sessions and personal stores are retained but require administrator verification. See [PRIVACY.md](PRIVACY.md).

## Requirements

- Halo `>= 2.25.0`
- AI Foundation `>= 1.0.1` installed and enabled
- At least one enabled language or multimodal model for chat
- At least one enabled image generation model for image mode
- Halo attachment storage configured for image upload

The plugin descriptor declares AI Foundation as the required dependency `>=1.0.1`. Startup also verifies the installed version and fails closed when the dependency is missing, invalid, or older than the documented minimum.

## Packaging

The current verification build is:

```text
halo-ai-console-0.4.1-beta.4.jar
```

The `dist/` directory keeps only immutable historical packaged jars for quick download and regression comparison. It does not contain unreleased development builds. A successful Gradle build verifies the packaged files and installation examples, then writes a matching `.jar.sha256` file beside the JAR in `build/libs/`.

## Development and verification

The repository includes a Gradle Wrapper, a locked frontend build harness, Java and frontend tests, and GitHub Actions CI. A clean checkout requires Java 21 and Node.js 22, then can be verified with:

```bash
./gradlew clean build
```

The build compiles the plugin against the Halo 2.25.0 API platform and AI Foundation 1.0.1 API, runs Java policy and permission-contract tests, runs the frontend cache/session-isolation tests, builds `ui/main.js`, and packages a JAR under `build/libs/`. Runtime compatibility remains Halo `>=2.25.0`, including the tested Halo 2.25.4 maintenance release.

AI-assisted changes still require human review. Maintainers should complete [`REVIEW-CHECKLIST.md`](REVIEW-CHECKLIST.md), including non-super-role and lifecycle smoke tests, before release or App Store submission.

For implementation details, permissions, storage behavior, third-party resources, and API notes, see [`plugin-halo-ai-console/README.md`](plugin-halo-ai-console/README.md) and [`PRIVACY.md`](PRIVACY.md).

## 中文说明

参阅[应用介绍与安装说明](https://github.com/joshuaJJM/halo-ai-console/blob/main/MARKETPLACE.md)和[审核验证记录](https://github.com/joshuaJJM/halo-ai-console/blob/main/verification/APP-REVIEW.md)。当前预发布包供隔离验证使用。

### 功能

- 在 Halo Console 中提供 AI 聊天和图像生成工作区。
- 根据 AI Foundation 的能力默认值选择语言、多模态和图像生成模型。
- 支持后台 Job、SSE 推送、停止生成、会话历史、搜索、标签、收藏、上下文摘要和消息编辑。
- 支持图片及常见文本文件输入。图片经校验和重编码后由 Halo 附件服务保存。
- 支持 Markdown、代码块、轻量 Mermaid 和有限 LaTeX 格式；渲染结果会经过本地打包的 DOMPurify 清理。
- 支持按用户权限查看自己的调用记录或全部审计记录，并在插件设置中配置模型白名单、限流、配额和保留策略。

### 安装和配置

1. 安装并启用 [AI Foundation](https://www.halo.run/store/apps/app-acslk9nu) 1.0.1 或更高版本。聊天需要语言模型，图片输入需要多模态模型，生图需要图像生成模型及可用的附件存储。
2. 升级前请备份数据库、导出个人数据并确认本地草稿已同步。生成测试包后安装 `halo-ai-console-0.4.1-beta.4.jar`，重载插件并刷新旧页面。此版使用独立的 v2 存储键，缺少归属证明的旧会话和个人库会保留但暂不显示。请先阅读[核验及回滚说明](PRIVACY.md#旧数据核验与回滚)。该版本仅用于测试。
3. 确认 Halo 控制台附件存储策略与分组可用，在插件设置中配置默认模型、允许使用的模型、并发与配额、图片大小和 Job/日志保留策略。
4. 普通角色可读取 AI Foundation 模型选项和默认模型名称、查看本人调用摘要。本人审计详情需要审计角色，全站审计及旧扩展迁移需要插件管理员权限。插件管理员指定的默认模型优先于 AI Foundation 的默认配置。无法确认可用默认项时请手动选取，带图片的对话需要支持识图的语言模型。

### 使用前须知

带图提问需要模型支持图片 URL，并且能访问经 Halo 核验的附件链接。模型明确声明仅支持内嵌图片数据时，界面会在发送和重试前提示更换模型。模型未声明输入来源时请先向服务商确认。

请给普通用户分配“使用和管理自己的 AI 对话”角色模板。切换账号或身份失效时会隐藏旧视图并清理已同步缓存，未确认的草稿按账号保留。禁用站点存储时仍可使用服务端数据，但无法保证离线恢复。摘要只改变发送给模型的上下文，保留原始消息。

从设置页可导出个人数据，日志和任务各最多 10,000 条，截断与未核验项会单独提示。删除结果分项显示，审计日志默认保留，Halo 附件需另行处理。停用会尝试中断运行中的任务，卸载不会自动清除上述数据。

### 费用

插件本身免费。使用模型可能产生由 AI Foundation 中配置的第三方服务商收取的 API 费用，费用由 Halo 站点管理员承担。停用相关模型、删除 API 配置或禁用插件即可停止新的调用。

### 隐私和数据

完整的数据类型、默认保留时间、个人数据导出/删除、附件处理、卸载行为、审计日志权限和第三方资源清单请阅读 [`PRIVACY.md`](PRIVACY.md)。

## Privacy

Halo AI Console stores conversation snapshots, personal settings, job records, image cache metadata, usage counters, and audit logs in Halo-managed ConfigMaps. When a user sends a chat, image, or file request, the relevant message content and attachment references are forwarded to the AI Foundation model selected by the user or administrator. The final third-party model provider depends on the AI Foundation configuration of the Halo installation. See [`PRIVACY.md`](PRIVACY.md) for the complete policy.

## Support

Report issues at [GitHub Issues](https://github.com/joshuaJJM/halo-ai-console/issues).

## License

GNU Affero General Public License v3.0 (`AGPL-3.0-only`). See [`LICENSE`](LICENSE).
