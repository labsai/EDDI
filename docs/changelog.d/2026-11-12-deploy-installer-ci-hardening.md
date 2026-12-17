## 🔒 fix(deploy): deployment, installer and CI hardening (2026-11-12)

**Repo:** EDDI (`fix/deploy-installer-ci-hardening`)

### What changed and why

A security review of the deployment, installer and CI files turned up thirteen
findings. Twelve are fixed here; the OpenTelemetry advisory is not (below).

**Kubernetes.** `k8s/quickstart.yaml` and `k8s/base` ship EDDI with all three
`*_ALLOW_UNAUTHENTICATED` flags on, so every pod in the cluster was an
administrator. Both now carry an `eddi-ingress` NetworkPolicy admitting only the
pods of EDDI's own namespace on port 7070; the `ingress` component adds
`eddi-ingress-controller` for a controller in another namespace. Their comments
and [`docs/kubernetes.md`](../kubernetes.md) say that every admitted pod is still an
unauthenticated administrator and that NetworkPolicy needs an enforcing CNI. The
one-file quickstart MongoDB stays unauthenticated: the authenticated pattern in
`overlays/mongodb` needs a separately created Secret, an init container and a
second config file, which does not fit one `kubectl apply -f`.
`create-secrets.sh` and `create-secrets.ps1` hide the generated vault master key by
default, on a terminal as much as in a CI log, and name the Secret instead; they print
it only when the operator opts in with `--show-key` / `-ShowKey`, and then also into
captured or redirected output.

