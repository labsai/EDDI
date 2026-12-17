## 🔧 fix(deploy): installer, Helm and CI workflow hardening (2026-12-08)

**Repo:** EDDI · **Branch:** `fix/deploy-ci-hardening`

Hardening in the deployment and CI files, kept apart from the code fixes because workflow files
always need a human review. No application code changes. Also carries the leftovers of the merged
#1400, #1480, #1523, #1545, #1549 and #1557 listed below.

### Helm: Prometheus can scrape the NATS exporter under a NetworkPolicy (chart 3.0.0)

`nats.metrics.enabled` adds a `prometheus-nats-exporter` sidecar on port 7777, a Service port
and a ServiceMonitor, and the `eddi-cluster-nats` alerts read only those series. The NATS
NetworkPolicy admitted 4222, 6222 and 8222, so with `networkPolicy.enabled=true` every scrape
was dropped, from any namespace, and the alerts were evaluated over nothing.
[`networkpolicy.yaml`](../../helm/eddi/templates/networkpolicy.yaml) now opens 7777 while the
sidecar exists, to the release namespace and `networkPolicy.allowedIngressNamespaces`, which
is where [`kubernetes.md`](../kubernetes.md) already told operators to list Prometheus.

Also in the chart: credentials written into a properties file now reach EDDI as they are.
Such a file is read twice, by `Properties.load` (backslash escapes, line ends, leading
blanks) and by SmallRye Config's expression expansion. The in-chart PostgreSQL username and
password were written into `postgres-secrets.properties` raw
([`postgres.yaml`](../../helm/eddi/templates/postgres.yaml)), so a password holding a
backslash or `${` (and, on images up to 6.7.1, `$$` or `\$`) reached EDDI changed while the
PostgreSQL container got it as it was, and every connection failed. They now go through
`eddi.propertyValue` ([`_helpers.tpl`](../../helm/eddi/templates/_helpers.tpl)). The in-chart
NATS username and password in `secret.yaml` go through it too: `nats.conf` gets them raw, so a
value this file changed could never have worked on both sides. The external NATS credentials
already used the helper.

