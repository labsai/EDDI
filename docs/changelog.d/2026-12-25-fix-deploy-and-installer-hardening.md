## Deployment files, installers and approvals: current images and stricter defaults (2026-12-25)

**Repo:** EDDI. **Branch:** `fix/service-images-and-installer-checks`.

### What to do after upgrading

| If you run | Do this |
|---|---|
| An install made by `install.ps1` or `install.sh`, above all in a folder outside your home such as `C:\eddi` | Run the current installer's repair mode: `.\install.ps1 -RepairPermissions -EddiDir <folder>` or `EDDI_DIR=<folder> bash install.sh --repair-permissions`. It changes permissions only, no setting. `eddi update` does not do this |
| The Keycloak overlay | Back up the Keycloak volume first, as for every Keycloak upgrade. Then run `eddi update`. Without the installer, take the new compose files and run `docker compose -f docker-compose.yml -f docker-compose.auth.yml pull`, then the same command with `up -d` in place of `pull` (name every `-f` file you started with). Keycloak 26.8.4 upgrades its database by itself |
| The Helm chart with `keycloak.enabled` | Upgrade to chart 3.3.2. If your values set `keycloak.image`, update `tag` and `digest` together (the digest wins) |
| The monitoring overlay | Grafana goes from 11 to 13.4.1 and upgrades its volume by itself. An older Grafana cannot read the volume afterwards, so back it up if you keep dashboards of your own in it |
| The Open WebUI demo | Open WebUI goes from 0.6.5 to 0.14.3. The same applies to its volume |
| An `.env` whose vault key contains `$` or a backslash | Nothing breaks. The installer now warns; [Vault passphrase characters](../secrets-vault.md#vault-passphrase-characters) has the three steps to a stronger key |

### What changed

- **Install folder** ([Install Folder Permissions](../security.md#install-folder-permissions)). Both installers make sure that only the installing user (and the machine's administrators) can change the folder that holds the `eddi` command. A new folder is created that way; an EDDI folder that is open to others is repaired, with a list of files to look through. Where a repair could be wrong (another owner, a link in an open folder, files that are not from EDDI, a parent folder others can rename), the installer stops before changing anything and prints the command to run. Permissions are compared by SID, so this works on every Windows language. `eddi.cmd` no longer starts programs from the current folder.
- **Repairing an earlier install.** `--repair-permissions` / `-RepairPermissions` runs only this folder check, without Docker or the network, and ends with an error when the folder is not fully protected afterwards. On Linux and macOS the check also repairs EDDI's own files in a folder that has no `.eddi-config` yet, looks again before it reports success, and warns when a folder above can be changed by other accounts. The Windows commands that the installer and the documentation show now also remove rules that name other accounts.
- **Vault passphrase.** The prompt says which characters it accepts before it asks: at least 16, and no `$` or backslash, which Docker Compose changes. `EDDI_VAULT_KEY` passes the key of a new installation without showing it in the process list. `--vault-key` and `-VaultKey` work as before and print a hint. A key that is already stored is never rewritten. An `EDDI_VAULT_MASTER_KEY` exported in the calling shell no longer replaces the one in `.env` for the first start.
- **Files beside the installer.** A compose file that happens to lie next to the installer is no longer used instead of the checked download; the installer says so. `--local` still uses them, and `EDDI_LOCAL_FILES=true` does for an offline install. The checksum list is fetched right before the first download, so an install that needs no download needs no list, and the images already on the machine are used when they cannot be pulled.
- **GCP provisioning** installs a pinned `cosign` on the VM and checks the signature of the release's `SHA256SUMS` before running `install.sh`. The updates on that VM check it too, also when it started from a branch or an older release. `EDDI_ALLOW_UNVERIFIED_INSTALLER=true` covers old releases without a usable list, not a missing signature of a newer one. `create` no longer reports a finished setup when EDDI did not become ready in time; it says what to check and exits with an error.
- **Python helpers in `install.sh`** run isolated (`python3 -I`), so modules in the current folder are not loaded.
- **Keycloak 26.8.4** everywhere, pinned by digest. A new weekly workflow, [`keycloak-release-check.yml`](../../.github/workflows/keycloak-release-check.yml), keeps one issue open while a newer patch release exists, and refreshes its text when the pinned version changes. **Grafana 13.4.1** and **Open WebUI 0.14.3** are pinned by digest as well.
- **Automated approvals.** `auto-approve-copilot.yml` withdraws its own approval when a pull request has newer commits, before any other check, judged by the head it reads at that moment; a failure turns the run red and never leads to an approval. Reviews by people are not touched. `vercel.json` counts as a deploy file.
- **MCP sidecar example.** The text said that the sidecar is contained; it can call EDDI's API over the shared network. The example and [its page](../mcp-client.md) now say so and show the command that adds authentication.
- **Rule-based sample agent.** The step that asks for an API key said the key is encrypted. It now says that the key stays in the conversation's stored data.
- **Release documentation.** [Environments](../release-versioning.md#environments) gained the steps for issuing new credentials when moving them, and for `METRICS_PAT` and the default workflow token.

### Design decisions

- **Repair first, refuse only when unsure.** The checks all run before the first change, so a refusal leaves the folder exactly as it was. Only the installer's own content is looked at, so `EDDI_DIR=$HOME` keeps working.
- **The folder stays readable on Linux.** The containers read the mounted files as other users; mode 700 would stop them.
- **The stored vault key is not re-encoded.** Writing it differently would make it another key, and the secrets stored with it unreadable.
- **`EDDI_VAULT_KEY` does not replace a stored key**, and the installer says so. A variable left in a profile must not change the key of a working installation; `--vault-key` is the explicit way.
