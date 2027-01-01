## Deployment files: generated MongoDB root password, NATS passwords off the command line, image signatures (2027-01-01)

**Repo:** EDDI — **Branch:** `fix/deployment-artifact-hardening`

Findings of the security review of 2027-01-01 in the installers, compose files, workflows and a Kubernetes example.

- **MongoDB root password.** An install with sign-in on still ran MongoDB with the public root login
  `eddi`/`changeme` on the host's loopback port, so every local account had the database. Both installers now generate
  the password. For an existing volume, `eddi update` writes one to `.env` and `mongodb-app-user` changes it in the
  database. With sign-in on and the default in place, `bind-guard` warns, and refuses a non-loopback `EDDI_BIND`. An installer
  re-run also keeps a root login set by hand in `.env`, which it used to drop.
- **NATS in `docker-compose.cluster.yml`.** The password was a `--pass` argument, which `ps` shows to every local account.
  `docker/cluster/nats.conf` now reads it from the environment. Routes authenticate too, with the new required
  `NATS_ROUTE_PASSWORD`. The Kubernetes component's `--routes` argument moved into its config the same way.
- **Maintenance bots.** `gh pr list --head` also matches pull requests from forks, so a fork branch named like a bot's
  stopped the changelog collator, the post-release bump and the base-image check. They now count only pull requests from this
  repository.
- **Image signature.** With `cosign` installed, both installers and `eddi update` verify the image's digest against the
  release workflow and pull that digest. Before, only the compose files were checked.
- **`eddi update` on Windows with `cosign`.** The check of the checksum list was always refused under Windows PowerShell 5.1, which
  treats cosign's success message on stderr as an error. Fixed.
- **`k8s/examples/postgres-ha`.** The example, the `production` component and the docs now say that the API is open until an
  identity provider is added.

**Decisions.** The new MongoDB password is recorded in `.env` before the database changes, not after: the service tries the
configured password and then the old default, so an interruption at any point is repaired by the next start, while the other
order could lose the only copy. `bind-guard` follows `keycloak-guard`: the default is tolerated, with a warning, on loopback.
Refusing it there too would stop every existing install with sign-in at its next update, because the installed `eddi` command
is older than the fix. The Kubernetes example is documented instead of changed, because adding Keycloak to it would change running
deployments. No server was started for these changes: the rotation, the guard and the updates are tested with stubs, and the NATS
configuration was checked against the source of nats-server 2.11.17.

Upgrade steps: [Upgrading from 6.5](../upgrading-from-6.5.md#deployment-files-installer-and-helm-chart).
