# Releasing BetterAntiDupe

Cutting a release happens by pushing a `v*` git tag to GitHub. The GitHub Actions workflow in `.github/workflows/release.yml` builds the single jar, creates the GitHub release, and publishes the same jar and changelog to Modrinth automatically.

## Prerequisites

- **JDK 25 and JDK 21** installed locally (JDK 25 compiles Kotlin and Paper 26.x adapters; JDK 21 supplies `jmods` for ProGuard and compiles `:api`).

## 1. Pre-tag checklist

- [ ] Bump `version` in `build.gradle.kts` (this also sets `:api` and fills in `plugin.yml`).
- [ ] Update the hardcoded version strings in `docs/getting-started/install.md` and `docs/developers/api.md` (checked by `DocsIntegrityTest`).
- [ ] Promote `## [Unreleased]` in `CHANGELOG.md` to `## [X.Y.Z] - YYYY-MM-DD` and leave an empty `## [Unreleased]` section above it. Follow Common Changelog: use only `### Changed`, `### Added`, `### Removed`, and `### Fixed` in that order, one plain-English imperative sentence per bullet, `**Breaking:** ` sorted first in its group, and an optional single-sentence italic notice directly under the version heading. `DocsIntegrityTest` validates the format and `.github/workflows/release.yml` extracts that exact section for GitHub and Modrinth.
- [ ] If supported Minecraft versions changed, update:
  - `MC_VERSIONS` in `.github/workflows/release.yml`
  - Version tables/notes in `README.md`, `MODRINTH.md`, `SPIGOT.md`, `docs/README.md`, and `docs/help/troubleshooting.md`
- [ ] Run the full local build, tests, ProGuard shrink, and API build:

  ```bash
  ./gradlew clean check :api:build
  ```

  This produces `build/libs/BetterAntiDupe-X.Y.Z.jar` and verifies bytecode <= Java 21, `@EventHandler` retention, relocation, doc parity, and `:api` javadoc/sources jars.
- [ ] Smoke-test the ProGuarded jar on:
  - [ ] Paper 1.21.x (`./gradlew runServer -PrunMc=1.21.11`)
  - [ ] Paper 26.x (`./gradlew runServer -PrunMc=26.3`)
  - [ ] Paper 26.4.1 (`./gradlew runServer -PrunMc=26.4.1`)
  - [ ] Folia (confirm region scheduler starts cleanly with no errors)
  - [ ] Spigot (confirm no `VerifyError` or missing Paper-only class errors on enable)
- [ ] Confirm `git status` is clean on `master`.

## 2. Cut the release on GitHub

Push `master`, then create and push the version tag (for example `v4.11.0`):

```bash
git push origin master
git tag vX.Y.Z
git push origin vX.Y.Z
```

What `.github/workflows/release.yml` runs automatically:

1. Checks that the tag matches `vX.Y.Z`, matches `version` in `build.gradle.kts`, and has a non-empty `## [X.Y.Z]` section in `CHANGELOG.md`.
2. Runs `./gradlew check` using JDK 25 (with JDK 21 `jmods` for ProGuard) and writes `BetterAntiDupe-X.Y.Z.jar.sha256`.
3. In the `publish` job, verifies the SHA-256 checksum, attaches a GitHub build provenance attestation, and creates a GitHub release titled `vX.Y.Z`.
4. Uploads the same jar, changelog, loaders (`paper purpur folia spigot bukkit`), and `MC_VERSIONS` to Modrinth (project `dlVLKfYZ`). Tags containing `alpha`, `beta`, or `rc` are marked as pre-releases on GitHub and as alpha or beta on Modrinth; everything else is published as a full `release`. If one half fails, re-run the job: what is already published is left alone.

Note on older servers: servers running `4.8.0` or older `-mc26` / `-mc263` builds follow the newest version matching their suffix, and fall back to the plain version number once no matching suffixed release is newer.

## 3. Post-tag verification and manual follow-ups

