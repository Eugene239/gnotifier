# Changelog

## Unreleased

- Send JSON or form notifications using a topic name. Resolve known names, create unknown topics under configurable limits, and reload persistent IDs on startup.
- Persist notifications before Telegram delivery. Retry transient errors and rate limits, resume queued deliveries after restart, and deduplicate client retries using `Idempotency-Key`.
- Expose authenticated delivery status, bound request bytes across all body formats, rate-limit authenticated traffic and reject oversized messages instead of truncating them.
- Validate chat-bound persistent state and enforce one outbox owner. Remove sensitive payloads from logs and completed outbox records.
- Add regression tests, a publication check gate, pinned build inputs, dependency updates, MIT licensing and contribution/security documentation.
