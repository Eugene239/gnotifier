# Contributing

Use English for documentation, issues, pull requests, code comments and API messages.

## Development

Install JDK 25, clone the repository and run:

```bash
./gradlew test buildFatJar
```

Tests mock Telegram and do not require credentials or send real notifications. For a manual run, copy `.env.example` and supply environment variables securely; Gradle does not load `.env` automatically. Never put real credentials in fixtures, logs, commands committed to the repository or pull requests.

Open a pull request against `master` with a short behavior-focused description and validation results. Add regression tests for routing, storage, restart, concurrency or Telegram error handling when changing those behaviors. Preserve existing clients unless the compatibility change is explicitly documented. Include Docker/volume changes in the README when persistence behavior changes.

The Check workflow runs tests, builds the executable JAR and builds the Docker image. Image publishing runs those same checks before login/push/deployment. Required PR checks and private security reporting must be configured by a repository administrator.

## Releases

Update `CHANGELOG.md`, merge a reviewed green PR, and tag the reviewed commit with a semantic version such as `v1.1.0`. The publish workflow creates a versioned image and a commit image; the `master` tag is updated only by builds of `master`. Release tags should identify immutable reviewed commits. Do not move existing release tags. Version labels in `/health` identify the build timestamp and commit.

Contributions are distributed under the repository's MIT license. See `SECURITY.md` for private vulnerability reporting.