**SSRF protection.** The application default stays off (compose service names and
a local Ollama are private addresses). The Helm chart now has
`eddi.security.ssrfProtection.enabled` (empty follows the install: on when
`eddi.oidc.enabled` or `ingress.enabled`) and `.allowedHosts` (default
`127.0.0.1:7070`, the Platform Operator's self-call); `k8s/overlays/production`
sets both properties; the compose files and `.env.example` carry commented
`EDDI_SECURITY_SSRF_PROTECTION_ENABLED` and `EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS` lines. Helm chart version 2.15.0.

**Helm TLS.** An OIDC-enabled Ingress without `ingress.tls` fails the render unless
`ingress.allowPlainHttp=true` acknowledges TLS terminated elsewhere; the kustomize
ingress overlay says the same next to its commented `tls:` block.

**Installers.** `eddi update` discarded the installer's verification: it re-downloaded
every compose file and monitoring asset with plain curl, so a moved tag or the
`main` fallback silently replaced the files that run with the vault key and the
database credentials. The bash CLI now fetches `SHA256SUMS` (and verifies its cosign
signature when cosign is installed) and compares every file before moving any
into place; `eddi.cmd` hands the download to a generated `eddi-fetch.ps1` that embeds
the installer's own functions. An install pinned to a release refuses to fall back
to `main` when the release lookup fails (`EDDI_BRANCH=main eddi update` opts in).
`install.ps1` also gained what `install.sh` already had: Keycloak and Grafana
credentials go to `127.0.0.1` and only after Docker confirms this project's
container publishes the port, and `.env`, `.eddi-config` and `first-login.txt` are
created owner-only before they are written under pwsh on Linux and macOS.

**GCP.** With `--https` the provisioner opens no direct EDDI firewall rule, binds
EDDI to the VM's loopback and drops the plain-http links; readiness is polled over
HTTPS. The VM gets `--no-service-account --no-scopes`. `--eddi-version` and
`--eddi-branch` are validated with the installer's patterns before being spliced
into root scripts, and the startup script checks `install.sh` against the release's
`SHA256SUMS` (the release job in `ci.yml` now lists it) before running it as root.
The `eddi-frontend` client loses its loopback redirects and `+` web origin when a
public domain is configured, as the Helm chart does.

**CI.** `docker-pull-notify.yml` coerces cache-restored values to integers and
passes them to the delta step through `env`; `base-image-check.yml` does the same for
values parsed from the Dockerfile. `ci.yml` restores the Maven cache by exact key
only on tag builds, in every job that restores it (the Coverage Gate job added on `main` since included); `DeploymentHardeningTest` now compares the guarded count with every `restore-keys` line instead of a fixed number, so a job added later cannot slip back to a prefix restore. `auto-approve-copilot.yml` protects the rest of the trust
boundary (URL validation, integrations, mail, HITL, templating, REST and MCP
surface, export/import, resources, tests, the Platform Operator, the assistant
instructions, docs-site, docker, `.env.example`); `AutoApproveCopilotPolicyTest`
moved `src/main/resources/application-test.properties` and `src/test/**` from the
"ordinary" list to the protected one.

**Docs.** `.env.example` no longer claims the compose file supplies a demo vault key:
an empty `EDDI_VAULT_MASTER_KEY` disables the vault, and the compose files say so.

### Review follow-ups

`eddi update` (bash and Windows) now stages the compose files **and** the monitoring
assets, verifies both, and only then replaces anything; the recorded `EDDI_VERSION` and
`EDDI_BRANCH` change after the files are in place, and a directory at an asset path is
removed only when empty and only after verification. A signed release is refused when no
SHA-256 utility exists (installer and CLI). `install.ps1` stops when `chmod 600` fails.
The Helm chart rejects a non-boolean `ingress.allowPlainHttp` and an unrecognised
`eddi.security.ssrfProtection.enabled` (a quoted "false" is truthy to a Go template); the
SSRF allow-list default gains `localhost:7070` (exact host text; the reference agent's
httpCalls use it). The secret generators print the key only with `--show-key` / `-ShowKey`
(a TTY or `IsOutputRedirected` test cannot tell a log from a screen). On the GCP VM the
public nginx site is enabled only after the Keycloak client update returned 204 (otherwise
the setup stops with 443 closed and says how to retry), health probes have `--max-time`,
and the HTTPS banner shows tunnel commands for a VM whose HTTPS is not up.

Second review round: every file `eddi update` fetches is required. If a compose file or a
monitoring asset cannot be downloaded the update is refused with nothing replaced and
nothing recorded (before, the old file was kept while the new version and ref were
written, starting the new image on an old compose file); `install.ps1` and the generated
`eddi-fetch.ps1` follow the same rule. The refusal hint uses `--eddi-version=<tag>`,
`eddi.cmd` trims a trailing space from `EDDI_BRANCH`, and the docs give a cmd and a
PowerShell form scoped to one run. The Windows secret helper prints a PowerShell backup
command. The GCP HTTPS-failure banner no longer promises a tunnelled login (the public
issuer and redirects make it impossible) and gives the log, certbot, re-run and health
steps instead. The batch kubectl stub keeps spaces in the key path, and a run that
created the Secret without a captured key now fails the test.

Third round: the generated `eddi-fetch.ps1` keeps each replaced file aside as
`<name>.eddi-old` and restores every file already replaced if a later move fails, so the
Windows update is all-or-nothing; the GCP wait loops cap each probe and each sleep to the
time left in their 120 s / 900 s budgets; the Windows `EDDI_BRANCH` examples (docs and the
text `eddi.cmd` prints) use `set "EDDI_BRANCH=main"` and show how to clear the variable.

Fourth round: a rollback that cannot restore a file is reported (the file is named, its
`<name>.eddi-old` original is kept, exit code 4 and a distinct `eddi.cmd` message) instead of
being called restored; `Initialize-SensitiveFile` protects an existing `.env` before emptying
it; the cluster dashboard is a monitoring asset in both installers (a test pins parity with
the compose bind mounts); `eddi update --local` keeps the checkout's `docker-compose.local.yml`
when the ref does not carry it (the only optional file); the PowerShell `EDDI_BRANCH` example
restores the previous value; the 120 s update wait recomputes the time left for each probe.

Fifth round: the required monitoring assets are no longer a fixed list (which made an older
release such as 6.5.0 uninstallable once the cluster dashboard was added). Fresh installs and
`eddi update`, on both platforms, read them from the selected ref's own
`docker-compose.monitoring.yml` after it was fetched and verified; every regular file it mounts
stays required, `..` and absolute paths are ignored. `eddi-fetch.ps1` refuses to start (exit 5,
its own `eddi.cmd` message) while a `<name>.eddi-old` from a failed rollback exists, so it can
no longer overwrite the preserved original. In `eddi update` (bash) a directory at an asset path
is removed before the first replacement.

Sixth round: the files inside the Grafana provisioning DIRECTORY mounts
(`grafana-provisioning/dashboards/dashboards.yml`, `.../datasources/datasources.yml`) are
downloaded again. Deriving the required assets from the compose file's mounts (round 4) had
dropped them, because a directory mount does not name its files, and Grafana then started
without dashboards or a datasource. Each reader (install.sh installer, the generated `eddi
update`, `Get-MonitoringAssets` / `eddi-fetch.ps1`) now adds a small fixed table of the files
per known provisioning directory (no directory listing exists on raw.githubusercontent.com and
the GitHub API would be one more rate-limited dependency); they are optional, so a release that
predates one skips it with a note, but only on a confirmed HTTP 404: a network error, a timeout or
a 5xx aborts like a required file, and every download goes to a temp file that replaces the target
only after verification, so a failure never deletes or truncates an installed file. `DeploymentHardeningTest` fails when a file under a mounted
provisioning directory is missing from the tables, and its ordering checks now fail when a
marker is missing instead of passing on `indexOf` = -1.

Seventh round (CodeRabbit on `13bac660`):
- `auto-approve-copilot.yml` protects `**/AGENTS.md` and `**/CLAUDE.md`, not only the root
  files: a PR that changed only `ui/manager/AGENTS.md` (the instructions assistants load for
  the Manager) could be auto-approved. `AutoApproveCopilotPolicyTest` lists the nested files.
- The same check now ignores case and covers every assistant's configuration at any depth:
  `**/.claude/**`, `**/.cursor/**`, `.amazonq/**` and `.claude-plugin/**`. A Windows or macOS
  checkout loads `Agents.md` or `ui/manager/.claude/skills/` just as it loads the canonical
  spelling, and both stayed auto-approvable. Being case-insensitive can only protect more
  paths, never fewer. The test adds nested and case-variant paths; it fails without the `i`
  flag (`Agents.md`) and without the nested globs (`ui/manager/.claude/skills/x/SKILL.md`).
- Both bash verifiers (`verify_download`, and `_verify_download` in `eddi update`) refuse a
  listed file whose hash cannot be computed instead of installing it unchecked.
- `eddi update` removes only an EMPTY directory at an asset path (`rmdir`, as the fresh install
  does); one with files in it refuses the update and the files stay. `Save-VerifiedDownload` in
  `install.ps1` does the same instead of moving the file into the directory.
- `eddi update` (bash) replaces with rollback, like `eddi-fetch.ps1` already did: each file is
  set aside as `<file>.eddi-old`, every file already replaced is restored if a later move fails,
  a restore that fails is named and its backup kept, and leftover `.eddi-old` backups refuse the
  update before anything changes.
- Tests run the real code: `InstallerReleaseRefTest` drives `eddi update` with a failing `mv`
  and with a non-empty and an empty asset directory, runs both verifiers with a failing hash
  and runs `Save-VerifiedDownload` under pwsh; its `cliUpdate` fixture now shadows the host's
  `cosign` with a stub, which a real one rejected the stub bundle under. `AlertRulesTest` runs
  each installer's asset reader on the checked-in overlay and expects
  `docs/monitoring/eddi-alerts.yml`.
- `docs/security.md` names the `--local` exception (`docker-compose.local.yml` keeps the
  checkout copy when the ref lacks it) and that a signature is checked only with `cosign`.
- Staged downloads carry the run's pid (`<file>.<pid>.tmp`, `<file>.<pid>.download`), and
  the bash update removes its own staged files however it ends (an `EXIT` trap).
- Scope decision: the update lock (bash lock directory, PowerShell exclusive handle, exit 6,
  `:update_busy`), the INT/TERM/HUP rollback trap, the rollback in `finally` and the "put a
  backup back on the next run" recovery that briefly existed on this branch were **removed**
  again. Each round of review found a new race in them, and the underlying gap (nothing
  serialises two updates) already existed on `main`. `docs/security.md` now says plainly that
  two `eddi update`s at once are not supported and gives the manual recovery for an update
  killed mid-swap (move every `*.eddi-old` back over its file, then update again). The
  in-run rollback when a move fails is unchanged.
- `eddi update` keeps files generated on the machine instead of downloading them:
  `docker-compose.override.yml` (written by the GCP provisioner and listed in
  `COMPOSE_FILES`) as well as `docker-compose.local.yml`. The update used to require the
  override from GitHub and abort on every HTTPS VM.
- `eddi-fetch.ps1` refuses a directory at a compose file's path before anything moves
  (`Move-Item` would have put the new file inside it); the rollback-failed messages of both
  paths say what to do with a new file that could not be removed (delete it; it has no
  `.eddi-old`).
- `eddi-fetch.ps1`'s `Write-Fail` only throws and the outer `catch` prints every failure's
  message once, so a `Move-Item`/`Remove-Item` error (a locked file, a directory with files)
  is no longer swallowed behind the generic `eddi.cmd` text.
- `gcp/provision-vm.sh`: a first run enables the public nginx site only through the
  Keycloak check, a failed `nginx -t` or reload removes the new link and re-enables the ACME
  site (and stops loudly when that reload fails too), and a run without HTTPS removes a stale
  public site. A re-run (every boot) keeps the site an earlier run enabled (see the last
  review round below).
- `gcp/provision-vm.sh` fails closed when a release tag's `SHA256SUMS` cannot be downloaded
  or does not list `install.sh`; `EDDI_ALLOW_UNVERIFIED_INSTALLER=true` at provision time is
  the explicit opt-in for old releases. The temporary install directory is removed on every
  exit (`trap ... EXIT`).
  `ConfigurationReferenceCoverageTest` lists `EDDI_ALLOW_UNVERIFIED_INSTALLER` among the
  documented `EDDI_*` names that are provisioning-script variables, not Quarkus properties.
- `gcp/provision-vm.sh --https` restricts the `eddi-frontend` client first, enables the
  public nginx site next, and only then writes and applies `docker-compose.override.yml`
  (public token issuer, `KC_HOSTNAME`) and restarts the stack. A rejected or unacknowledged
  client update, or a site nginx rejects, therefore no longer leaves the public issuer
  and hostname applied; when nginx rejects the site the client's previous redirect URIs
  and web origins are restored (`kc_restore_client`). `DeploymentHardeningTest` asserts
  the order.
- `docs/security.md`: the Kubernetes SSRF claim names the production overlay and the
  conditional Helm default (base and quickstart stay off); the update text names the optional
  Grafana provisioning 404 exception, says a restore can fail (the `.eddi-old` files must be
  moved back first), states that concurrent updates are unsupported with the recovery for an
  interrupted one, names the locally generated files that are kept, and the GCP text
  describes the fail-closed installer check and its opt-in.
- `DeploymentHardeningTest`: ordering checks use `assertBefore` (a missing marker fails),
  the health-probe check reads every `curl` joined across line continuations whatever its flag
  order and rejects any fixed `elapsed` increment; new checks cover per-run staging, the
  compose-path directory refusal, the fail-closed GCP installer check and the nginx rollback.
  `InstallerReleaseRefTest` runs an update over a kept `docker-compose.override.yml` and
  the refusal after an interrupted swap.

### Review follow-ups (convergence round)

- Admin passwords: `Test-ComposeServiceRunning` (`install.ps1`), `compose_service_running`
  (`install.sh`) and the Keycloak loop in `gcp/provision-vm.sh` no longer use
  `docker ps --filter publish=<port>`, and instead require the selected container's
  `docker port` binding to be that host port on `127.0.0.1` or `0.0.0.0`, where the
  passwords go (CWE-522). Docker 29.7 matched the filter against the host port
  (`127.0.0.1:18180->80` matched `publish=18180`, not `publish=80`), the `docker ps`
  reference describes it with a container-port example, and either way the filter ignores
  the bound address. `InstallerReleaseRefTest` runs `Test-LoopbackBinding` in pwsh; the
  `DeploymentManifestsTest` Grafana harness withholds the password from a container bound
  elsewhere. The port-reuse check (`port_owned_by_project`, `Test-PortOwnedByProject`)
  sends nothing and keeps its `publish=` filter.
- `install.ps1 -WhatIf` no longer empties `.env` and `.eddi-config` (or creates them):
  `Initialize-SensitiveFile` and `Protect-SensitiveFile` follow the same `-WhatIf` decision as
  the writes that would fill the file. `InstallerReleaseRefTest` runs both in pwsh.
- `eddi-fetch.ps1` rollback: a new file the failed move never created is already rolled back,
  not a rollback failure.
- `eddi update` (bash) refuses a directory at a compose file's path before anything moves, as
  `eddi-fetch.ps1` does; before, the swap renamed it to `.eddi-old`, `rm -f` could not remove
  it, and every later update refused. `InstallerReleaseRefTest` covers it, and the
  interrupted-swap test asserts the missing target stays absent.
- `gcp/provision-vm.sh` on a re-run keeps the public site an earlier run enabled through the
  installer download, the external IP lookup and the Keycloak recheck. It goes down only
  when the client, as read from Keycloak, still has loopback redirect URIs or web origins
  (or `+`) and the update removing them fails (`KC_CLIENT_SEEN_UNRESTRICTED`), or when no
  certificate can be obtained and the current one expires within a day. The update's HTTP
  status is now reported as Keycloak sent it (curl's `-f` used to turn every 4xx into `000`).
  Port 80 of the public site answers ACME challenges, so renewals work while it is enabled.
  A readiness timeout after the HTTPS restart ends the run with an error instead of the
  success banner.
- Second convergence round:
  - `install.ps1` sends every local Keycloak / Grafana request through
    `Invoke-LocalRestMethod`, which never uses a proxy (`-NoProxy` on PowerShell 7, a direct
    default proxy for the call on 5.1): `NO_PROXY=localhost` does not exempt the literal
    `127.0.0.1`. `InstallerReleaseRefTest` runs it against a dead `HTTP_PROXY`. `install.sh`
    and `gcp/provision-vm.sh` already sent those requests with `curl --noproxy 127.0.0.1`.
  - `gcp/provision-vm.sh`: a confirmed takedown that nginx cannot reload stops nginx; the
    site counts as live only once nginx answers on 443 (`public_site_answers`), and
    readiness after the HTTPS restart is probed through nginx; a re-run keeps the previous
    site (`eddi.eddi-prev`) and restores it when the re-rendered one is rejected; a first
    run withdraws the site, or stops nginx, and waits up to about 30s for 443 to stop
    answering (`public_site_withdrawn`) before it restores the client, leaving the client
    restricted if the site still answers; a client update
    without a 204 is read back and accepted when it was applied.
  - `docs/security.md` Known limits: a `latest` retry can pick a newer release, and a lost
    acknowledgement with an unreadable client leaves the `localhost` sign-in broken until a
    re-run.
- `docs/security.md`: the re-run behaviour, the binding check, and a **Known limits** note:
  `eddi update` is all-or-nothing for the file swap only (release metadata and activation
  are separate steps), and the GCP HTTPS setup is ordered, not transactional.

### Redone review fixes (2026-12-04)

Two fixes from a 2026-12-02 review pass were committed on a local branch that was never
pushed and whose objects were later lost. Of its three deploy parts, two had since been
redone (the credential checks read the container's real port binding in 23a5ec86a; the
generated `docker-compose.override.yml` is kept by `eddi update` since 6393a9af5). The
other two are redone here:

- **The compose files pass the SSRF switch.** `.env.example` says to set
  `EDDI_SECURITY_SSRF_PROTECTION_ENABLED=true` in `.env`, but `docker-compose.yml`,
  `docker-compose.postgres-only.yml` and `docker-compose.cluster.yml` had the two
  `EDDI_SECURITY_SSRF_PROTECTION_*` lines commented out. Compose reads `.env` only to
  fill in the compose file, so the setting never reached the container and protection
  stayed off without a word. The lines are now live with the old defaults (`false`;
  `127.0.0.1:7070,localhost:7070`), so nothing changes until an operator sets them.
  `DeploymentHardeningTest.composeFilesPassTheSsrfSwitches` checks the parsed
  `services.eddi.environment` of each file, not the text.
- **Auto-approve never approves a change to a REST interface or resource.** The
  protected list covered `engine/api/**` only, about a fifth of the JAX-RS resources:
  a Copilot PR that dropped a role or an ownership check from a store's `IRest*`
  interface or its `Rest*` implementation (`configs/*/rest/`, `engine/gdpr`,
  `engine/audit`, `ui/`) could be approved on a green CI run. `auto-approve-copilot.yml`
  now protects `src/main/java/**/IRest*.java`, `**/Rest*.java` and `**/rest/**`.
  `AutoApproveCopilotPolicyTest.everyRestResourceIsProtected` sweeps `src/main/java`
  for every file that declares a `@Path` or implements an `IRest*` interface and runs
  the workflow's own matcher over each, so a resource in a new package fails the
  build until the globs cover it.

### Merge-gate review (2026-12-04)

- **The SSRF switch's documented scope was wrong.** `.env.example`, `helm/eddi/values.yaml`,
  the chart's ConfigMap comment, `k8s/overlays/production` and `docs/security.md` said
  `eddi.security.ssrf-protection.enabled` covers httpcalls and A2A peers. It is one global
  switch: `ApiCallExecutor` (httpcalls), `OutboundTargetPolicy` (every LLM builder's base URL,
  `EmbeddingModelFactory`, `EmbeddingStoreFactory` for pgvector, Qdrant, MongoDB,
  Elasticsearch and Chroma hosts, `OpenApiSpecFetcher`, the setup wizard),
  `McpToolProviderManager` and `A2AToolProviderManager` all read it. All five places, and
  [`docs/kubernetes.md`](../kubernetes.md), now name the full scope, and
  [`docs/security.md`](../security.md#ssrf-protection--urlvalidationutils) has a table of
  which targets `allowed-hosts` can admit: httpcalls and the `OutboundTargetPolicy`
  targets can be listed; **MCP server and A2A peer URLs ignore the list**
  (`McpToolProviderManager.validateServerUrl` and A2A's `SsrfPolicy.STRICT` have no
  allow-list), so with protection on an in-cluster MCP server or A2A peer is refused
  whatever the list says. The production startup WARN (`AuthStartupGuard.ssrfDiagnostic`)
  named the same narrow scope and now names the full one.
- **Upgrade-breaking for some Helm installs.** Chart 2.15.0 turns protection on for an
  install with `ingress.enabled` or `eddi.oidc.enabled`. After `helm upgrade`, such an
  install that calls an in-cluster Ollama (`http://ollama.<ns>.svc:11434`), uses the
  chart's PostgreSQL (or any private host) as a pgvector store, an internal httpcall API
  or an internal OpenAPI spec has those calls refused as private addresses. Remedy: add
  the hosts to `eddi.security.ssrfProtection.allowedHosts` before upgrading. An install
  that uses an in-cluster MCP server or A2A peer has no allow-list remedy: set
  `eddi.security.ssrfProtection.enabled=false` (or give that server a public address).
  Applying `k8s/overlays/production` to a running install has the same effect.
- **NetworkPolicy upgrade note.** [`docs/kubernetes.md`](../kubernetes.md) now warns that
  re-applying `k8s/base` or the quickstart on an enforcing CNI cuts off every client
  outside EDDI's namespace (an Ingress controller unless the `ingress` component admits
  it, a Prometheus in a monitoring namespace, clients in other namespaces), and how to
  admit each.
- **`eddi update` explains how to recover.** An empty `docker-compose.override.yml` listed
  in `COMPOSE_FILES` used to fall through to a download that can only 404; it now stops
  with its own message (restore the file, or delete it and drop it from the
  `COMPOSE_FILES` line of `.eddi-config`). An empty `docker-compose.local.yml` is still
  fetched, because the repository has one. A failed download, in `install.sh` and in
  `eddi.cmd`, now also says that an entry GitHub does not have (a renamed file) must be
  corrected in `COMPOSE_FILES`. Tested by
  `InstallerReleaseRefTest.cliUpdateExplainsAnEmptyOverride`.
- **The GCP provisioner no longer falls back to `main`.** When the newest-release lookup
  fails, `create` stops before creating anything; `--eddi-version=<tag>` pins a release
  and `--eddi-branch=main` installs `main` on purpose.
  `InstallerReleaseRefTest.provisionerRefusesAFailedReleaseLookup` runs the real function.
- **A file missing from a signed `SHA256SUMS` still installs with a warning.** Not changed:
  making it fatal would refuse every signed release whose list predates a file the
  current installer fetches (the list gained `install.sh` only in this PR), and the
  release job lists every file the installers download today.
- **GCP re-run, CodeRabbit review of 72f586938.** The re-rendered nginx site is written to
  `sites-available/eddi.eddi-next` and moved over the enabled file only when it goes live,
  so a run that stops because the Keycloak client cannot be rechecked leaves the enabled
  file exactly as before (a later reload or reboot no longer loads the unconfirmed
  render). A run without HTTPS that withdraws an earlier site now stops nginx when it
  cannot reload without it, instead of reporting the site disabled while workers may
  still serve it, and says that the Keycloak client, issuer and hostname still name the
  public domain, so sign-in over an SSH tunnel needs HTTPS back or a manual change.
- `DeploymentHardeningTest`'s six `@Nested` classes stay inner classes: the
  "could be static" code-quality findings do not apply, since JUnit 5 runs only
  non-static `@Nested` classes and a static one would silently drop its tests.

### Review of 3a0ef63 (2026-12-04)

- **`helm upgrade --reuse-values` kept the self-call hosts out.** `--reuse-values`
  reuses the previous chart's values, which have no `ssrfProtection` block, so
  `allowedHosts` was empty while OIDC or an Ingress turned the protection on, and the
  Platform Operator's and the reference agent's calls to EDDI's own API were refused.
  [`configmap.yaml`](../../helm/eddi/templates/configmap.yaml) now falls back to
  `127.0.0.1:7070,localhost:7070` whenever the key is absent (`hasKey`, so an explicit
  `[]` still allows none). The manifest-lint job renders both cases. Chart version stays
  2.15.0: this PR already moves it from 2.14.4 and 2.15.0 was never released.
- **Production component re-applied to a running install.** The SSRF setting lands in
  `eddi-config`, which EDDI reads through `envFrom` at container start. The first apply
  also changes the Deployment's resources and so rolls the pods, but a re-apply that
  changes only the ConfigMap leaves them on the old value.
  [`k8s/overlays/production`](../../k8s/overlays/production/kustomization.yaml) and
  [`docs/kubernetes.md`](../kubernetes.md) now say to run `kubectl rollout restart` then.
- **Tag builds and a primary-key prefix match.** `DeploymentHardeningTest` now also checks
  that every `maven-v1-` cache key in the workflows ends at its `hashFiles(...)` digest,
  so a prefix hit on the primary key would need a saved key extending that digest, which
  no workflow writes.
- **Tests that check behaviour, not text.** `InstallerReleaseRefTest` runs `eddi update`
  with a `SHA256SUMS` that matches the compose files but not a monitoring asset (nothing
  replaced, staged or recorded; a matching list goes through), and runs the GCP startup
  script's installer block, expanded as its heredoc expands it, against a mismatching and
  a matching `install.sh`. `DeploymentHardeningTest` compares whole pod selectors and the
  controller rule's peer and port as parsed trees, reads each SSRF value from the patch
  operation that writes it, checks that `first-login.txt` is made owner-only before any
  write names it, and finds health probes by their endpoint rather than their timeout
  flags. The PowerShell proxy test binds its listener to `127.0.0.1`, the address the
  request targets.

### Review of e6a59a2 (2026-12-05)

- **MCP and A2A honour the allow-list since #1592.** The merge of `main` brought
  `McpToolProviderManager` and `A2AToolProviderManager` matching
  `eddi.security.ssrf-protection.allowed-hosts`, while this branch still said both ignore
  it (the merge-gate entry above). No release carries that yet: 6.6.0 (the chart's
  `appVersion` and the `k8s/base` pin), 6.7.0 and 6.7.1 do not. The SSRF table and the
  upgrade notes in [`docs/security.md`](../security.md#ssrf-protection--urlvalidationutils),
  the two rows in [`docs/kubernetes.md`](../kubernetes.md), `helm/eddi/values.yaml`,
  `k8s/overlays/production` and `.env.example` now say which images ignore the list for
  MCP and A2A (up to and including 6.7.1) and that newer ones honour it.
  `AuthStartupGuard`'s production WARN describes the build it runs in, so it no longer
  says MCP and A2A URLs ignore the list.
- **`ssrfProtection.enabled: 0` was accepted.** The chart validated the value after
  `default ""`, which maps a numeric 0 or an empty map to "", so either rendered as
  "follow the install". The template now checks the kind first: unset, a boolean, or the
  strings "", "true", "false" (any case); anything else fails the render naming the value
  and its kind. `ci.yml` asserts the refusal of `0`, `{}` and `no` by message and renders a
  quoted `TRUE` as on. No `values.schema.json`: the chart has none, and the template
  guards are where every other value is checked.
- **Production NetworkPolicy and the allow-list.** The `k8s/overlays/production` comment
  says that listing an in-cluster host only satisfies the application check: on an
  enforcing CNI the component's NetworkPolicy still needs its own egress rule for that
  target (an Ollama on TCP 11434, an internal API, an MCP server); the shipped PostgreSQL
  on 5432 is already covered.
- **Turning SSRF protection off on a Kustomize install.** [`docs/security.md`](../security.md)
  gave only the Helm value for an in-cluster MCP server or A2A peer on images up to 6.7.1;
  it now names the Kustomize equivalent (`EDDI_SECURITY_SSRF_PROTECTION_ENABLED: "false"`
  in the production component's `eddi-config` patch, or a `patches:` entry of the
  kustomization that lists it, which `kubectl kustomize` applies after the component's)
  and the pod restart a re-apply needs, since `eddi-config` is read only at container start.
- **A backup of a skipped optional file blocked nothing.** When the newly selected ref
  answers HTTP 404 for an optional Grafana provisioning file, `eddi update` (bash) and
  `eddi-fetch.ps1` skipped it before the `.eddi-old` check, so a backup an interrupted
  earlier update left for that file went unnoticed and the update went ahead without it.
  Both now collect the skipped targets and refuse while any of them has a `.eddi-old`,
  exactly as for a staged file. `InstallerReleaseRefTest` runs the bash case against a
  stand-in curl that answers 404 for that one file; `DeploymentHardeningTest` pins the
  PowerShell twin.
- **`eddi update` without a hash tool, before 6.6.0.** [`docs/security.md`](../security.md)
  now names the one unverified path: the bash CLI updating to a release older than 6.6.0
  on a host with neither `sha256sum` nor `shasum` warns and installs without checksums.
- **Tests.** `DeploymentHardeningTest` parses the `resources` list of `k8s/base` and the
  `ingress` component instead of searching the text (a commented-out entry passed), and
  checks the Maven cache key in `.yaml` workflows as well as `.yml`.
  `InstallerReleaseRefTest`'s proxy-bypass test sets the lower-case `http_proxy`,
  `https_proxy` and `no_proxy` too, so an inherited lower-case `no_proxy` cannot let a plain
  `Invoke-RestMethod` pass it. The secret-helper summary at the top of this entry now
  states the `--show-key` / `-ShowKey` opt-in rule.
- **Not changed: no lock around `eddi update`.** Two concurrent updates of one install are
  documented as unsupported ([`docs/security.md`](../security.md)); a lock on the bash,
  `eddi.cmd` and PowerShell paths needs stale-lock recovery of its own and is left for a
  separate change.

### Not changed

`io.opentelemetry:opentelemetry-api` resolves to 1.62.0 through the Quarkus platform
BOM (GHSA-ccrj-gw8r-854m, fixed in 1.67.0). Quarkus platform 3.40.1.2, the newest
patch of the line, still manages 1.62.0, and importing `opentelemetry-bom` 1.67.0
alone would split the API from the `opentelemetry-api-incubator` and SDK artifacts
the Quarkus extension is compiled against, which cannot be validated without the
container tests. Tracing ships off (`quarkus.otel.sdk.disabled=true`); keep it off
on an untrusted network until a platform release carries 1.67.0.

### Design decisions

- The auto-approve header comment (approval is additional to a human review, `main`
  must require two) matches `docs/code-review-standards.md` and was left as written;
  the setting itself is not something a file can read.
- Per-finding policy for non-breaking defaults: SSRF protection follows the install
  (on only where OIDC or an Ingress makes the pod reachable by others) rather than
  flipping the application default.

**Files:** [`helm/eddi/templates/configmap.yaml`](../../helm/eddi/templates/configmap.yaml),
[`install.sh`](../../install.sh), [`install.ps1`](../../install.ps1),
[`gcp/provision-vm.sh`](../../gcp/provision-vm.sh),
[`k8s/base/eddi-networkpolicy.yaml`](../../k8s/base/eddi-networkpolicy.yaml)