- [ ] Confirm both `build` and `publish` jobs are green in GitHub Actions.
- [ ] Confirm the GitHub Release includes `BetterAntiDupe-X.Y.Z.jar`, its `.sha256`, and the provenance attestation.
- [ ] Confirm the version and changelog appear on Modrinth (and paste `MODRINTH.md` if the listing text changed).
- [ ] Check JitPack built the `:api` artifact (`https://jitpack.io/#ESMP-FUN/BetterAntiDupe/vX.Y.Z`).
- [ ] Upload `build/libs/BetterAntiDupe-X.Y.Z.jar` to SpigotMC, update tested Minecraft versions, and paste `SPIGOT.md` if it changed.

## 4. Syncing a private Plus changelog to a public repo

Keep Core's `CHANGELOG.md` strictly about Core. Maintain the private `BetterAntiDupe-Plus` repo's own `CHANGELOG.md` in the same Common Changelog format, and publish its released sections to `CHANGELOG-PLUS.md` in the public repo automatically whenever a Plus tag is pushed.

Guardrails:
- Sync only the human-curated `CHANGELOG.md`, never raw git commits (anti-dupe commits can mention exploit details or internal checks).
- Strip `## [Unreleased]` automatically before publishing so unshipped work never leaks.
- Do not include commit or PR links in Plus entries, because links to a private repo return 404 to public readers.

Copy this workflow to `.github/workflows/sync-public-changelog.yml` in the private Plus repo:

```yaml
name: Sync public changelog

on:
  push:
    tags: ['v*']
  workflow_dispatch:

permissions:
  contents: read

env:
  TARGET_REPO: ESMP-FUN/BetterAntiDupe
  TARGET_BRANCH: master
  TARGET_PATH: CHANGELOG-PLUS.md
  PUBLIC_TITLE: BetterAntiDupe Plus Changelog

jobs:
  sync:
    runs-on: ubuntu-latest
    steps:
      - name: Check out private repo
        uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1
        with:
          path: private
          persist-credentials: false

      - name: Check out public repo
        uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1
        with:
          repository: ${{ env.TARGET_REPO }}
          ref: ${{ env.TARGET_BRANCH }}
          token: ${{ secrets.PUBLIC_CHANGELOG_TOKEN }}
          path: public

      - name: Strip Unreleased and copy changelog
        run: |
          {
            printf '# %s\n\n' "$PUBLIC_TITLE"
            printf 'Summary of released updates to BetterAntiDupe Plus (paid edition).\n'
            printf 'The source repository is private; unshipped changes are omitted.\n\n'
            awk '
              /^# / && !seen_first_release { next }
              /^## \[Unreleased\]/ { skip=1; next }
              /^## \[/ { skip=0; seen_first_release=1 }
              seen_first_release && !skip { print }
            ' private/CHANGELOG.md
          } > "public/$TARGET_PATH"

          if ! grep -q '^## \[' "public/$TARGET_PATH"; then
            echo "Error: no released '## [X.Y.Z]' sections found in private/CHANGELOG.md." >&2
            exit 1
          fi

      - name: Commit and push if changed
        working-directory: public
        run: |
          if git diff --quiet -- "$TARGET_PATH" && git ls-files --error-unmatch "$TARGET_PATH" >/dev/null 2>&1; then
            echo "$TARGET_PATH is already up to date."
            exit 0
          fi
          git config user.name "github-actions[bot]"
          git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
          git add "$TARGET_PATH"
          git commit -m "Update $TARGET_PATH for ${GITHUB_REF_NAME}"
          git push origin "HEAD:$TARGET_BRANCH"
```

Setup checklist:
1. Create a fine-grained GitHub personal access token scoped to only the public repo with `Contents: Read and write`, and save it as `PUBLIC_CHANGELOG_TOKEN` in the private repo's Actions secrets.
2. Copy the workflow into `.github/workflows/sync-public-changelog.yml` in the private repo and run it once via Actions -> Sync public changelog -> Run workflow to publish the initial `CHANGELOG-PLUS.md`.
3. Once `CHANGELOG-PLUS.md` exists in the public repo, add `Looking for BetterAntiDupe Plus updates? See [CHANGELOG-PLUS.md](CHANGELOG-PLUS.md).` near the top of Core's `CHANGELOG.md`.
