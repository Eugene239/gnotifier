# Security policy

Security fixes target the current `master` branch. Use the latest reviewed image or commit; older releases are not maintained separately.

## Reporting a vulnerability

Do not post credentials, notification content, or exploitable details in a public issue. Use GitHub's **Security → Advisories → Report a vulnerability** on this repository when private vulnerability reporting is enabled. If that option is unavailable, open a minimal issue requesting a private reporting channel, without technical details or secrets. A maintainer must enable private reporting in repository settings; this file does not enable it automatically.

## Deployment model

- Use HTTPS and a long, randomly generated `NOTIFY_BEARER_TOKEN`. The token grants access to notifications, delivery status and the topic directory for one configured chat. Rotate exposed tokens and bot credentials immediately.
- Authenticated routes share one service-wide rate limit. Forwarded IP headers are not trusted for granting extra capacity. Add connection/time/rate limits at your reverse proxy to protect against unauthenticated connection floods as well.
- Limit automatic topic creation or disable it for externally shared credentials. There are no separate tenant identities or per-user permissions.
- Mount persistent writable storage at `/app/data`, run a single instance, and restrict access to the volume and backups. Pending outbox records contain notification text; terminal records clear it. Records retain idempotency metadata for 24 hours. Topic names and chat IDs remain in the catalog.
- Environment files, runtime state, private keys and tokens must never be committed. Application logs intentionally omit notification bodies, raw Telegram responses, credentials and exception text. Restrict log access anyway.
- Telegram operations and local disk writes cannot form a distributed transaction. The outbox provides bounded retries and client-request deduplication, not exactly-once delivery in Telegram.

## Maintainer checklist

Enable private vulnerability reporting and require the `Check / test` PR check (use the actual check name shown in GitHub) in branch protection. Workflows gate image publication on checks, but do not modify repository settings. Review dependency-update PRs, keep GitHub Actions pinned to commit SHAs and container images pinned to digests, and do not bypass checks when issuing a release.
