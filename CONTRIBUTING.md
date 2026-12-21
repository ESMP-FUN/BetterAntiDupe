# Contributing to BetterAntiDupe

Thank you for your interest in improving BetterAntiDupe! We welcome community contributions, bug fixes, and feature enhancements via Pull Requests.

Please note that this project is released under a **Source-Available License** (see our `LICENSE` file). By contributing to this repository, you agree to the terms outlined below.

## Developer License Agreement

By submitting a Pull Request, you explicitly agree that:
1. Your contributions are provided under the same non-commercial, non-redistribution terms as the rest of the project.
2. You grant **ESMP** a perpetual, irrevocable, worldwide, royalty-free license to use, modify, and distribute your code within this project.

---

## Technical Guidelines

* **Modules and Languages**:
  * `:api` is plain **Java** (no Kotlin dependency) targeting Java 21 and `spigot-api`.
  * `:common`, `:adapter-v1_21`, `:adapter-v26_2`, and `:adapter-v26_4` are **Kotlin** compiled with JDK 25 targeting Java 21 bytecode.
  * `:common` compiles against the Minecraft 1.21 API and must not hold direct references to Paper-only or newer-version classes; use `PlatformScheduler`, `PaperCapabilities`, or version adapters instead.
* **Threading (Folia and Paper/Spigot)**: BetterAntiDupe supports Folia (`folia-supported: true`). Route delayed, region, entity, and main-thread tasks through `PlatformScheduler` instead of calling `Bukkit.getScheduler()` directly, and keep heavy I/O asynchronous.
* **Code Style**: Follow official Kotlin coding conventions (and clean Java style inside `:api`). Avoid em-dashes, arrow glyphs, and emojis in comments, docs, and player-facing messages.
* **Build System**: Scope new dependencies cleanly in `build.gradle.kts` and verify the ProGuard-shrunk jar stays Java 21 compatible.

## Local Build Prerequisites

Building locally requires **both JDK 25 and JDK 21** (JDK 25 compiles the Kotlin modules against Paper 26.x APIs; JDK 21 supplies the `jmods` used by ProGuard and builds `:api`).

Run the full check suite before opening a PR:

```bash
./gradlew check :api:build
```

---

## How to Contribute

### 1. Report Bugs or Request Features

Before writing code, please check the [Issues](https://github.com/ESMP-FUN/BetterAntiDupe/issues) tab to see if your topic is already being discussed. If not, open a new issue using our issue template.

Found a dupe bypass or security vulnerability? **Do not open a public issue.** Report it privately through [GitHub Security Advisories](https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new).

### 2. Submitting a Pull Request (PR)

1. **Fork the Repository**: Create your own copy of this repository on GitHub.
2. **Create a Branch**: Create an isolated branch for your changes (for example, `git checkout -b feature/cool-mechanic` or `git checkout -b fix/event-leak`).
3. **Make Your Changes**: Keep changes focused, preserve Spigot and Folia compatibility, and add unit tests where practical.
4. **Test Locally**: Run `./gradlew check :api:build` and test the shrunk jar on a local server (Paper, Folia, or Spigot) to confirm it starts cleanly with no stack traces.
5. **Commit & Push**: Commit your changes with plain, descriptive messages and push them to your fork.
6. **Open a PR**: Submit a Pull Request from your fork back to our `master` branch.

Thank you for helping improve BetterAntiDupe!
