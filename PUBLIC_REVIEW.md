# Public repository review — 2026-12-10

Scope: source, tracked repository files/history, Docker packaging, workflows, documentation, and named-topic changes. This is a code review, not a penetration test or a dependency vulnerability scan.

The project is a small understandable single-chat relay. Required secrets come from environment variables, `/notify` and `/threads` require authentication, the runtime container uses a non-root user, and the health endpoint does not expose credentials. Suitable as a personal/trusted-client service behind a reverse proxy, with the limitations below. It needs additional work before being presented as a general-purpose production notification service.

## High priority

- **Request body limit can be bypassed without Content-Length** — `Application.kt`, `/notify`: JSON/form bodies are fully read before the message length is checked; unknown JSON fields or large form fields are not covered by that check. Plain text is also buffered before checking. An authenticated caller can consume memory (the container heap is only 128 MB). Use a streaming byte limit for all content types, including chunked requests, and add adversarial HTTP tests. Until then enforce body size at the reverse proxy. The advertised 8192 limit is not a reliable whole-body limit.
- **No durable delivery/idempotency** — `TelegramNotifier.kt`: a successful Telegram send followed by a lost HTTP response can be duplicated when the client retries. Telegram 429/transient failures are returned as errors without retry scheduling. Use an outbox plus idempotency keys if guaranteed or automatically retried delivery is required; otherwise document the synchronous best-effort contract.
- **Topic creation is a privileged operation** — any bearer-token holder can create arbitrary named topics. There is no per-client quota/rate limit, expiry, or catalog-size limit. Suitable only for trusted clients; add quotas or explicitly configurable automatic creation before offering it to untrusted callers.

## Medium priority

- **No license** — there is no LICENSE file. A public GitHub repository alone does not grant users a clear right to reuse/distribute the code. The owner should choose a license (for example MIT or Apache-2.0); this change deliberately does not choose legal terms on the owner's behalf.
- **Silent message truncation** — `TelegramNotifier.kt`: input over 4096 UTF-16 code units is truncated while the API returns success. This can drop useful notification details and split a surrogate pair. Prefer validated limits or Unicode-safe splitting into multiple messages, and test emoji boundaries.
- **Persistence requires operational care** — named topics need a persistent writable volume and a single replica. Creation in Telegram and saving locally cannot be atomic; ambiguous network failures/process death can leave orphan topics. Manual Telegram topic renames/deletions are not synchronized. These constraints are now documented.
- **Publishing does not depend on checks** — `publish.yml` builds and publishes on master independently of the new Check workflow. Enable required PR checks/branch protection and ideally gate publication on successful tests. Actions and base images use mutable version tags; pin digests/commit SHAs and configure dependency updates for stronger supply-chain control.
- **No security/contribution process** — add SECURITY.md with private vulnerability reporting instructions, CONTRIBUTING.md, release tags/changelog, and a reproducible public image quick start. Do not publish a contact address without the owner's approval.

## Improvements included with named topics

- Persistent, chat-bound topic directory loaded before serving, atomic file replacement, startup validation and concurrent-create protection within one process.
- Name-based JSON/form API, backward compatibility for known numeric IDs, live directory endpoint, and Docker volume instructions.
- Notification bodies and raw Telegram responses removed from application sending logs. Transport exception messages/URLs (which may contain bot tokens) are no longer logged by the Telegram client wrapper.
- Explicit Telegram request/connect/socket timeouts, cancellation propagation, client shutdown, and structured Telegram response parsing instead of substring matching. Telegram HTTP 400 responses now map correctly to the documented HTTP 400.
- Automated regression tests and a read-only PR check workflow. Executable Gradle wrapper; environment files and runtime catalog excluded from Git.

## Secret exposure review

No committed credential file was found in the tracked tree, and a targeted scan of repository history did not find typical Telegram token or GitHub token signatures. This is not proof that every historical secret format is absent; deployment secrets and external logs were not inspected. Prior code logged full messages and HTTP-client exception stack traces; operators should assess retention of any sensitive notifications in existing logs.
