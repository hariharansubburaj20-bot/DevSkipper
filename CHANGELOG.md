# DevSkipper changelog

## Unreleased

## 0.5.0 - 2026-12-21

### Team productivity

- Run `devskipper setup` from a checkout. Review requirements, health checks and Compose jobs with `--dry-run`. Migrations and development data jobs require approval.
- Use `compare --against team` or a baseline file for prioritized local differences, JSON output and optional CI checks.
- Opt into numeric toolchain and Flyway checkout versions with `sync --with-versions`. Ordinary sync retains the previous payload.
- The Windows package includes a working devskipper.yaml example.

## 0.4.0 - 2026-12-20

### Environment doctor

- Check Java, JAVA_HOME, Maven and Gradle launchers, Node.js and Python against local manifests. Use `doctor --tools-only` without Docker.
- Trace unhealthy dependencies, configuration failures and port conflicts to affected services. See an available alternative for supported host port conflicts.
- Use `doctor --json` for a local report or `fix --preview` for guided remedies. Only interactive `fix --apply` can create a missing .env after approval. Existing files stay intact.
- The source launchers can fall back to Java on PATH when JAVA_HOME points to a missing installation.

## 0.3.0 - 2026-12-20

### Added

- Merge Compose overrides automatically or select ordered files with repeated `-f`. Filter services with `--profile`.
- Preview metadata with `devskipper sync --dry-run` and connect directly to a workspace with optional watch mode. Sync requires explicit approval.
- Install the CLI with checksum-verified PowerShell and shell scripts. The Windows ZIP includes Java.
- Recognize additional common development images and check ownership against the full ordered list of Compose files.

Single-file offline use stays independent of Docker and any workspace. Multi-file projects require a recent Docker Compose CLI.

## 0.1.1 - 2026-12-19

### Fixed

- Spring Boot detection now handles alternate paths to a project, including Windows short directory names.
- Stable version tags now publish the Windows ZIP, Java 21 JAR and checksums automatically after testing and upload verification.
- Maintainers can rehearse the full release with a verification tag or rerun a missed tag event without moving the tag.

## 0.1.0 - 2026-12-19

First public version of the local DevSkipper CLI.

### Added

- Inspect a Compose project offline with `init` and preview a service's dependencies with `plan`.
- Check environment variables, project files, Docker connectivity and host ports with `doctor`.
- Start only required services, wait for health checks and preserve shared or independently running containers on shutdown.
- Inspect status, stream logs and restart a managed service.
- Try a Spring Boot service with PostgreSQL and Kafka in the trading example.

### Known limits

Use one local Compose file and one container per service. The Windows x64 bundle includes a Java runtime and is unsigned. The standalone JAR needs Java 21.
