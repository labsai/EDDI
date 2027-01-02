## Deployment files: generated MongoDB root password, NATS passwords off the command line, image signatures (2027-01-01)

**Repo:** EDDI — **Branch:** `fix/deployment-artifact-hardening`

Findings of the security review of 2027-01-01 in the installers, compose files, workflows and a Kubernetes example.

- **MongoDB root password.** An install with sign-in on still ran MongoDB with the public root login
  `eddi`/`changeme` on the host's loopback port, so every local account had the database. Both installers now generate
  the password. For an existing volume, `eddi update` writes one to `.env` (keeping the previous file) and `mongodb-app-user`
  changes it in the database. With sign-in on and the default in place, `bind-guard` warns, and refuses a non-loopback
  `EDDI_BIND`. An installer re-run keeps a root login set by hand in `.env` exactly as written; it used to drop it.
- **The password cannot get lost.** `mongodb-app-user` keeps a copy in the database volume and tries it when `.env` has no
  password or another one. An unreachable database is now reported as such, and a failed `eddi` start names the log to read.
- **GCP VMs.** Their startup script runs the `install.sh` of the release they were created with at every boot, and an older one
  would delete the password. `eddi update` and the installer check that and refuse, and `provision-vm.sh update` now
  moves the startup script to the new release. Before, a reboot also undid the update. It asks for a full release, and for
  `--eddi-branch=main` with a build of `main`.
- **NATS in `docker-compose.cluster.yml`.** The password was a `--pass` argument, which `ps` shows to every local account.
  `docker/cluster/nats.conf` now reads it from the environment. Routes authenticate too, with the new required
  `NATS_ROUTE_PASSWORD`. The Kubernetes component's `--routes` argument moved into its config the same way.
- **Maintenance bots.** `gh pr list --head` also matches pull requests from forks, so a fork branch named like a bot's
  stopped the changelog collator, the post-release bump and the base-image check. They now count only pull requests from this
  repository.
- **Image signature.** With `cosign` installed, both installers and `eddi update` verify the image's digest against the
  release workflow and pull that digest. Before, only the compose files were checked. `latest` is resolved to the release the
  files come from, so a release that is still being published does not stop an update.
- **`eddi update` on Windows with `cosign`.** The check of the checksum list was always refused under Windows PowerShell 5.1, which
  treats cosign's success message on stderr as an error. Fixed.
- **`k8s/examples/postgres-ha`.** The example, the `production` component and the docs now say that the API is open until an
  identity provider is added.

**Decisions.** The new MongoDB password is recorded in `.env` and in the volume before the database changes, not after: an
interruption at any point is then repaired by the next start, while the other order could lose the only copy. The copy lives in the
database volume and not in the install folder, because the service that needs it can read it there, it survives a deleted folder,
and it opens nothing that the database files next to it do not. `bind-guard` follows `keycloak-guard`: the default is tolerated, with a
warning, on loopback. The Kubernetes example is documented instead of changed, because adding Keycloak to it would change running
deployments. The Manager does not show the `changeme` warning: EDDI does not know the root password, and should not.

The rotation was run against a real MongoDB 7.0.43 and both NATS configurations against the pinned NATS 2.11.17.

Upgrade steps: [Upgrading from 6.5](../upgrading-from-6.5.md#deployment-files-installer-and-helm-chart).