The helper is written for SmallRye Config 4.2, which `main` ships since the Quarkus 4 upgrade
(#1583): it expands a value only when the value holds `${`, and then parses it with a
backslash escaping the next character; any other value it takes as it is. So the helper
escapes for it only a value holding `${` (each backslash doubled, each `$` written `\$`), and
then doubles every backslash for `Properties.load`. The `$${` spelling the helper used before
does not escape anything under SmallRye Config 4, so a credential holding `${` would be read
changed there. A test takes the helper's two chains from the template and runs 2,000 random
and 21 chosen values through both readers at the SmallRye Config version EDDI ships with;
ci.yml's manifest-lint job checks one rendered password.

Images up to and including 6.7.1, the chart's default `appVersion` among them, still run
SmallRye Config 3, which expands every value and collapses `$$` and `\$`. No single spelling
reads back the same under both versions: over 2,024 values (the test's set plus three), the
SmallRye 3 escaping changes 710 under 4 and this one 165 under 3. On such an image a
password holding `$$` or `\$` without `${`, or a backslash together with `${`, still reaches
EDDI changed; `values.yaml` says so. That includes an external NATS credential holding a
backslash together with `${`, which read back correctly on those images under the previous
helper. A `postgres.username` or `postgres.password` written pre-escaped for the old raw file
(a backslash written `\\`, or `$${`) is now escaped a second time, so database logins fail
from the chart upgrade on, on any image; it has to be written plain before the upgrade. Only a
`$$` workaround depends on the image: images up to 6.7.1 still read it as `$`, newer ones read
it as written. The vault master key and the external JDBC credentials stay raw: EDDI is their
only reader, so an operator may have written them pre-escaped, and escaping them now would
change the value EDDI reads (under SmallRye Config 4 a raw value without `${` is now read
exactly as written).

### Helm: chart 3.0.0, not 2.15.0

#1400 moved the chart from 2.14.4 to 2.15.0 while adding two ways for an unchanged values file
to break on `helm upgrade` when it sets `eddi.oidc.enabled` or `ingress.enabled`: an Ingress
without `ingress.tls` no longer renders, and SSRF protection is on, so agent calls to private
addresses are refused at runtime. That is a major bump, and 2.15.0 was never released, so the
chart goes to 3.0.0, which also carries this branch's chart changes, among them a third break
for any values file: a pre-escaped PostgreSQL credential (above).
The fragment `2026-11-12-deploy-installer-ci-hardening.md` still says 2.15.0; this entry
supersedes that number.

[`Chart.yaml`](../../helm/eddi/Chart.yaml) and a new "Helm chart 3.0.0" section in
[`upgrading-from-6.5.md`](../upgrading-from-6.5.md#helm-chart-300-tls-on-an-authenticated-ingress-ssrf-protection-on-by-default)
name what breaks and the values that fix it: `ingress.allowPlainHttp`,
`eddi.security.ssrfProtection.allowedHosts` and `.enabled`, and writing a pre-escaped
credential plain. The upgrade guide also tells operators who write the properties files
themselves how to escape a value holding `${` for images after 6.7.1. MCP server and A2A peer
URLs honour the allow-list only on images newer than 6.7.1, so on the chart's default
`appVersion` an in-cluster MCP server or A2A peer needs `enabled=false`; both notes say so.
`DeploymentManifestsTest.majorChartVersionNamesWhatCanBreak` fails when either note stops naming
those values or `values.yaml` stops offering them. The "chart 2.15.0" mentions in
`kubernetes.md`, `security.md`, `values.yaml` and `ci.yml` now read 3.0.0.

### Installers: a re-run keeps the vault key

Both installers read `EDDI_VAULT_MASTER_KEY` back from `.env` on a re-run by stripping the
outer quotes and then escaped the result again. A passphrase containing a double quote gained
one backslash per re-run. Measured with Docker Compose: after the first re-run Compose refuses
to parse the file, after the second it resolves a different key, and nothing in the vault can
be decrypted.

A re-run now writes the stored text back exactly as it found it
(`stored_vault_key_value` / `vault_key_env_value` in [`install.sh`](../../install.sh),
`Get-StoredVaultKeyValue` / `Get-VaultKeyEnvValue` in [`install.ps1`](../../install.ps1)).
Compose decides what that text means, so handing it the same text is the one way to keep the
key whatever the passphrase holds. A key that is new in a run is written the way every
earlier installer wrote it, so passing the same `--vault-key` again still resolves the same
key. `install.ps1` also no longer trims a quote that ends the passphrase.

**If you are affected** (a custom passphrase containing `"`, and the installer was re-run
before this fix): re-run the installer once with `--vault-key='<your passphrase>'`
(`-VaultKey` on Windows). That writes the line the first install wrote. Secrets stored while
the changed key was in use have to be entered again.

### Installers and the GCP provisioner (leftovers of #1400)

- **A re-run no longer takes the project's own Keycloak for a port conflict.** The port check
  (`port_owned_by_project` in [`install.sh`](../../install.sh), `Test-PortOwnedByProject` in
  [`install.ps1`](../../install.ps1)) still selected this project's containers with
  `docker ps --filter publish=<host port>`. Docker documents that filter as matching the
  container-side port, so Keycloak (published 8180 -> 8080) did not count as the project's and
  its port read as taken by someone else. Both now read each container's bindings with
  `docker port` and match the host port on any address, as #1400 already did for the credential
  gates. `InstallerReleaseRefTest` runs the bash function against a stubbed `docker` that answers
  the publish filter the documented way, and the PowerShell matcher (`Test-HostPortBinding`)
  against sample bindings.
- **`gcp/provision-vm.sh` refuses `--https` together with `--open-access`.** Flags apply in order,
  so a later `--open-access` turned auth off again, and the `--https` startup script enables nginx
  on 443 only once the Keycloak client is restricted: the VM came up with nothing reachable.

### CI: publishing credentials and bot tokens move to environments

A repository secret is handed to every workflow run on every branch, and a run executes the
workflow file of its own branch, so the conditions a workflow puts in front of publishing
cannot protect the credentials it publishes with. Every job that reads a registry credential
or a bot PAT now names a GitHub environment (`release`, `repo-automation`, `auto-approve`),
whose secrets reach a job only on a ref the environment allows:
`docker` and `preflight-push` in [`ci.yml`](../../.github/workflows/ci.yml), `certify` in
[`redhat-certify.yml`](../../.github/workflows/redhat-certify.yml), `bump` in
[`post-release.yml`](../../.github/workflows/post-release.yml), `collate` in
[`changelog-collate.yml`](../../.github/workflows/changelog-collate.yml) and
`check-base-image` in [`base-image-check.yml`](../../.github/workflows/base-image-check.yml).

[`auto-approve-copilot.yml`](../../.github/workflows/auto-approve-copilot.yml) is now
triggered by `workflow_run` alone, which always executes `main`'s copy of the file. A
submitted review reaches it through the new
[`auto-approve-review-signal.yml`](../../.github/workflows/auto-approve-review-signal.yml),
which holds no secret, no permission and no logic. The workflow is inert upstream today (no
bot login is configured); the change is what makes its documented design hold if it is
turned on.

**Completing this takes repository settings.** An administrator creates the environments with
their branch policies and moves the secrets into them. The settings and their order are in
[Release Versioning → Environments](../release-versioning.md#environments), including the
tag ruleset that restricts who may create a release tag.
[`WorkflowSecretEnvironmentTest`](../../src/test/java/ai/labs/eddi/deploy/WorkflowSecretEnvironmentTest.java)
fails the build when a job reads one of these secrets without naming its environment, when a
workflow reads a secret the test does not know, or when the auto-approve workflow gains
another trigger.

### CI: smaller gaps in the same files

- **Secret scanning covers merge commits.** A merge commit's own content (a conflict resolved by
  hand, a file added while merging `main` in) appears in no other commit's diff, and the gitleaks
  job read only `git log -p --no-merges`. A second pass now scans the merge commits of the same
  range with `--remerge-diff`, which shows only what the merge itself added; a clean merge shows
  nothing, so `main`'s history is not rescanned. gitleaks exits 0 when git rejects a log option,
  so the options are tried on `git log` first and a failure fails the job.
  git prints no `--remerge-diff` patch for an octopus merge (three or more parents), so the job
  fails on any such commit in the range instead of accepting an empty scan.
- **The Red Hat catalog publish checks the release signature.** `redhat-certify.yml` now reads
  the release tag's digest once, runs `cosign verify` on that digest against `ci.yml` on that
  release tag, and pulls, checks and pushes by that digest. The attempt's own
  `<version>-<release>` tag is pushed and compared first; the customer-facing `<version>` tag
  only after.
- **Slack reports every failing gate.** `notify-slack` did not list `e2e-operator`,
  `openapi-snapshot`, `e2e-gate`, `codeql-ui`, `trivy-image` or `release`. When one of
  them failed alone, `docker` was skipped rather than failed and the run was graded "Build
  Passed", so a red `main` sent no message. A failure of any of them now reports under the
  existing lines (green branch builds stay silent, as before).
- **Secret scanning ignores inline `gitleaks:allow` comments** (#1545 review). gitleaks skips a
  line that carries one, and the job's rule is that a change cannot allowlist its own finding.
  Both scans now pass `--ignore-gitleaks-allow`
  (a root flag of the pinned gitleaks 8.30.1). Only new commits are scanned, so the existing
  inline comments in `mask-credentials.test.ts` change nothing until those lines are edited;
  a finding there then needs a `.gitleaksignore` fingerprint on `main` or a rewritten fixture.
  `BuildQualityGatesTest` and `CiControlPinsTest` pin the flag on both scans.
- **The Slack item covers #1545's other finding:** a failed Trivy Image Scan is folded into the
  Vuln Scan line and so into the overall result.
- **Pinned.** [`CiControlPinsTest`](../../src/test/java/ai/labs/eddi/deploy/CiControlPinsTest.java)
  fails when the merge-commit scan or its option check is dropped, when the Red Hat publish
  reads the tag a second time or pushes before verifying, or when `notify-slack` stops
  grading a job that gates `docker`.

### Docs and manifests

- `k8s/overlays/nats/kustomization.yaml`: the `nats-auth` command in its header now passes
  `-n eddi`. Without it the Secret landed in the context's current namespace and the NATS
  pods never started; `docs/kubernetes.md` already had the flag.
- `docs/getting-started.md` said re-running "the installer" repairs a Keycloak realm
  imported from 6.1–6.4. Only `install.sh` does; it now says so and points Windows users at
  the repair script.

### Leftovers of other merged pull requests

- **Operator upgrade E2E pins the previous release by digest** (#1549 review).
  [`previous-release.json`](../../ui/manager/e2e/operator/previous-release.json) names
  `labsai/eddi:6.7.1@sha256:3f2a38d1...`, the multi-arch index digest Docker Hub reports for the tag,
  so a re-pushed or removed tag cannot change or fail the gate unnoticed;
  [`release-versioning.md`](../release-versioning.md) says to bump the tag and the digest together.
  The spec compares `docker inspect .Config.Image` with this string, which the first CI run of the
  Operator E2E job confirms.
- **Security-gaps plan, review round** (#1523 review), in
  [`planning/security-gaps-plan.md`](../../planning/security-gaps-plan.md): the canary helper
  neutralises frame-shaped text in the composed system message and appends exactly one frame at its
  end, the only one the detector accepts; the `call` scope is one random value per `LlmTask`
  execution, not per model call; and the threat model for changes to the approval config is listed
  as undecided, with its options.
- **The gitleaks fixtures entry of 2026-11-18** now describes the sixth `.gitleaksignore` entry (#1487)
  and that #1487 merged without the literal (#1480 review). The entry itself stays: a pull request
  from a branch that still contains its commit would need it.
- **NATS TLS under jnats 2.27** (#1557 review), in [`clustering.md`](../clustering.md): with
  `eddi.nats.tls.verify-hostname=true`, jnats' own host name check now applies on top of
  `ServerNameTrustManager`. The certificate must also name the host the client dialled, a server
  discovered from the cluster's INFO is checked against the name of the server that reported it,
  and one learned through a seed given as an IP address has no name and is refused with an error.
  The page now says so and tells operators to list every node by name. This was read from the
  `SocketDataPort` and `NatsConnection` bytecode of jnats 2.27.0, not run against a TLS cluster
  with per-node certificates. EDDI does not expose jnats' `tlsServerName` or
  `tlsVerifyDiscoveredByIp`.

### What's next

- Chart 3.0.0 serves two reader generations. `eddi.propertyValue` escapes for SmallRye Config 4
  (images after 6.7.1); on the default `appVersion` 6.6.0 a credential holding `$$` or `\$`, or a
  backslash together with `${`, still reaches EDDI changed. Keeping the SmallRye 3 escaping until
  a Quarkus 4 image is the default, or choosing the escaping from the image tag, are the open
  alternatives.
- To complete the environment change once this is on `main`, an administrator creates the three
  environments, moves the secrets, adds and activates the tag ruleset, then deletes the
  repository-level copies, in the order [Release Versioning → Environments](../release-versioning.md#environments) gives.
- Outside this change: the `eddi` CLI wrappers with an install directory whose path contains a
  space, a counterpart in `install.ps1` to `install.sh`'s Keycloak identity-scope repair (the docs
  point Windows users at the repair script), and how the `mcp-sidecar` image build obtains its npm
  dependencies. For approvals that predate later commits, an administrator enables *Dismiss stale
  pull request approvals* on `main`; it applies to the bot's approvals and a human's alike.
- Review follow-up: the EDDI pod template also carries `checksum/postgres-secret` (the generated
  PostgreSQL Secret), so a chart-only upgrade rolls EDDI onto a corrected credential; the
  Red Hat certify job re-compares the attempt tag with the verified digest right before it hands
  the tag to Preflight; and the environments cutover activates the tag ruleset before it deletes
  the repository-level secrets.
- Review follow-up: both installers pass the Compose service a port is wanted for, so a port held by
  another service of the project (Keycloak on 8180) is no longer accepted as reuse for `--mongo-port=8180`;
  `install.sh` un-exports an inherited `EDDI_VAULT_MASTER_KEY` when the key comes from `.env`, so an empty
  exported variable cannot override it in Compose; the NATS failover and manual-secrets-file docs were corrected.

```decision-log
| 2026-12-08 | The Helm chart goes from 2.14.4 to 3.0.0, not 2.15.0 | An unchanged values file with OIDC or an Ingress can stop rendering (no `ingress.tls`) or lose agent calls to private addresses (SSRF protection on), and any values file with a pre-escaped PostgreSQL credential fails its logins. 2.15.0 never shipped; Chart.yaml and upgrading-from-6.5.md name the values that fix each break |
| 2026-12-08 | Publishing credentials and bot PATs are environment secrets; every job that reads one names its environment | A repository secret reaches any branch's copy of a workflow, so in-file conditions cannot protect it. `WorkflowSecretEnvironmentTest` pins the workflow half; the environments and their branch policies are repository settings (release-versioning.md, "Environments") |
| 2026-12-12 | `eddi.propertyValue` escapes for SmallRye Config 4, and only a value holding `${` | Quarkus 4 (#1583) brought SmallRye Config 4.2, which expands only a value holding `${` and reads every other value as written; the SmallRye 3 escaping left a backslash before every `$`. No spelling reads back the same under both versions, so images up to 6.7.1 keep changing `$$`, `\$` and a backslash next to `${` |
| 2026-12-08 | The installers never decode the stored vault key line; a re-run writes it back verbatim | Compose's .env quoting rules (escapes and `$` expansion in double quotes) decide what the line means. Decoding and re-encoding it changed a passphrase containing `"` on every re-run |
```
