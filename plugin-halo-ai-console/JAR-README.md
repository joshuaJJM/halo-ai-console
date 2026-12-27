# Halo AI Console

Halo AI Console is a community-maintained Halo Console plugin backed by AI Foundation.

This JAR provides AI chat, image generation, multimodal input, persisted conversations, background jobs, SSE updates, context management, model policy, and audit logs.

Version: `0.4.1-beta.4`

Verification build for Halo `>=2.25.0` with AI Foundation `>=1.0.1`. Install and enable AI Foundation first. Assign the ordinary conversation role to each intended user. The audit and administrator roles grant additional access.

Snapshots require `_baseVersion`. Refresh old tabs after upgrading. Logs and Jobs are each capped at 10,000 entries per personal export. Deletion leaves Halo attachments in place and follows the administrator's audit retention policy.

Back up the database and export personal data before upgrading. Older conversations and personal stores without proof of ownership require administrator verification. See [PRIVACY.md](PRIVACY.md) before upgrading or rolling back.

The plugin is free. Model calls may incur API charges from third-party providers configured in AI Foundation; those charges are the responsibility of the Halo site administrator.

Data processing, retention, export, deletion, attachment handling, uninstall behavior, and permissions are described in [`PRIVACY.md`](PRIVACY.md).

The project license is [`LICENSE`](LICENSE). Bundled third-party notices are in [`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md), including the local DOMPurify license text in [`licenses/DOMPURIFY-LICENSE.txt`](licenses/DOMPURIFY-LICENSE.txt).

This project is not an official Halo project.
