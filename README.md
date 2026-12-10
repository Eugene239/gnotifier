# GNotifier

A small self-hosted HTTP relay that sends notifications to one Telegram chat. Clients can send a topic name instead of looking up Telegram IDs. The service creates unknown topics, saves their IDs, and loads the catalog into memory on startup.

Built with Kotlin, Ktor and JDK 21. Licensed under [MIT](LICENSE).

## Quick start

Create a Telegram bot using [BotFather](https://t.me/BotFather), add it to your chat, and give it permission to send messages. For named topics in a group, enable **Topics** in a **supergroup** and grant the bot administrator rights with **Manage Topics** (`can_manage_topics`). Ordinary channels and non-forum groups cannot host forum topics. See [Telegram's topic API](https://core.telegram.org/bots/api#createforumtopic).

Build from source (JDK 21 is required):

```bash
./gradlew test buildFatJar
docker build -t gnotifier:local .
```

Supply the three required secrets in your shell or deployment settings. Use a long randomly generated bearer token. `.env.example` documents available options; the service does not load `.env` files automatically.

```bash
docker run --rm --name gnotifier -p 127.0.0.1:8080:8080 \
  -e TELEGRAM_BOT_TOKEN \
  -e TELEGRAM_CHAT_ID \
  -e NOTIFY_BEARER_TOKEN \
  -v gnotifier-data:/app/data \
  gnotifier:local
```

The image runs as UID **10001**. Named Docker volumes inherit the image directory's ownership; bind mounts must be made writable by UID 10001. Put an HTTPS reverse proxy in front of the service for remote clients.

The publish workflow produces `ghcr.io/eugene239/gnotifier:master`, `sha-<short>` and version tags such as `1.1.0` for `v1.1.0` releases. Replace `gnotifier:local` with a published tag or immutable digest when deploying a registry image. Package visibility is managed separately in GitHub: private images require registry login with `read:packages`; make the package public for anonymous pulls.

## Send a notification

`POST /notify` requires `Authorization: Bearer <NOTIFY_BEARER_TOKEN>`.

```http
POST /notify
Authorization: Bearer <NOTIFY_BEARER_TOKEN>
Content-Type: application/json; charset=utf-8
Idempotency-Key: deployment-42

{"message":"Deployment finished","topic":"Deployments"}
```

`topic` is optional. Omit it to send to the main chat. Names are case-sensitive, contain 1–128 Unicode code points, and cannot be blank or have surrounding whitespace. A configured/imported ID can still be used as `threadId`; do not combine it with `topic`.

Supported bodies:

| Content-Type | Body |
|---|---|
| `application/json` | `{"message":"Hello","topic":"Deployments"}`; unknown JSON fields are ignored |
| `application/x-www-form-urlencoded` | `message=Hello&topic=Deployments`; URL-encode field values; legacy `threadId` is supported |
| `text/plain` | The entire UTF-8 body is the message; sends to the main chat |

The **entire encoded request body** is limited to **8192 bytes**, even without `Content-Length`. This includes JSON syntax and URL-encoding overhead. Invalid UTF-8 is rejected. Messages must contain 1–4096 Unicode code points and are never silently truncated; the byte limit can be reached before the character limit for non-ASCII text. No Telegram parse mode is enabled.

### Delivery and idempotency

The relay saves a bounded outbox record **before** sending to Telegram. Normal successful requests return `204`. A transient failure (network failure, Telegram 429 or 5xx), or an occupied sender, returns `202` with a delivery status. A background worker retries pending records after restart, respecting Telegram `retry_after` and exponential backoff. Rate-limit cooldown is persisted. Up to eight attempts are made before the record becomes `FAILED`. Telegram content errors become `REJECTED`; permanent upstream errors become `FAILED` without automatic retries.

Provide an **`Idempotency-Key`** of 1–128 ASCII letters, digits, dots, underscores or hyphens. Reusing the key with the same logical payload returns the existing status without creating another delivery. Reusing it with a different payload returns `409`. Omitted keys are generated automatically: the response's `Delivery-ID` header identifies the delivery, and `Location` points to `/deliveries/<id>`. To safely retry a request whose response may be lost, always supply your own stable key.

Terminal keys are retained for **24 hours**, then removed on subsequent submissions; reusing an expired key can send again. Pending records are never evicted to make room. The default capacity is 1000 pending and retained terminal records combined; new submissions fail with `503` when full. Completed/rejected/failed records clear notification text. Pending records contain notification text: protect the volume and its backups.

This is **at-least-once processing with bounded retries**, not exactly-once Telegram delivery. If Telegram accepts a message but its response is lost, or the process stops before saving the successful result, a retry can duplicate it. Telegram offers no idempotency key for `sendMessage`. Network ambiguity is handled by retrying, so clients must accept this possibility. A terminal failure can also reflect an ambiguous final attempt. Delivery order is not guaranteed. The startup message `Gnotifier Started` is best effort and is outside the durable outbox.

| HTTP status | Meaning |
|---|---|
| `204` | Telegram delivery recorded as sent; also returned for a completed duplicate key |
| `202` | Accepted into the persistent outbox; pending delivery/retry, not yet confirmed sent |
| `400` | Invalid body, message, topic, ID or key; or Telegram rejected message content |
| `401` | Missing or invalid bearer token |
| `403` | Unknown topic while automatic creation is disabled |
| `409` | Idempotency key already used with a different payload |
| `413` | Encoded request body exceeds 8192 bytes |
| `415` | Unsupported Content-Type |
| `429` | Authenticated request limit or topic-creation limit reached; `Retry-After: 60` |
| `502` | Topic creation failed, or delivery permanently failed/exhausted its attempts |
| `503` | Persistent storage unavailable or outbox full; no successful delivery confirmation |

For `202`, poll the authenticated delivery endpoint. Do not resubmit with a new key merely because delivery is pending. For `503`/network errors, retry using the **same key**. Outbox capacity is checked before creating a topic. A storage failure after topic creation may still leave that topic without a notification.

`GET /deliveries/<id>` requires the same bearer token and returns:

```json
{"id":"deployment-42","state":"SENT","attempts":1}
```

States are `PENDING`, `SENT`, `REJECTED` or `FAILED`. Unknown IDs return `404`; invalid IDs return `400`. Status never contains notification text.

## Topic catalog and persistent storage

`GET /threads` requires the bearer token and returns both imported and automatically created entries:

```json
[{"threadId":123,"name":"Deployments"}]
```

Telegram's Bot API cannot enumerate all existing topics. Import previously created topics once with `TELEGRAM_THREADS_JSON`. Otherwise an unknown name creates a new topic even if a manually created Telegram topic already has that name.

The service loads the chat-bound catalog into memory before accepting requests. It atomically saves new IDs before admitting notifications, and serializes creation within the process. Conflicting imports, a different chat ID, corrupt state or unwritable storage fail startup instead of silently resetting data.

**Mount the entire `/app/data` directory** in Docker/Coolify. It contains `threads.json` and the `outbox/` directory. Atomic replacement requires a directory mount rather than mounting one file. Keep state across container recreation and redeploys, back it up, and restrict access. Local runs default to `data/threads.json`, with `data/outbox/` alongside it. `TELEGRAM_THREADS_FILE` changes the catalog path; the outbox is always stored in its parent directory. Do not share that directory between chats.

Run **one instance** per state directory/chat. An exclusive outbox lock prevents two local processes from using the same directory; this is not a distributed database or a guarantee for network filesystems. Multiple hosts with separate volumes can still create duplicates. Restore the volume to retain both topic mappings and idempotency history.

Topic names are stable local aliases. Telegram renames/deletions are not synchronized. A deleted/closed topic produces a delivery error; there is no fallback to the main chat or automatic replacement topic. To repair mappings, stop the service, back up and edit the catalog, adjust conflicting seed entries, and restart.

Telegram creation and local persistence cannot be transactional. A crash or lost response after Telegram creates a topic but before its ID is saved may leave an orphan/duplicate on retry. A live process retains a newly created ID after a saving failure and retries saving that ID without creating another topic. A missing volume initializes empty state, so accidental volume loss can duplicate topics.

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `TELEGRAM_BOT_TOKEN` | required | BotFather token |
| `TELEGRAM_CHAT_ID` | required | Target chat/channel ID or supported username |
| `NOTIFY_BEARER_TOKEN` | required | Shared API secret; keep it long and random |
| `PORT` | `8080` | HTTP listening port |
| `TELEGRAM_THREADS_FILE` | `data/threads.json` locally, `/app/data/threads.json` in Docker | Persistent catalog path; outbox is alongside it |
| `TELEGRAM_THREADS_JSON` | empty | Optional existing topic import: `[{"threadId":123,"name":"Deployments"}]` |
| `TELEGRAM_AUTO_CREATE_TOPICS` | `true` | Set `false` to allow only known topics |
| `TELEGRAM_MAX_TOPICS` | `100` | Maximum catalog size for automatic creation; existing imported topics still work |
| `TELEGRAM_TOPIC_CREATIONS_PER_MINUTE` | `5` | Maximum creation attempts per rolling minute; failed attempts count |
| `NOTIFY_REQUESTS_PER_MINUTE` | `60` | Shared rolling-minute limit for all authenticated endpoints |
| `NOTIFY_MAX_DELIVERIES` | `1000` | Maximum pending and retained terminal outbox records combined |

Numeric quota settings must be 1–100000. Request and creation minute windows reset on process restart; total topic quota and outbox records persist. Every bearer holder shares these limits and may send messages/create topics; this is not a multi-tenant authorization system. Apply additional connection and rate limits at the reverse proxy.

## Health, logs and deployment

`GET /health` is unauthenticated and returns `200`:

```json
{"status":"ok","uptimeMs":12345,"version":"2026121012-a1b2c3d"}
```

This is process liveness, not a Telegram reachability or delivery guarantee. `version` contains the UTC build timestamp and short commit SHA. Logs go to stdout and omit notification content, raw Telegram responses, credentials and exception messages.

For Coolify, deploy a Docker image, supply the three required environment variables, mount persistent storage at `/app/data` (writable by UID 10001), and configure `/health` as the health-check path. Use registry credentials for private GHCR images and point your HTTPS reverse proxy at port 8080. Never delete the persistent volume during image updates.

On `master` pushes, release tags `v*`, or manual publication from those refs, the publish workflow runs the reusable checks before publishing an image. Build actions are pinned by commit and base images by digest; Dependabot proposes updates. Configure branch protection to require green PR checks. Workflow configuration does not enable repository settings automatically.

Optional Actions secrets:

| Secret | Purpose |
|---|---|
| `DEPLOY_WEBHOOK` | Deploy URL, requested only after checks and image push succeed |
| `DEPLOY_WEBHOOK_TOKEN` | Optional bearer credential for the deploy webhook |

The webhook request has bounded connection/request timeouts and does not follow redirects with its credential. Do not expose webhook URLs or secrets in logs.

## Development and security

Run `./gradlew test buildFatJar` with JDK 21. Tests mock Telegram and cover routing, byte limits, persistence/restart, idempotency, concurrency, quotas and retry behavior. CI also builds the Docker image. See [CONTRIBUTING.md](CONTRIBUTING.md), [SECURITY.md](SECURITY.md) and [CHANGELOG.md](CHANGELOG.md).
