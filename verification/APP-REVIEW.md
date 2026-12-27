# Halo AI Console 审核复核记录

本记录对应 `0.4.1-beta.4` 及前序验证包。适用范围为 Halo `>=2.25.0`、AI Foundation `>=1.0.1`。维护者须在正式提审前按[人工复核清单](../REVIEW-CHECKLIST.md)签署实际结果。项目包含 AI 辅助实现，本页仅记录代码改动和可重复的测试。

## 对照上一次审核意见

| 指南条款及复核项 | 本次处理 | 证据和复核重点 |
| --- | --- | --- |
| 4.3.1 普通角色操作返回 403 | 分开列表和单条读取权限，精确匹配上传、聊天、生图三个 POST 路径。插件管理员和审计角色分别授权。 | [权限模板](../plugin-halo-ai-console/extensions/roleTemplates.yaml)与 [Halo 权限验证程序](HaloPermissions.java)。普通账号应能聊天，拒绝全站日志和迁移。 |
| 1.2、4.3.2 同一浏览器切换账号 | 身份核验后才读取当前账号缓存。切换时清空已同步视图，隔离草稿，丢弃原账号迟到的请求结果。服务端独立核验账号和每条记录的归属。 | [组件测试](../plugin-halo-ai-console/ui/test/account-views.test.cjs)和 [个人数据测试](../src/test/java/io/github/joshuajj/haloaiconsole/api/PersonalDataTest.java)。用同一浏览器复测切换、重新登录及禁用本地存储。 |
| 4.3.1、4.3.3 调用审计、配额及辅助文本 | 模型调用和日志由服务端处理。标题、摘要也检查白名单和用量。待结算记录防止重试期间重复消费余额，损坏的用量数据会阻止调用。 | [存储回归测试](../src/test/java/io/github/joshuajj/haloaiconsole/api/StorageRegressionTest.java)。核对被拒绝、取消、故障恢复和跨日请求。 |
| 4.3.2 压缩导致历史消息丢失 | 摘要更新会话记忆。原消息、收藏和推理记录保留。 | [前端测试](../plugin-halo-ai-console/ui/test/account-views.test.cjs)。压缩前后分别导出，核对原消息。 |
| 4.3.3、5.1 后台凭据和模型调用 | 通过 AI Foundation Java SDK 执行，Console 只读模型选项和默认名称。服务端核验附件归属，后台任务不保存或重放浏览器凭据。 | [SDK 调用](../plugin-halo-ai-console/src/main/java/io/github/joshuajj/haloaiconsole/service/AiFoundationModelInvoker.java)和 [附件入库](../plugin-halo-ai-console/src/main/java/io/github/joshuajj/haloaiconsole/api/ConsoleAttachmentStore.java)。检查实际模型、费用、附件公开范围。 |
| 4.3.4 插件停用及任务释放 | 管理心跳、恢复、超时、取消与 SSE 订阅。停用中断本实例任务并保存进度。 | [任务终态测试](../src/test/java/io/github/joshuajj/haloaiconsole/api/JobCompletionRegressionTest.java)。生成中分别停用和重启，复查预留、终态和审计。 |
| 4.3.5、4.6 可维护性和人工审查 | 拆分账号、存储、计费、附件、模型选择及前端状态逻辑。加入依赖锁、CI 和版本核对。 | 按[维护者清单](../REVIEW-CHECKLIST.md)记录人工测试环境、结果、日期和复核人。大文件仍需后续分步整理。 |
| 2.2 说明及旧版下载链接 | [应用介绍](../MARKETPLACE.md)写明安装、权限、计费、个人数据和迁移条件。构建核对文档中的安装包名称。 | 每次上传前核对应用市场实际展示的介绍、版本、隐私链接及下载文件，移除过时的安装示例。 |

## 如何复验

