# Release & Versioning Strategy

> **Audience:** Maintainers, contributors, and CI/CD operators.

## Version Format

EDDI follows [Semantic Versioning](https://semver.org/):

```text
MAJOR.MINOR.PATCH[-PRERELEASE]
```

| Component | Meaning | Example |
|---|---|---|
| `MAJOR` | Breaking API/config changes | `6.0.0` → `7.0.0` |
| `MINOR` | New features, backward-compatible | `6.0.0` → `6.1.0` |
| `PATCH` | Bug fixes only | `6.0.0` → `6.0.1` |
| `PRERELEASE` | Release candidate or beta | `6.0.0-RC1`, `6.0.0-RC2` |

The canonical version lives in `pom.xml` — the top-level `<version>` element, which CI reads with
`grep -m1 '<version>' pom.xml` — and is used for Maven artifacts and CI build tags. (Deliberately
not quoted with a concrete number here: this page is not a place that should need editing on every
release.)

> ### ⚠️ Release tags are **not** `v`-prefixed
>
> `ci.yml` triggers on `tags: ["[0-9]*"]`, so a release tag must **start with a digit**: `6.3.0`,
> never `v6.3.0`. This is not a style preference — a `v`-prefixed tag matches nothing, so pushing
> one runs **no workflow at all**: no build, no image, no `latest`, no cosign signature, no SLSA
> attestation and no GitHub release. Nothing fails, because nothing starts. The tag name is also
> used *verbatim* as the Docker tag (`PRIMARY_TAG="${GITHUB_REF#refs/tags/}"`), so the `v` would
> not be stripped even if it did fire.

---

## Branching Model

```text
main ─────────────────────────────────────── production
  ↑
  │  merge when ready
  │
feat/my-change ───────────────────────────── short-lived branch from origin/main
```

| Branch | Purpose | Docker push? |
|---|---|---|
| `main` | Production-ready code | ✅ Build tags on every push |
| `feat/…`, `fix/…`, `docs/…` (branched from `origin/main`) | Short-lived work branches | ❌ No Docker push |
| Pull requests → `main` | Code review, CI validation | ❌ Tests + preflight only |

---

## Docker Tag Strategy

All images are pushed to [Docker Hub: `labsai/eddi`](https://hub.docker.com/r/labsai/eddi).

| Trigger | Docker Tags | Purpose |
|---|---|---|
| Push to `main` | `labsai/eddi:6.3.0-b<N>` | Continuous integration build. `<N>` is the GitHub Actions run number. |
| Git tag `6.3.0-RC1` | `labsai/eddi:6.3.0-RC1` | Release candidate |
| Git tag `6.3.0` | `labsai/eddi:6.3.0` + `labsai/eddi:6.3` + `labsai/eddi:6` + `labsai/eddi:latest` | General availability release |

> **Key rule:** `latest` is **only** pushed by a *stable* release tag, never by a release candidate or a regular main build. This ensures `docker pull labsai/eddi` (the compose default) always gives users a released, non-RC version.
>
> **The `6.3` and `6` aliases are moving tags**, and only a *stable* release publishes them — CI
> gates them on `^([0-9]+)\.([0-9]+)\.([0-9]+)$`, so an RC never claims them. They are a
> convenience for "track the latest 6.x", not something to deploy from: pin the immutable
> `6.3.0` (better, `6.3.0@sha256:<digest>`) in manifests, which is why `helm/eddi/values.yaml`
> and the k8s manifests use the full patch version.

### Build Tags

Every push to `main` produces a unique, immutable build tag:

```text
labsai/eddi:6.3.0-b42
                  │  │
                  │  └── GitHub Actions run number (auto-incrementing)
                  └───── Version from pom.xml
```

These are useful for:
- Pinning deployments to a specific build
- Debugging issues ("which exact build is running?")
- Rolling back to a known-good build

---

## How to Release

### Release Candidate

```bash
# 1. Ensure feature branch is merged to main
git checkout main
git pull origin main

# 2. Tag the release candidate — no "v" prefix, or nothing triggers
git tag 6.3.0-RC1

# 3. Push the tag — CI pipeline triggers automatically
git push origin 6.3.0-RC1
```

This produces `labsai/eddi:6.3.0-RC1`, the version-pinned tag, and a GitHub **pre-release**.

An RC does **not** move `latest` or the `6.3` and `6` aliases, and does not become the repository's "Latest" GitHub release; only a stable release does.

### Subsequent Release Candidates

If RC1 needs fixes:

```bash
# 1. Fix on feature branch, merge to main
# 2. Tag the new main HEAD
git checkout main
git pull origin main
git tag 6.3.0-RC2
git push origin 6.3.0-RC2
```

### General Availability Release

```bash
git tag 6.3.0
git push origin 6.3.0
```

This is the only trigger that publishes the moving `6.3` and `6` aliases alongside `6.3.0` and
`latest`.

`pom.xml` must already say `6.3.0` — CI refuses a tag that disagrees with it. It normally does: the
previous release's post-release PR set it (see [After a GA Release](#after-a-ga-release)). Two
cases where it does not:

- **The next release is a major** (the PR assumed `6.4.0`, you are shipping `7.0.0`): run
  `python scripts/bump-version.py next 7.0.0` on a branch and merge it before tagging. `next`
  refuses to go backwards, so this only works upwards.
- **A patch release** (`6.3.1` while main already says `6.4.0`): do not pull main's pom back. Cut
  a release branch from the `6.3.0` tag, fix there, run `python scripts/bump-version.py next
  6.3.1` on that branch and tag it. After it is published, the post-release PR on main moves the
  release pointers to `6.3.1` and leaves main's `6.4.0` alone.

> **If nothing happens after pushing a tag, check the prefix first.** A `v`-prefixed tag does not
> match the `[0-9]*` trigger, and GitHub reports no error for a tag that matches no workflow — the
> push simply succeeds and nothing runs. Delete it (`git push origin :refs/tags/v6.3.0`) and re-tag
> without the `v`.

### Red Hat Certification Release

For Red Hat-certified images, use the separate workflow:

```text
GitHub → Actions → "Red Hat Certification Release" → Run workflow
```

This builds, pushes, and submits the image to Red Hat's preflight certification system.

---

## Skipping Docker Builds

For documentation, config, or non-code commits, add `[skip docker]` to the commit message:

```bash
git commit -m "docs: update README [skip docker]"
```

This skips the Docker build and smoke test jobs, but **tests still run** — unless the commit touches no path in the `code` filter, in which case `build-and-test` is skipped as well.

| Commit message | Tests | Docker build | Smoke test |
|---|---|---|---|
| `feat: add new API endpoint` | ✅ | ✅ | ✅ |
| `docs: update README [skip docker]` | ❌ (docs-only paths skip `build-and-test` too, except the few docs that tests read, such as the changelog tests, `README.md` and `docs/kubernetes.md`) | ❌ | ❌ |
| Any tag push (`6.3.0-RC1`) | ✅ | ✅ (always) | ✅ |

> `[skip docker]` is ignored on tag pushes — releases always build Docker images.

---

## CI/CD Pipeline

The entire pipeline lives in a single file: [`.github/workflows/ci.yml`](../.github/workflows/ci.yml).

```text
┌──────────────────┐  ┌──────────────────┐  ← push, PR, merge queue, tag
│  build-and-test  │  │ integration-test │     (path filters below);
│  mvnw clean test │  │ mvnw verify      │     the two run side by side
│  unit tests,     │  │ -DskipITs=false  │
│  3 forks         │  │ Testcontainers   │
└────────┬─────────┘  └────────┬─────────┘
         └──────────┬──────────┘
                    ▼
         ┌──────────────────┐
         │  coverage-gate   │  merges UT + IT JaCoCo data,
         │  90/80 gate      │  enforces the threshold
         └────────┬─────────┘
                  │       ┌────────────┐ ┌────────┐ ┌──────────┐
                  │       │ trivy-scan │ │ codeql │ │ gitleaks │
                  │       └─────┬──────┘ └───┬────┘ └────┬─────┘
                  └─────────────┴────────────┴───────────┘
                           │
              ┌────────────┴────────────┐
              ▼                         ▼
         ┌────────┐          ┌──────────────────┐
         │ docker │          │ preflight-check  │  ← PRs only
         │ build  │          │ Red Hat dry-run  │
         │ + push │          └──────────────────┘
         └───┬────┘
             ▼
       ┌────────────┐
       │ smoke-test │  ← Starts image + MongoDB, checks /q/health/ready
       └────────────┘
```

Nothing is published until every gate above `docker` has passed. Its `needs` list is
`[detect-changes, build-and-test, integration-test, coverage-gate, trivy-scan, trivy-image, codeql, codeql-ui, gitleaks, build-image, openapi-snapshot, e2e-fullstack, e2e-auth, e2e-operator, e2e-gate, ui-gate]`, so a failing
CVE scan, a secret leak, a CodeQL finding, a coverage shortfall or a failing end-to-end tier each block the push on their
own. The diagram above shows the core gates only; `build-image`, `trivy-image`, the E2E jobs and `ui-gate` sit between them and `docker`. **`build-and-test` runs `mvnw clean test`, not `verify`** — `coverage-gate` is the only
job that enforces the JaCoCo 90/80 coverage gate, on the execution data both test jobs hand it.

**`ci-gate` (CI Gate) is the check that says a commit may land** — meant to be the required
status check and what the merge queue waits for, once the repository settings make it so
(until then `Build & Test` and `CodeQL Analysis` are the required checks). It needs everything `docker`
needs plus shell-lint, manifest-lint, release-pointers and (on a pull request) preflight-check, runs on every event (`if: always()`),
and fails when any of them failed or was cancelled, or when a job the change required did not
succeed (on a merge-queue run, every job is required, except `preflight-check`: the Red Hat dry run is pull-request-only, so on a queue run it shows as skipped and CI Gate accepts that skip — an expected skip, not a queue failure). A `merge_group` run — the merge queue
testing `main` plus the queued PR(s) — takes the full pipeline and publishes nothing.

### Job Details

| Job | Runs on | Condition | Duration |
|---|---|---|---|
| **build-and-test** | Every push/PR/tag | On a push, when changed paths match the `code` filter (`detect-changes` in `ci.yml`: `src/**`, `pom.xml`, `.github/workflows/**`, Dockerfiles, compose files, `ui/**`, `k8s/**`, `helm/**`, `keycloak/**`, the Maven wrapper, the style configs and more); on a PR, when they match the `backend` filter (the same minus `ui/**`) or the operator docs the tests read (`README.md`, `docs/kubernetes.md`, `docs/security.md`, `docs/monitoring/**`, `docs/metrics.md`); always on tags | ~10-14 min |
| **integration-test** | `code` filter (and `backend` on a PR) | Runs `mvnw verify -DskipITs=false -DskipUTs=true` beside build-and-test and hands its JaCoCo data to coverage-gate | ~13-15 min |
| **coverage-gate** | Where integration-test runs | Merges the unit and integration JaCoCo data and enforces the 90/80 gate; blocks `docker` | ~2-3 min |
| **ci-gate** | Every run (`always()`) | The aggregate verdict (above); intended as the required status check and the merge queue's | seconds |
| **codeql** | Every push/PR/tag | SAST build + analysis of the Java backend (`codeql-ui` covers the UIs, when `ui/**` changed); blocks `docker` | ~8-12 min |
| **trivy-scan** | `code` filter | Filesystem CVE scan, `exit-code 1`; blocks `docker` | ~2-3 min |
| **trivy-image** | `code` filter, after build-image | CVE scan of the built image (`scan-type: image`, `exit-code 1`), on pull requests and in the merge queue too; blocks CI Gate and `docker`, which scans the same image again before publishing | ~2-3 min |
| **gitleaks** | Every push/PR/tag | Secret scanning; blocks `docker` | ~1 min |
| **sbom** | Pushes on the `code` filter | CycloneDX SBOM; does not block `docker` | ~2 min |
| **docker** | Push to `main` or a tag matching `[0-9]*` | `[skip docker]` to skip (ignored on tags). Needs detect-changes, build-and-test, integration-test, coverage-gate, trivy-scan, trivy-image, codeql, codeql-ui, gitleaks, build-image, openapi-snapshot, e2e-fullstack, e2e-auth, e2e-operator, e2e-gate and ui-gate | ~3-4 min |
| **smoke-test** | After `docker` succeeds | Same as docker | ~1-2 min |
| **release** | Tag pushes only, after `docker` | GitHub release with the signed `SHA256SUMS`; a pre-release for an RC tag | — |
| **post-release** | Stable tags only, after `docker`, `smoke-test` and `release` | Calls `post-release.yml` ([After a GA Release](#after-a-ga-release)) | — |
| **preflight-check** | Pull requests only | On the `code` filter; certifies the image `build-image` produced | ~5-7 min |
| **preflight-push** | After `docker` succeeds on a push | Red Hat preflight against the pushed image | — |

### Secrets Required

Configure these in GitHub → Settings. The **Where** column says whether a secret is an
environment secret (Settings → Environments → the environment → *Environment secrets*) or a
repository secret (Settings → Secrets and variables → Actions):

| Secret | Where | Purpose |
|---|---|---|
| `DOCKER_USERNAME` | environment `release` | Docker Hub login |
| `DOCKER_PASSWORD` | environment `release` | Docker Hub access token |
| `REDHAT_API_TOKEN` | environment `release` | Red Hat certification (only for `redhat-certify.yml`) |
| `REDHAT_CERT_PROJECT_ID` | environment `release` | Red Hat project ID (only for `redhat-certify.yml`) |
| `REDHAT_REGISTRY_USERNAME`, `REDHAT_REGISTRY_KEY` | environment `release` | The Red Hat project's registry robot account (only for `redhat-certify.yml`) |
| `RELEASE_BOT_TOKEN` / `CHANGELOG_BOT_TOKEN` / `BASE_IMAGE_BOT_TOKEN` | environment `repo-automation` | Optional bot PATs for the PRs the scheduled and post-release workflows open (see **Tokens** below) |
| `AUTO_APPROVE_BOT_TOKEN` | environment `auto-approve` | Optional; the bot PAT of `auto-approve-copilot.yml` |
| `METRICS_PAT` | repository | Optional; read-only access to the traffic data for `docker-pull-notify.yml` |
| `SLACK_WEBHOOK_URL` | repository | Optional; `notify-slack` skips when it is unset |

### Environments

A repository secret is handed to every workflow run on every branch of the repository, and a
run executes the workflow file of the branch it runs on. The conditions `ci.yml` puts in front
of publishing (the tag is on `main`, every gate passed, the event is a push) are lines in that
file, so they describe the reviewed path and cannot protect a credential from a run that
carries another copy of the file. An environment can: GitHub hands an environment's secrets
only to a job that names the environment, and only on a ref its *Deployment branches and
tags* policy allows.

Every job that reads a publishing credential or a bot PAT therefore names one of three
environments (`WorkflowSecretEnvironmentTest` fails the build when one does not). The
workflow files alone change nothing. A job that names an environment which does not exist
yet creates it, with no rules and no secrets, and keeps reading the repository secrets as
before. Two behaviours this setup relies on are not spelled out in GitHub's documentation,
so the steps below check them instead of assuming them: that a job naming an environment
still receives repository secrets (step 3, before the repository copies are deleted), and
that a job on a ref the environment does not allow gets none of its secrets (step 6). The
settings, in this order:

1. Create the environments under Settings → Environments, each with *Deployment branches and
   tags* set to *Selected branches and tags*:

   | Environment | Allowed refs | Jobs |
   |---|---|---|
   | `release` | branch `main`, tag `[0-9]*` | `docker` and `preflight-push` in `ci.yml`, `certify` in `redhat-certify.yml` |
   | `repo-automation` | branch `main`, tag `[0-9]*` | `collate` in `changelog-collate.yml`, `check-base-image` in `base-image-check.yml`, `bump` in `post-release.yml` |
   | `auto-approve` | branch `main` | `auto-approve` in `auto-approve-copilot.yml` |

   The tag pattern is needed on the first two because a release tag run publishes the image
   and calls `redhat-certify.yml` and `post-release.yml` from the tag's ref. Patterns follow
   Ruby's `File.fnmatch`, so `[0-9]*` is a character class followed by anything.
2. Add each secret to its environment (the table above). GitHub never shows a stored value
   again, so take it from where it was issued (Docker Hub, the Red Hat project, the bot
   account), or issue a new token there. A new token does not end the old one: step 7 revokes
   the old one in every case.
3. Check that a run still works: the next push to `main` publishes its `-b<N>` image, and a
   manual run of *Collate Changelog* on `main` opens its PR as the bot. Before step 5, also
   cut a pre-release tag (an RC) and check it publishes: that run reads the secrets from
   the tag's ref, through the tag pattern.
4. Restrict who may create release tags: Settings → Rules → Rulesets → new tag ruleset,
   target `[0-9]*`, *Restrict creations* (and updates and deletions), with the release
   managers on the bypass list, and check that it is **active** (not *Evaluate*) before
   step 5. This step is required: `release` and `repo-automation` admit release tags by
   pattern, and the ruleset is what limits who may create one. Until it is active, anyone
   who may already create a matching tag keeps reaching these environments' secrets, so
   the old repository-level copies must not be deleted before it is.
5. Delete the repository-level copies. This is the step that makes the environments' branch
   policies apply to these secrets.
6. Check the refusal: dispatch *Collate Changelog* from a branch other than `main`. The job
   must not get `CHANGELOG_BOT_TOKEN` (it fails before its steps, or opens nothing as the
   bot).

7. Replace every credential that was stored at repository level. Where step 2 moved the old value,
   issue a new one now and store it in the environment. Check a run that uses the new value (a
   publishing run for Docker Hub and Red Hat), then **revoke the old one where it was issued, in
   every case**: deleting GitHub's copy does not end a token.
8. Keep what stays at repository level small. `METRICS_PAT` (`docker-pull-notify.yml`, optional)
   needs read access to this repository's traffic data and nothing else. The default workflow
   token can be read-only (Settings → Actions → General → *Workflow permissions*): every workflow
   declares its own `permissions:`. Leave *Allow GitHub Actions to create and approve pull
   requests* on unless every bot PAT above is set, because the scheduled workflows fall back to
   the default token for the PRs they open.

Steps 1, 2 and 4 are safe at any time, also before the workflow change is on `main`: an
environment nothing names yet changes nothing, and the repository copies keep every run
working. Step 5 must wait until the change is on `main`, because a secret that exists only
in an environment is invisible to a job that does not name it: deleted earlier, the next
release stops at the Docker Hub login. For the same reason, after step 5 a release tag on a
commit that predates this change (a patch release cut from an older line) cannot publish
until the change is backported to that line.

An environment can also require a reviewer before a job starts. That is not part of this
setup, because on `release` it would hold every push to `main` until someone approved its
snapshot image; set it only if that is wanted.

A job that names an environment is recorded as a deployment to it, so the repository's
*Deployments* list will show one entry per publishing run and per scheduled run.

---

## Local Preflight Check (Windows)

Run Red Hat certification checks locally without needing Linux:

```powershell
# Full build + label check + preflight
.\scripts\preflight-local.ps1

# Skip Maven/Docker build, use existing image
.\scripts\preflight-local.ps1 -SkipBuild

# Just verify Red Hat labels are present
.\scripts\preflight-local.ps1 -LabelsOnly
```

Requires Docker Desktop for Windows. The `preflight` tool runs inside a Docker container — no WSL needed.

---

## Version Lifecycle

```text
Development                 Release Candidates          General Availability
─────────────────           ──────────────────          ────────────────────
feature/version-6.3.0       tag 6.3.0-RC1               tag 6.3.0
    │                       │                           │
    ├── merge to main       ├── tag → Docker push       ├── tag → Docker push
    │   → 6.3.0-b1          │   → 6.3.0-RC1             │   → 6.3.0 + latest
    ├── merge to main       │                           │      + 6.3 + 6
    │   → 6.3.0-b2          tag 6.3.0-RC2               │
    ├── merge to main       │                           └── start 6.4.0 cycle
    │   → 6.3.0-b3          └── 6.3.0-RC2
    └── ...
```

Every tag in this diagram is written exactly as it must be pushed — bare, with no `v`.

### After a GA Release

**Nothing to do by hand.** Once a stable tag's image is published and smoke-tested, `ci.yml`'s
`post-release` job runs [`post-release.yml`](../.github/workflows/post-release.yml), which opens a
PR titled `chore(release): after 6.3.0`. Review and merge it. It does two things, and they belong
to two different versions:

| Version | Where it lives | Moves |
|---|---|---|
| **Build version** — what main is building | `pom.xml` only. `application.properties`, the OpenAPI document, the image label and the Manager's sidebar all derive from it | To the next minor (`6.3.0` → `6.4.0`) **right after** the release, so every snapshot from then on is `6.4.0-b<N>` |
| **Published release** — what a reader should deploy | The release pointers: Helm `appVersion`, the k8s base and quickstart, the docs' copy-pasteable commands — everything [`scripts/release-pointers.json`](../scripts/release-pointers.json) matches | To the new release, but **only once its image exists** — which is why this happens after the tag, not before |

Without the first, main publishes `6.3.0-b<N>` for a whole cycle after `6.3.0` shipped, and a
pre-release suffix sorts *before* the release — so every snapshot looks older than the version it
came after. Without the second, the quickstart keeps deploying the previous release.

Both are done by one script, which you can also run yourself:

```bash
python scripts/bump-version.py show                   # both versions, and every pointer
python scripts/bump-version.py post-release 6.3.0     # what the PR contains
python scripts/bump-version.py next 7.0.0             # e.g. the next release is a major
python scripts/bump-version.py release 6.3.0          # pointers only (the chart version follows)
```

`release` also bumps the Helm chart's own `version` — a minor, or a patch for a patch release —
along with the constant `DeploymentManifestsTest` pins it to. A breaking chart change is a human
decision: pass `--chart-bump major`. `post-release` never moves `pom.xml` backwards, so a patch
release cut from an older line moves only the pointers.

`ReleaseVersionSourceTest` enforces the result: every release pointer must name the chart's
`appVersion`, which may never be ahead of `pom.xml`. The `Release Pointers` job in `ci.yml` runs the
same check (`bump-version.py check`) on any PR that touches `docs/`, `k8s/`, `helm/` or `README.md`,
including a docs-only one that skips Build & Test. A new doc that writes `labsai/eddi:<x.y.z>` is
covered without anyone listing it, and a stale one fails the build instead of shipping. History is
excluded (the changelog, `docs/archive/`, `docs/release-notes-*`), and so is this page, whose
version numbers are worked examples.

**One pin to move by hand.** The operator real-upgrade E2E (`Operator Activation E2E`, step
*Upgrade a real older operator*) activates the Platform Operator on the **previous release's** image
and upgrades it with the image under test. That release is named in
[`ui/manager/e2e/operator/previous-release.json`](../ui/manager/e2e/operator/previous-release.json)
(`"image": "labsai/eddi:6.7.1@sha256:..."`, pinned by digest like the rest of the pipeline), which is not
a release pointer and which the script above does not touch. After a GA release, once its image is on
Docker Hub, point it at the new release in the same PR as the post-release bump: the tag and the digest
together (the `Digest:` line of `docker buildx imagetools inspect labsai/eddi:<version>`). A release whose operator revision equals main's still works: the spec then
lowers the stored revision by one and says so in an annotation. The same file is where the upgrade with
login on (`Auth E2E (Keycloak)`, step *Upgrade a real older operator under Keycloak*) starts from. The
releases in `older-releases.json` beside it are fixed and are **not** moved: each stands for a kind of
operator that deployments still have.

**Tokens.** The PR is opened with `RELEASE_BOT_TOKEN`, or `CHANGELOG_BOT_TOKEN`, a bot account's
fine-grained PAT. With neither set, it falls back to the default `GITHUB_TOKEN`, and GitHub then
does not start the PR's required checks: close and reopen the PR to start them. That fallback also
needs the repository setting *Actions → General → Allow GitHub Actions to create and approve pull
requests*, which the nightly changelog collation relies on as well.

**Redoing a run.** The workflow can be dispatched by hand with the release version. It refuses a
version that has no tag on `origin` or no image on Docker Hub, and does nothing if main already
reflects it.

---

## Release Signing

All Docker images pushed by CI are **cryptographically signed** using [Sigstore cosign](https://github.com/sigstore/cosign) with keyless OIDC signing. This ensures that users can verify any image was built by the official `labsai/EDDI` GitHub Actions pipeline.

For full details on how signing works and how to verify images, see [Release Signing & Verification](release-signing.md).

### Signed Git Tags

Signing a release tag is optional, and the published tags so far are unsigned (the image and the release's `SHA256SUMS` carry the signatures). To sign one:

```bash
# Instead of: git tag 6.3.0
# Use:
git tag -s 6.3.0 -m "Release 6.3.0"
git push origin 6.3.0
```

Signing changes how the tag is created, not what it is called — it is still bare, with no `v`.
