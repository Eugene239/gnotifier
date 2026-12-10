# GNotifier

HTTP endpoint that accepts a notification body and forwards it to a Telegram channel using a bot (JSON, plain text, or form field `message`). Built with [Ktor](https://ktor.io/), packaged as a Docker image, published to GitHub Container Registry on every push to `master`.

Stack: **Kotlin 2.3.20**, **Ktor 3.4.1** (Gradle plugin pins server/client deps), **Gradle 9.4.1**, JVM **21**, Docker runtime **bellsoft/liberica-openjre-alpine-musl:21**.

## API

`GET /health`

- No authentication. **HTTP 200** with **JSON** (suitable for **Coolify** health checks — e.g. `https://<host>/health`).
- Response: `{"status":"ok","uptimeMs":12345,"version":"2025032014-a1b2c3d"}` — `uptimeMs` is JVM uptime in milliseconds; `version` is **build timestamp (UTC `YYYYMMddHH`)** + **short Git SHA** (from the build; local `./gradlew` uses the current repo when `.git` is present).

`POST /notify`

- Header: `Authorization: Bearer <NOTIFY_BEARER_TOKEN>` (required).
- Body (pick one **Content-Type**):
  - **`application/json`**: `{"message":"Hello","topic":"Deployments"}`. `topic` is optional: the service resolves its name to a Telegram topic ID, creating and saving the topic on first use. Legacy `threadId` is also supported for IDs in the directory; do not combine it with `topic`. Keys and string values must use **double quotes** in JSON. Unknown keys are ignored.
  - **`text/plain`**: the **entire body** is the message (UTF-8).
  - **`application/x-www-form-urlencoded`**: form field **`message`** and optional **`topic`** (e.g. `message=Hello&topic=Deployments`), or legacy `threadId`.
- Max **8192** characters for the message; empty message returns `400`.
- Success: `204 No Content`.
- Errors: `401` (bad/missing token), `400` (invalid JSON, missing `message` in form, empty message, or Telegram rejected content), `413` (body too large), `415` (unsupported content type), `502` (Telegram unreachable, topic creation rejected, or error), `503` (topic ID could not be saved; message not sent).

Telegram messages are capped at **4096** characters (longer input is truncated).

`GET /threads`

- Header: `Authorization: Bearer <NOTIFY_BEARER_TOKEN>` (required).
- Returns the current Telegram forum-topic directory (imported and automatically created topics) as `[{"threadId":123,"name":"Deployments"}]`.
- Telegram's Bot API has no endpoint to enumerate every existing forum topic. Import previously created topics once using `TELEGRAM_THREADS_JSON`; otherwise an unknown name creates a new topic, even if a manually created topic has the same name.

### Topics by name

```json
{"message":"Deployment finished","topic":"Deployments"}
```

Names are case-sensitive, must contain 1–128 Unicode characters, and must not be blank or have surrounding whitespace. An omitted topic sends to the main chat as before. JSON and URL-encoded forms support topics; plain text sends to the main chat.

For a group, enable **Topics** in a **supergroup**, add the bot as an administrator and grant **Manage Topics** (`can_manage_topics`) plus permission to send messages. Ordinary channels and non-forum groups cannot host forum topics. See [Telegram createForumTopic](https://core.telegram.org/bots/api#createforumtopic).

The service loads the saved directory into memory before accepting requests. It atomically saves a new ID **before sending the notification**. `/threads` includes newly created entries. Concurrent creation is serialized within the process. Configuration imports are merged with saved state; duplicate names/IDs or conflicting imports, a different chat ID, corrupt data, and unwritable storage fail startup rather than silently resetting the directory.

**Persistence is required:** mount a persistent writable directory at `/app/data` in Docker/Coolify. The container runs as UID **10001**; bind mounts must be writable by this user. Local runs default to `data/threads.json`. Back up the file and retain it across redeploys. A missing file initializes a new directory, so losing the volume can create duplicate topics.

Run **one service instance per directory/chat**; a file is not a shared multi-instance database. Do not edit the file while the service runs. To recover an incorrect mapping, stop the service, back up and edit the file, adjust any conflicting `TELEGRAM_THREADS_JSON` seed, then restart. Manual renames/deletions in Telegram are not synchronized: stored names remain aliases, and a deleted/closed topic produces a send error rather than an automatic duplicate or fallback to the main chat.

Telegram topic creation and local persistence cannot form a transaction. If the process dies (or the network response is lost) after Telegram creates a topic but before its ID is saved, an orphan/duplicate is possible on retry. If saving fails while the process is alive, the ID remains in memory, the request returns `503`, and a retry saves that same ID before sending. Never treat `502`/`503` as a successful delivery. There is no delivery queue or idempotency guarantee.

### Example request (shape)

**Server (URL):** `https://<your-host>/notify` — use your public URL or `http://<ip>:<port>/notify`.

**Headers:**

```http
Authorization: Bearer <NOTIFY_BEARER_TOKEN>
Content-Type: application/json; charset=utf-8
```

Replace `<NOTIFY_BEARER_TOKEN>` with the value from env (never commit it).

**Body (JSON):**

```json
{"message":"Your notification text"}
```

**Windows cmd** (escape inner quotes in `-d`):

```cmd
curl.exe -sS -X POST "https://<your-host>/notify" -H "Authorization: Bearer <NOTIFY_BEARER_TOKEN>" -H "Content-Type: application/json" -d "{\"message\":\"Your notification text\"}"
```

## Environment variables

| Variable | Required | Description |
|----------|----------|-------------|
| `TELEGRAM_BOT_TOKEN` | yes | Bot token from [@BotFather](https://t.me/BotFather) |
| `TELEGRAM_CHAT_ID` | yes | Channel or chat ID (channels often look like `-100xxxxxxxxxx`) |
| `TELEGRAM_THREADS_JSON` | no | Optional one-time seed/import of existing topics, e.g. `[{"threadId":123,"name":"Deployments"}]`. Merged into the persistent directory; not needed for automatic creation. |
| `TELEGRAM_THREADS_FILE` | no | Persistent catalog path. Default `data/threads.json` locally, `/app/data/threads.json` in the Docker image. Mount its parent directory, not just the file (atomic replacement). |
| `NOTIFY_BEARER_TOKEN` | yes | Secret for `Authorization: Bearer …` |
| `PORT` | no | HTTP port (default `8080`) |

The bot must be able to post in the channel (e.g. add the bot as an **administrator** of the channel).

Logs go to **stdout** (Logback). Notification bodies, bot tokens, and raw Telegram API responses are not logged by the sending code. Keep access to logs restricted.

On each process start, the service sends **`Gnotifier Started`** to the configured Telegram chat (same path as `/notify`). If that send fails, a warning is written to the logs.

## Local run

```bash
export TELEGRAM_BOT_TOKEN="..."
export TELEGRAM_CHAT_ID="..."
export NOTIFY_BEARER_TOKEN="..."
./gradlew run
```

Example:

JSON:

```bash
curl -sS -X POST "http://127.0.0.1:8080/notify" \
  -H "Authorization: Bearer $NOTIFY_BEARER_TOKEN" \
  -H "Content-Type: application/json; charset=utf-8" \
  -d '{"message":"Hello from GNotifier"}'
```

Plain text (no JSON):

```bash
curl -sS -X POST "http://127.0.0.1:8080/notify" \
  -H "Authorization: Bearer $NOTIFY_BEARER_TOKEN" \
  -H "Content-Type: text/plain; charset=utf-8" \
  --data-binary "Hello from GNotifier"
```

## Docker

Build a fat JAR:

```bash
./gradlew buildFatJar
```

Image build (from repo root):

```bash
docker build -t gnotifier:local .
docker run --rm -p 8080:8080 \
  -e TELEGRAM_BOT_TOKEN=... \
  -e TELEGRAM_CHAT_ID=... \
  -e NOTIFY_BEARER_TOKEN=... \
  -v gnotifier-data:/app/data \
  gnotifier:local
```

## GitHub Container Registry

On push to `master`, [.github/workflows/publish.yml](.github/workflows/publish.yml) builds and pushes:

- `ghcr.io/<owner>/<repo>:master`
- `ghcr.io/<owner>/<repo>:sha-<short>`

Enable **Packages** for the repo if needed. For a **private** image, create a GitHub PAT with `read:packages` and use it in Coolify as the registry password (username = GitHub username).

Optional GitHub **Actions** secrets (after a successful image push):

| Secret | Purpose |
|--------|---------|
| **`DEPLOY_WEBHOOK`** | Full deploy webhook URL (e.g. `https://<coolify>/api/v1/deploy?uuid=…&force=false`). If set, the workflow runs **`GET`** on this URL. |
| **`DEPLOY_WEBHOOK_TOKEN`** | **Bearer token** when the webhook is marked *auth required* (e.g. Coolify). If empty, the request is sent **without** `Authorization`. |

For **Coolify** with “Deploy Webhook (auth required)”: enable **API access** in Coolify (**Settings → Configuration → Advanced → API Access**), create an **API token** with **Deploy** permission (**Keys & Tokens → API Tokens**), put the webhook URL in **`DEPLOY_WEBHOOK`** and the token in **`DEPLOY_WEBHOOK_TOKEN`**. Official flow: [GitHub Actions | Coolify](https://coolify.io/docs/applications/ci-cd/github/actions).

## Coolify

1. New resource: **Docker Image**.
2. Image: `ghcr.io/<your-github-user>/<repo>:master` (lowercase).
3. Registry: `https://ghcr.io`, user + PAT with `read:packages`.
4. Set the three required environment variables above (and `PORT` if the platform assigns one). Add persistent storage mounted at `/app/data` (writable by UID 10001) to retain topic IDs across restarts and redeploys.
5. Enable **watch / redeploy on new image** if your Coolify version supports it for private registries.

Point a domain at the app if you expose it through Coolify’s reverse proxy.

## Checks and public use

Run `./gradlew test buildFatJar` with JDK 21. Pull requests run the same checks in GitHub Actions; Telegram interactions in tests are mocked and need no credentials.

Expose this service behind HTTPS, use a long randomly generated bearer token, and restrict access to trusted clients. Anyone holding that token can send messages and create topics in the configured chat. Apply request-size and rate limits at the reverse proxy. Do not commit `.env` files, tokens, or the topic catalog. The service is a synchronous single-chat relay, not a durable notification queue.

See [PUBLIC_REVIEW.md](PUBLIC_REVIEW.md) for the public-use review and remaining limitations. No open-source license has been chosen yet.
