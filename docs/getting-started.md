# Getting started

[![Version](https://img.shields.io/github/v/release/labsai/EDDI?label=version&color=blue)](https://github.com/labsai/EDDI/releases)

Welcome to **EDDI**!

This article will help you to get started with **EDDI**.

## What You're Installing

EDDI is a **middleware orchestration service** for conversational AI. When you run EDDI, you're starting:

1. **The EDDI Service**: A Java/Quarkus application that exposes REST APIs for agent management and conversations
2. **A database**: MongoDB (default) or PostgreSQL, storing agent configurations, workflows, and conversation history
3. **The Manager dashboard**: A web UI bundled into the same service — no separate deployment. `http://localhost:7070/` redirects to the `/welcome` chooser, the admin dashboard is at `/manage`, and `/workforce` is the group-conversation workspace

Once running, you can:

- Create and configure agents through the API or dashboard
- Integrate agents into your applications via REST API
- Connect to LLM services (OpenAI, Claude, Gemini, etc.)
- Build complex conversation flows with behavior rules
- Call external APIs from your agent logic

## Verifying It Works

Whichever option you pick below, these three checks tell you the install
succeeded. The first two are the ones CI's smoke test runs against every
published image, so if they pass, the service is genuinely up — not merely
listening.

```bash
# 1. Readiness — the only check that also proves the database is reachable
curl -sf http://localhost:7070/q/health/ready
# → {"status":"UP","checks":[...]}

# 2. The REST API is serving its own contract
curl -sf -o /dev/null -w '%{http_code}' http://localhost:7070/openapi
# → 200

# 3. No agents yet — an empty list is the correct answer on a fresh install
curl -sf http://localhost:7070/agentstore/agents/descriptors
# → []
```

Step 3 assumes authentication is off, which is the default
(`quarkus.oidc.tenant-enabled=false`). If you chose Keycloak in the install
wizard, that call returns `401` until you send a bearer token — a `401` there
still means the service is healthy. Steps 1 and 2 are always unauthenticated.

If step 1 returns `DOWN` or refuses the connection, the service is running but
the database is not — check `docker compose logs eddi`. A fresh install has **no
agents deployed**; see [Creating your first Agent](creating-your-first-agent/README.md)
or activate the Platform Operator at `/manage/operator`.

## Installation Options

### Option 0 - One-Command Install (Recommended)

**Linux / macOS / WSL2:**

```bash
curl -fsSL https://raw.githubusercontent.com/labsai/EDDI/main/install.sh | bash
```

**Windows (PowerShell):**

```powershell
Invoke-WebRequest -UseBasicParsing -Uri "https://raw.githubusercontent.com/labsai/EDDI/main/install.ps1" -OutFile "install.ps1"
Unblock-File .\install.ps1
.\install.ps1
```

The wizard guides you through choosing a database (MongoDB or PostgreSQL), optional authentication (Keycloak), and monitoring (Grafana). EDDI starts with no agents deployed — to create your first one, activate the **Platform Operator** at `/manage/operator` and describe the agent you want, or fill in the form-based wizard at `/manage/agents/wizard`.

#### Installer options

The one-line install pipes the script into `bash` and keeps no copy. To pass options, download it first:

```bash
curl -fsSL https://raw.githubusercontent.com/labsai/EDDI/main/install.sh -o install.sh
```

```bash
bash install.sh --defaults                 # All defaults, no prompts
bash install.sh --db=postgres --with-auth  # PostgreSQL + Keycloak
bash install.sh --full                     # Everything enabled (PostgreSQL + auth + monitoring)
bash install.sh --local                    # Build Docker image from local source
bash install.sh --eddi-version=6.5.0       # Pin a release (image and compose files from its tag)
bash install.sh --dry-run                  # Show the image tag and the git ref the files come from
bash install.sh --repair-permissions       # Only repair who can change the install folder
```

PowerShell equivalents (`install.ps1`):

```powershell
.\install.ps1 -Defaults                    # All defaults, no prompts
.\install.ps1 -Database postgres -WithAuth # PostgreSQL + Keycloak
.\install.ps1 -Full                        # Everything enabled
.\install.ps1 -Local                       # Build Docker image from local source (run from a repo checkout, after .\mvnw.cmd package -DskipTests)
.\install.ps1 -DryRun                      # Show what would be done
.\install.ps1 -RepairPermissions           # Only repair who can change the install folder
```

The install folder is `~/.eddi`; `EDDI_DIR` (bash) or `-EddiDir` (PowerShell) chooses another
one. The installer makes sure that only you can change it, repairs an earlier install that is
open to other accounts, and tells you what to do where it cannot
([Install Folder Permissions](security.md#install-folder-permissions)).

The installer downloads the released compose files and checks them, also when files of the same
name lie beside it. For an offline install, or to use your own copies with a published image, set
`EDDI_LOCAL_FILES=true`; `--local` does so by itself. When every file it needs lies beside the
installer, it downloads neither files nor the checksum list; a file that is missing there is
downloaded and checked. Offline, the Docker images must have been pulled on this machine before: the
installer then says that it could not pull them and starts the ones it has.

With the default `latest` image, the compose files are downloaded from the newest
release's tag (looked up through the GitHub API), not from `main`. The wizard
generates a unique vault encryption key for secret management.

The `--local` flag is for contributors testing pre-release builds:

```bash
./mvnw package -DskipTests    # Build the Java app
bash install.sh --local        # Build Docker image + start containers
```

#### Updating

The installer creates an `eddi` CLI wrapper (`start`, `stop`, `restart`, `status`,
`logs`, `update`, `uninstall`). To update:

```bash
eddi update
```

This refreshes the compose files, pulls the image and restarts the containers. Which image it pulls is the `EDDI_VERSION` stored in `.env`: an install on `latest` moves to the newest release (it works even when the same tag was re-published, because Docker checks the remote digest), while an install pinned with `--eddi-version=6.5.0` stays on that version. To change the target:

```bash
eddi update --eddi-version=latest   # follow the newest release
eddi update --eddi-version=6.7.0    # pin a specific release
```

> **Upgrading across releases?** Read the upgrade guide first: [Upgrading from 6.5](upgrading-from-6.5.md) covers a 6.5 deployment moving to 6.6 or 6.7, and [Upgrading from 6.4](upgrading-from-6.4.md) lists what an existing deployment must change, because several defaults now fail closed (a Keycloak realm imported from 6.1–6.4 needs a repair that re-running `install.sh` applies; `install.ps1` and `eddi update` do not, so on Windows run the repair script the guide links to). A database that comes from EDDI 5 starts with [Upgrading from 5.x](upgrading-from-5x.md).

> **`eddi` command not found?** The CLI lives at `~/.eddi/eddi` (Linux/macOS) or `~/.eddi/eddi.cmd` (Windows). Either restart your terminal so the PATH takes effect, or use the full path:
>
> ```bash
> # Linux / macOS
> ~/.eddi/eddi update
>
> # Windows (PowerShell)
> & "$HOME\.eddi\eddi.cmd" update
> ```

If the `eddi` CLI isn't available, you can pull and restart by hand from your install directory (`~/.eddi` by default). This is **not** equivalent to `eddi update`: it does not refresh the compose files or the monitoring assets, so across releases it can run a new image against an older configuration. Use it to re-pull the same version; to move to another release, restore the CLI by re-running the installer.

```bash
cd ~/.eddi
docker compose --env-file .env -f docker-compose.yml pull
docker compose --env-file .env -f docker-compose.yml up -d
```

Adjust the `-f` flags to match your setup (e.g. add `-f docker-compose.auth.yml` if using Keycloak).

### Option 1 - EDDI with Docker (Manual)

There are two ways to run **EDDI** under Docker: with **Docker Compose**, or by launching the containers manually.

> **Prerequisite:** a working Docker installation — see the [Docker documentation](https://docs.docker.com/learn/). Compose v2 ships as the `docker compose` subcommand; the standalone `docker-compose` binary is end-of-life and is not used here.

### Use Docker Compose (recommended)

1. Download [`docker-compose.yml`](https://github.com/labsai/EDDI/blob/main/docker-compose.yml) from GitHub, into an empty directory
2. Start it:

   ```bash
   docker compose up
   ```

### Launch the containers manually

The image runs in production mode, and in production mode EDDI **refuses to
start without authentication** unless you opt out explicitly. A bare
`docker run labsai/eddi` therefore exits during startup — `AuthStartupGuard`
stops it because OIDC is off, and `HighValueSurfaceGuard` separately requires an
opt-in for the MCP endpoint and the secrets vault. The commands below make the
same three opt-outs the bundled `docker-compose.yml` makes, and bind the port to
`127.0.0.1` so the unauthenticated instance is reachable from this machine only.

1.  Create a shared network

    ```bash
    docker network create eddi-network
    ```

2.  Start a `MongoDB` instance. The container must be named `mongodb`: the
    image's default connection string is `mongodb://mongodb:27017/eddi`.

    ```bash
    docker run --name mongodb --network=eddi-network -d mongo:7.0.43
    ```

3.  Start **EDDI**:

    ```bash
    docker run --name eddi --network=eddi-network -p 127.0.0.1:7070:7070 \
      -e EDDI_SECURITY_ALLOW_UNAUTHENTICATED=true \
      -e EDDI_MCP_ALLOW_UNAUTHENTICATED=true \
      -e EDDI_SECRETSTORE_ALLOW_UNAUTHENTICATED=true \
      -e EDDI_VAULT_MASTER_KEY='replace-with-a-long-random-passphrase' \
      -d labsai/eddi:latest
    ```

> **Warning — local use only.** With these three flags every endpoint, including
> agent administration, the MCP server and the secrets vault, answers without a
> token. Keep the `127.0.0.1:` bind. For anything other people can reach, turn
> authentication on instead (`QUARKUS_OIDC_TENANT_ENABLED=true` plus the OIDC
> settings in the [Configuration Reference](configuration-reference.md), and drop
> the three `ALLOW_UNAUTHENTICATED` flags) — see [Security](security.md).
>
> Keep `EDDI_VAULT_MASTER_KEY` stable: secrets stored in the vault are encrypted
> with a key derived from it, and a different passphrase on the next start cannot
> decrypt them. Without the variable EDDI still starts, but the vault is
> disabled. For anything you keep, pin a release tag (for example
> `labsai/eddi:6.7.1`; the [releases page](https://github.com/labsai/EDDI/releases)
> lists the newest) instead of `latest`.
>
> To use a MongoDB that requires a password, pass the full connection string:
> `-e MONGODB_CONNECTIONSTRING='mongodb://user:pass@host:27017/eddi?authSource=admin'`.

## Option 2 - Deploy on Kubernetes

EDDI runs natively on any Kubernetes cluster (minikube, kind, GKE, EKS, AKS).

**Quickstart (all-in-one):**

```bash
kubectl apply -f https://raw.githubusercontent.com/labsai/EDDI/main/k8s/quickstart.yaml
```

The manifest deploys EDDI with an **empty** vault master key, so it starts but
cannot encrypt secrets. Generate the key next. `create-secrets.sh` lives in the
repository, so this step needs a checkout:

```bash
git clone https://github.com/labsai/EDDI.git && cd EDDI
bash k8s/create-secrets.sh --auto
kubectl rollout restart deployment/eddi -n eddi
```

Without a checkout, do the same thing by hand — EDDI reads secrets from a
mounted *file*, not environment variables, because env is readable through
`/proc/<pid>/environ` and leaks into crash dumps:

```bash
set -euo pipefail

# mktemp gives an unpredictable name created 0600, so another local user
# cannot pre-create the path or point it at a symlink.
secrets_file=$(mktemp "${TMPDIR:-/tmp}/eddi-secrets.XXXXXX")
trap 'shred -u "$secrets_file" 2>/dev/null || rm -f "$secrets_file"' EXIT

# Fail closed: an empty key would create a Secret that silently leaves the
# vault inert and secrets in plaintext.
key=$(openssl rand -base64 24)
[ -n "$key" ] || { echo "vault key generation failed" >&2; exit 1; }
printf 'eddi.vault.master-key=%s\n' "$key" > "$secrets_file"

# The Secret key must be named application-secrets.properties — that is the
# filename the Deployment mounts. A bare temp path would name it otherwise.
kubectl create secret generic eddi-secrets \
  --namespace=eddi \
  --from-file=application-secrets.properties="$secrets_file"

kubectl rollout restart deployment/eddi -n eddi
```

**Using Kustomize overlays:**

```bash
kubectl apply -k k8s/overlays/mongodb/    # MongoDB backend
kubectl apply -k k8s/overlays/postgres/   # PostgreSQL backend
```

Both need their Secrets first — the vault key (`bash k8s/create-secrets.sh`) and
the database credentials, which are not shipped; the
[Kubernetes Deployment Guide](kubernetes.md) has the commands.

**Using Helm:**

```bash
helm install eddi ./helm/eddi \
  --set eddi.vaultMasterKey="$(openssl rand -base64 24)" \
  --set mongodb.rootPassword="$(openssl rand -base64 24)" \
  --set eddi.security.allowUnauthenticatedMcp=true \
  --set eddi.security.allowUnauthenticatedSecretStore=true \
  --namespace eddi --create-namespace
```

That is the local, port-forward-only shape (no OIDC); the chart refuses to render
without each of those values. Enable OIDC for anything others can reach.

See the [Kubernetes Deployment Guide](kubernetes.md) for full details including auth, monitoring, NATS, Ingress, and production hardening.

## Option 3 - Run from Source

#### _Prerequisites:_

- Java 25
- MongoDB ≥ 6.0 (or PostgreSQL)
- Docker, if you want Dev Services to start MongoDB for you (PostgreSQL has no Dev Service; start it yourself and use the `postgres` profile)

No local Maven install is needed — the repository ships the Maven wrapper
(`./mvnw`, or `.\mvnw.cmd` on Windows), which downloads the pinned version on
first use.

### How to run the project

Setup a local MongoDB (≥ 6.0) or PostgreSQL instance.

> **Note:** If no database instance is available, Quarkus Dev Services will try to start a MongoDB container automatically (requires Docker running on the host).

On a terminal, under project root folder, run the following command:

```shell
./mvnw compile quarkus:dev '-Djvm.args=--add-modules=jdk.incubator.vector'
```

The API is then on [http://localhost:7070](http://localhost:7070) and the Quarkus
Dev UI on [http://localhost:7070/q/dev-ui](http://localhost:7070/q/dev-ui). Dev mode
starts with authentication off — the guards described above only apply in
production mode.

> **The Manager dashboard is not built in dev mode.** `compile` and
> `quarkus:dev` never run the UI build, so `/manage` only works if an earlier
> `./mvnw package` (without `-DskipUi=true`) left the built UI in
> `target/classes`. For dashboard work, run `npm run dev` in `ui/manager`
> instead: it serves the Manager on port 3000 and proxies API calls to the
> backend on 7070.

### Build App & Docker image

```bash
./mvnw clean package -DskipTests
docker build -f src/main/docker/Dockerfile -t labsai/eddi:local .
```

This is the Dockerfile CI builds. `-Dquarkus.container-image.build=true` does not work here: the Quarkus Docker extension looks for `src/main/docker/Dockerfile.jvm`, which does not exist.

### Download from Docker hub registry

```bash
docker pull labsai/eddi
```

[https://hub.docker.com/r/labsai/eddi](https://hub.docker.com/r/labsai/eddi)

### Run Docker image

For production, launch a standalone MongoDB and then start an EDDI instance as defined in `docker-compose.yml`

```bash
docker compose up
```

For development, use

```bash
docker compose -f docker-compose.yml -f docker-compose.local.yml up
```

For integration testing run

```bash
./mvnw verify -DskipITs=false
```

This uses Testcontainers to automatically start EDDI + MongoDB/PostgreSQL in Docker containers for E2E testing. Requires Docker to be running.
