# Container distribution

The stable branch feature/multitenant publishes the tested Linux AMD64 Docker image to ghcr.io/maicardi/walkie-talkie-server. Development branches run CI without publishing. The package must remain private until the identity and authorization migration is complete; verify package visibility and repository access in GitHub Packages before enabling production pulls.

Tags: latest (stable channel), sha-<full commit> (traceability). Version tags and immutable digest pinning for production rollout will be added when server release version metadata is defined.

Private pulls require registry credentials with read:packages access, provisioned on the host without embedding them in compose files or source control. The CI publication uses the GHCR_PAT Actions repository secret (a classic PAT owned by maicardi with write:packages access). Rotate it before expiry. Never embed this credential in source control or reuse it for host pulls.

Existing production deployment must retain its three named volumes, exact bind address and existing env file. Do not start a second server against live volumes. Before migration, stop the old server, take consistent backups, verify them, preserve the old image/container and configuration, and verify health after startup. Do not use docker compose down -v. This workflow does not deploy to production or authorize client publication. The local updater, web administration, Telegram and rollback tooling are separate pending work.

For a future configured Compose installation:
    docker compose pull
    docker compose up -d

Public distribution will use the same commands without registry credentials after the package is explicitly made public.

## CI caching and runtime packaging

The CI runs Gradle build and installDist together, then transfers a tar of the tested runtime to the Docker job. The runtime-only Dockerfile does not resolve Maven dependencies or compile Kotlin. Tar preserves launcher permissions. Gradle dependency caches are writable on push builds, and Docker Buildx uses the GitHub Actions layer cache. HTTP 429 dependency failures are retried up to two times; other failures remain fatal. The root Dockerfile remains available for independent source builds. No credentials are included in the runtime artifact or layer cache.