1. 在干净检出中使用 Java 21、Node.js 22 运行 `./gradlew clean build`，Windows 使用 `gradlew.bat clean build`。对照包内的 `plugin.yaml`、许可、第三方声明、隐私说明、前端入口和构建生成的 SHA-256 文件。
2. [CI](../.github/workflows/ci.yml) 校验两份官方 Halo JAR 的校验值，在各自的类路径中用 Halo 自身的 `RequestInfoFactory` 和 `RbacRequestEvaluation` 验证 27 条路由、默认模型只读权限及原生上传限制。
3. 准备隔离站点、合成账号和测试附件。新装后检查插件默认关闭。分别授予普通、审计、管理员角色并保留无权限对照账号。使用应用市场拟提交的同一包，测试普通用户完整流程。
4. 另建有备份的旧版测试站点，验证升级、跳过未核验历史记录、管理员核验、导出与删除。删除后立刻刷新和再次导出，确认不会恢复已删除的会话。不要在生产环境试删。
5. 将第二个模型设为默认，复查界面实际选项和服务端日志。限制白名单，复查被排除的模型无法执行。禁用服务、断开流和停用插件，检查终态及计费预留。

## 隔离环境实测

2026-12-27，使用独立 H2 数据库、合成账号和 AI Foundation 1.0.1 验证。本机模拟端返回固定响应，未向外部服务商发送真实内容。

### 0.4.1-beta.4

- 会话保存和任务创建复用同一套附件检查。额外的 `type` 字段、不合法的大小和空附件应被拒绝，并且不得把文件内容写入错误提示。
- 使用含图片 URL 的上下文选择仅支持内嵌数据的模型，应提示更换模型，保留输入，不提交请求。重试时先检查旧会话采用的模型，保留原有消息。

### 0.4.1-beta.3

- [源码提交 508f7f1](https://github.com/joshuaJJM/halo-ai-console/commit/508f7f1216733a2a9f404639d1b5a30aa5bce5d8) 的干净工作树构建通过。85 项 Java 和 39 项前端测试均通过，无跳过项。[GitHub Actions](https://github.com/joshuaJJM/halo-ai-console/actions/runs/52115334528) 的打包检查和两个 Halo 版本的权限验证均通过。
- 文件 `halo-ai-console-0.4.1-beta.3.jar`，SHA-256 为 `dcc5e7aad296a88e0249a21b86acc975eb2a91454640d8605cfea25e1d303241`。请以校验值确认复测使用的是同一文件。
- Halo 2.25.0 最低环境新装的 109 项运行时断言通过。覆盖五类身份、插件启停、Halo 重启、会话与设置、附件上传与保留、导出删除、空模型失败、SSE 重连、终态与审计、配额释放。该环境没有配置可成功调用的模型。
- Halo 2.25.4 全新安装的 71 项检查和从 0.3.5 直接升级的 22 项检查通过。两轮删除后立即读取均为空。普通账号读取默认模型名称返回 200，写入返回 403。将实际模型列表和默认设置交给 JAR 中的选择逻辑，验证了语言、带图、生图与白名单匹配。
- 本机模拟服务验证流式聊天、内嵌图片输入、Base64 生图、取消和缺失模型的终态。仅声明支持内嵌数据的模型拒绝了附件 URL。控制台上传成功并不表示模型能够读取链接，需选用支持图片 URL 的适配器。其他账号引用附件返回 403。

- 另测非标准客户端提交错误结构。会话 `messages[].files[]` 使用 `mediaType`，额外传入 `type` 时该版返回 HTTP 500。原会话、版本、审计和用量均未改变，模型未被调用。删除多余字段后提交成功。

### 先前测试包

- `beta.1` 发现合法图片上传返回 502。修复控制台存储策略、归属及响应转换后在 `beta.2` 复测，合法 PNG 上传成功，伪图返回 400。
- `beta.2` 完成 60 项新装检查和 21 项从 0.3.5 升级的检查。普通角色实测流式聊天、图片输入、Base64 生图、取消、错误和生成中停用。重启后保留会话与设置，其他账号无法读取目标任务。
- 额外测试发现 `beta.2` 在 Halo 异步回收期间可能短暂返回已删除会话，且模型列表顺序与默认模型不一致。针对这两项问题准备了 `beta.3`。前两个测试包均未发布。

## 人工复核仍需覆盖

同一真实浏览器多账号及多标签页、长会话与异常断网、实际使用的模型供应商和费用、外部对象存储、数据导出与删除、停用和回滚。请使用[应用审核规范](https://docs.halo.run/developer-guide/app-store/app-review-guidelines)核对最终版，保留测试结论，避免把自动化记录当成人工验收。
