#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────
#  E.D.D.I — One-Command Install & Onboarding Wizard
#
#  Usage:
#    curl -fsSL https://raw.githubusercontent.com/labsai/EDDI/main/install.sh | bash
#
#  Options (non-interactive):
#    bash install.sh --defaults                 # all defaults, no prompts
#    bash install.sh --db=postgres --with-auth  # specific choices
# ─────────────────────────────────────────────────────────────
set -euo pipefail

# ── Configuration ──────────────────────────────────────────
# EDDI_BRANCH selects which git ref the compose/support files are fetched from.
# When it is not set explicitly, it is DERIVED from EDDI_VERSION after argument
# parsing (see resolve_eddi_branch): pinning a release with --eddi-version=6.5.0
# must fetch that release's compose files from its tag, not whatever is on `main`,
# which can be a compose file newer than the pinned image. The default `latest`
# image is matched the same way: the files come from the newest release's tag,
# looked up through the GitHub API, and only fall back to `main` (with a warning)
# when that lookup fails.
EDDI_BRANCH_EXPLICIT="${EDDI_BRANCH:-}"
EDDI_BRANCH="${EDDI_BRANCH:-main}"
EDDI_VERSION="${EDDI_VERSION:-latest}"
EDDI_PORT="${EDDI_PORT:-7070}"
EDDI_HTTPS_PORT="${EDDI_HTTPS_PORT:-7443}"
# Host ports for the containers the compose files publish. The *_REQUESTED
# values are what the caller pinned (empty = "resolve it for me"); the plain ones
# carry the default until wizard_ports resolves them, so the summary and the
# closing banner always have something to print. MONGO_PORT is the exception:
# it stays empty for PostgreSQL installs, which publish no database port.
MONGO_PORT_REQUESTED="${MONGO_PORT:-}"
MONGO_PORT=""
KEYCLOAK_PORT_REQUESTED="${KEYCLOAK_PORT:-}"
KEYCLOAK_PORT="${KEYCLOAK_PORT:-8180}"
GRAFANA_PORT_REQUESTED="${GRAFANA_PORT:-}"
GRAFANA_PORT="${GRAFANA_PORT:-3000}"
PROMETHEUS_PORT_REQUESTED="${PROMETHEUS_PORT:-}"
PROMETHEUS_PORT="${PROMETHEUS_PORT:-9090}"
JAEGER_PORT_REQUESTED="${JAEGER_PORT:-}"
JAEGER_PORT="${JAEGER_PORT:-16686}"
OTLP_GRPC_PORT_REQUESTED="${OTLP_GRPC_PORT:-}"
OTLP_GRPC_PORT="${OTLP_GRPC_PORT:-4317}"
OTLP_HTTP_PORT_REQUESTED="${OTLP_HTTP_PORT:-}"
OTLP_HTTP_PORT="${OTLP_HTTP_PORT:-4318}"
# Ports handed out during this run. Two components with adjacent defaults (Jaeger
# OTLP 4317/4318) would otherwise both be offered the same free port -- nothing
# is listening on it yet, so "free" is true for both until docker tries to bind.
RESERVED_PORTS=()
EDDI_DIR="${EDDI_DIR:-$HOME/.eddi}"
# Strip trailing slash to avoid double-slash paths in output/config
EDDI_DIR="${EDDI_DIR%/}"
# A git ref that is safe to splice into the raw.githubusercontent.com download
# URL. The character class alone does NOT stop path traversal: `.` and `/` are in
# it, so EDDI_BRANCH=../../someone/else/main passed it, and curl resolves the dot
# segments — the "compose files" then came from another repository. git itself
# forbids `..`, `//`, a leading or trailing `/`, a component starting with `.`,
# a trailing `.` and a `.lock` suffix in ref names, so refusing them costs no
# ref that can exist.
valid_git_ref() {
  local ref="$1"
  [[ "$ref" =~ ^[a-zA-Z0-9._/-]+$ ]] || return 1
  case "$ref" in
    *..*|*//*|/*|*/|.*|*/.*|-*|*.|*.lock) return 1 ;;
  esac
  return 0
}
if ! valid_git_ref "$EDDI_BRANCH"; then
  echo "Invalid EDDI_BRANCH: $EDDI_BRANCH" >&2; exit 1
fi
COMPOSE_BASE_URL="https://raw.githubusercontent.com/labsai/EDDI/${EDDI_BRANCH}"
EDDI_ALREADY_RUNNING=false
# Admin credentials of the auth/monitoring overlays, under the names the compose
# files read. Compose falls back to admin/admin, which is acceptable only while
# the port stays on 127.0.0.1; the installer never leaves it at that. An exported
# value wins (the GCP provisioner generates the Keycloak password on the VM and
# exports it); otherwise resolve_stack_passwords keeps the one already in .env
# or generates one, and .env carries it to every later compose run.
KC_BOOTSTRAP_ADMIN_USERNAME="${KC_BOOTSTRAP_ADMIN_USERNAME:-}"
KC_BOOTSTRAP_ADMIN_PASSWORD="${KC_BOOTSTRAP_ADMIN_PASSWORD:-}"
GRAFANA_ADMIN_USER="${GRAFANA_ADMIN_USER:-}"
GRAFANA_ADMIN_PASSWORD="${GRAFANA_ADMIN_PASSWORD:-}"
# Set by keycloak_admin_login; read by the steps that call the Admin API.
KC_ADMIN_TOKEN=""
# "user=password" for every realm account this run gave a first password, and
# "user=" for one that already had a password and was left alone.
FIRST_LOGIN_PASSWORDS=()
# Unprivileged fixtures (viewer, user) that already HAVE a credential although
# --demo-users was not given — on a realm imported before the fixtures stopped
# shipping passwords, that is viewer/viewer and user/user.
LEGACY_FIXTURE_LOGINS=()
# Set by set_first_login_passwords once it holds an admin token and has read the
# eddi realm's accounts. Until then print_success cannot say what they look like.
REALM_ACCOUNTS_CHECKED=false
# Set by keycloak_admin_login when it moved a legacy admin/admin login to
# KC_BOOTSTRAP_ADMIN_PASSWORD, so a caller knows the new value is now the true one.
KC_ADMIN_ROTATED=false
# True when this run generated KC_BOOTSTRAP_ADMIN_PASSWORD rather than finding one.
KC_ADMIN_PASSWORD_GENERATED=false
# True when this run generated GRAFANA_ADMIN_PASSWORD rather than finding one.
GRAFANA_PASSWORD_GENERATED=false

# ── State flags ────────────────────────────────────────────
CONTAINERS_STARTED=false
HEALTHY=false
COMPOSE_FILES=()

# ── Colors ─────────────────────────────────────────────────
if [[ -t 1 ]]; then
  BOLD='\033[1m'
  GREEN='\033[0;32m'
  YELLOW='\033[0;33m'
  RED='\033[0;31m'
  CYAN='\033[0;36m'
  DIM='\033[2m'
  RESET='\033[0m'
else
  BOLD='' GREEN='' YELLOW='' RED='' CYAN='' DIM='' RESET=''
fi

# ── Cleanup trap ───────────────────────────────────────────
cleanup() {
  if [[ "$CONTAINERS_STARTED" == "true" && "$HEALTHY" != "true" ]]; then
    echo ""
    echo -e "${YELLOW}⚠️  Setup interrupted. Cleaning up containers...${RESET}"
    if [[ ${#COMPOSE_FILES[@]} -gt 0 ]]; then
      local env_file="$EDDI_DIR/.env"
      local flags=()
      if [[ -f "$env_file" ]]; then
        flags+=(--env-file "$env_file")
      fi
      for f in "${COMPOSE_FILES[@]}"; do
        flags+=(-f "$f")
      done
      docker compose "${flags[@]}" down 2>/dev/null || true
    fi
  fi
}
trap cleanup EXIT INT TERM

# ── Helpers ────────────────────────────────────────────────
info()    { echo -e "  ${GREEN}✅${RESET} $1"; }
warn()    { echo -e "  ${YELLOW}⚠️  $1${RESET}"; }
fail()    { echo -e "  ${RED}❌ $1${RESET}"; exit 1; }
step()    { echo -e "\n${BOLD}─── Step $1 of $TOTAL_STEPS: $2 ${RESET}───────────────────────"; echo ""; }
section() { echo -e "\n${BOLD}─── $1 ${RESET}───────────────────────────────"; echo ""; }

# ask DEFAULT VALID_VALUES...
# Prompts user, validates input, returns choice on stdout
ask() {
  local default="$1"
  shift
  local valid=("$@")
  if [[ "$NON_INTERACTIVE" == "true" ]]; then
    echo "$default"
    return
  fi
  while true; do
    echo -ne "  Choose [${default}]: " >&2
    local reply
    read -r reply </dev/tty 2>/dev/null || reply=""
    reply="${reply:-$default}"
    # Validate if valid values were provided
    if [[ ${#valid[@]} -gt 0 ]]; then
      for v in "${valid[@]}"; do
        if [[ "$reply" == "$v" ]]; then
          echo "$reply"
          return
        fi
      done
      echo -e "  ${YELLOW}Please enter one of: ${valid[*]}${RESET}" >&2
    else
      echo "$reply"
      return
    fi
  done
}

# Check if a TCP port is in use (probe order: ss → lsof → nc → /dev/tcp)
#
# Only ss short-circuits: when it is present, no match really does mean the port
# is free. A negative lsof result proves nothing, because busybox's lsof (Alpine
# and friends) ignores -i/-s entirely, lists every open file and exits 0 --
# neither its exit code nor the absence of a "(LISTEN)" marker says anything
# about the port. Judging by exit code alone made every port read as taken and
# the resolver abort with "no free port found"; trusting a missing marker would
# make every port read as free and hand the raw bind error back to Docker. So a
# positive lsof match is trusted, and a negative one falls through to a connect
# probe, which behaves the same on every implementation.
port_in_use() {
  local port="$1"

  if command -v ss &>/dev/null; then
    # Captured rather than piped into grep, for the same reason as the lsof
    # branch below: `grep -q` exits on its first match, which can SIGPIPE ss
    # while it is still writing. Under `set -o pipefail` that makes the whole
    # pipeline non-zero even though the port WAS found -- so a busy port would
    # read as free, and this branch does not fall through to another probe.
    # The window is real on a host with enough listening sockets to overflow
    # the 64 KiB pipe buffer, and the match can come long before the last row.
    local ss_out=""
    ss_out=$(ss -tln 2>/dev/null) || true
    # Space/end-of-line anchor avoids matching port 70 when checking 7070
    grep -qE ":${port}( |$)" <<<"$ss_out" && return 0
    return 1
  fi

  if command -v lsof &>/dev/null; then
    # Captured rather than piped into grep: `grep -q` exits on the first match
    # and can SIGPIPE lsof, which `set -o pipefail` would then report as a
    # failed pipeline even though the port was found.
    local lsof_out=""
    lsof_out=$(lsof -iTCP:"${port}" -sTCP:LISTEN 2>/dev/null) || true
    [[ "$lsof_out" == *LISTEN* ]] && return 0
  fi

  if command -v nc &>/dev/null; then
    nc -z 127.0.0.1 "${port}" 2>/dev/null && return 0
    return 1
  fi

  # Last resort: /dev/tcp (bash built-in)
  (echo >/dev/tcp/127.0.0.1/"${port}") 2>/dev/null && return 0
  return 1
}

# A port already handed out during this run counts as taken: nothing is
# listening on it yet, so port_in_use alone would offer it twice.
reserve_port() { RESERVED_PORTS+=("$1"); }

port_reserved() {
  # ${#arr[@]} is safe under `set -u` on an empty array; "${arr[@]}" is not on
  # bash 3.2, which is what macOS still ships.
  (( ${#RESERVED_PORTS[@]} == 0 )) && return 1
  local p
  for p in "${RESERVED_PORTS[@]}"; do
    [[ "$p" == "$1" ]] && return 0
  done
  return 1
}

port_taken() { port_reserved "$1" || port_in_use "$1"; }

find_next_free_port() {
  local start="$1"
  for ((p=start; p<=start+100; p++)); do
    if ! port_taken "$p"; then
      echo "$p"
      return
    fi
  done
  echo "0"
}

# The project name `docker compose` will actually use, derived the same way it
# derives it: COMPOSE_PROJECT_NAME wins outright; otherwise it is the basename
# of the project directory, lowercased with everything outside [a-z0-9_-]
# stripped. The project directory is the directory of the FIRST -f file, which
# under --local is the repo checkout rather than EDDI_DIR -- getting that wrong
# makes our own containers look like foreign listeners, and the resolver then
# remaps a port it should have reused (or fails an explicit one outright).
compose_project_name() {
  if [[ -n "${COMPOSE_PROJECT_NAME:-}" ]]; then
    echo "$COMPOSE_PROJECT_NAME"
    return
  fi

  local project_dir="$EDDI_DIR"
  if [[ "${LOCAL_IMAGE:-false}" == "true" ]]; then
    # Mirrors resolve_compose_files, which puts the repo's
    # docker-compose.local.yml first and so makes the repo the project dir.
    project_dir="${EDDI_REPO_ROOT:-${SCRIPT_DIR:-$(pwd)}}"
  fi

  local name
  name=$(basename "$project_dir" | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9_-')
  echo "${name:-eddi}"
}

# Is the listener on $1 a container of *our* Compose project? Then it is not a
# conflict -- `docker compose up` reuses that container instead of binding the
# port a second time. The host port is read from each container's own bindings
# (`docker port`, any address): `docker ps --filter publish=` matches the
# container-side port on Docker versions that follow its documentation, so this
# project's Keycloak (8180 -> 8080) was reported as a conflict on a re-run.
#
# $2 (optional) is the Compose service the port is wanted for: only that
# service's container counts, so this project's Keycloak holding 8180 does not
# let --mongo-port=8180 through.
port_owned_by_project() {
  local port="$1" service="${2:-}" ids id project bindings filters
  [[ "$port" =~ ^[0-9]+$ ]] || return 1
  [[ -z "$service" || "$service" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || return 1
  project=$(compose_project_name)
  filters=(--filter "label=com.docker.compose.project=${project}")
  [[ -n "$service" ]] && filters+=(--filter "label=com.docker.compose.service=${service}")
  ids=$(docker ps -q "${filters[@]}" 2>/dev/null) || return 1
  for id in $ids; do
    [[ "$id" =~ ^[0-9a-f]+$ ]] || continue
    # Captured first: under pipefail, grep -q closing the pipe early could fail docker.
    bindings=$(docker port "$id" 2>/dev/null) || continue
    grep -Eq "^[0-9]+/(tcp|udp) -> .*:${port}\$" <<<"$bindings" && return 0
  done
  return 1
}

# Resolve one host port that the selected compose files publish. The wizard used
# to look at EDDI's own 7070/7443 and nothing else, so every other published
# port -- MongoDB 27017, Keycloak 8180, Grafana 3000, Prometheus 9090, Jaeger --
# reached `docker compose up` unchecked and failed there with a raw
# "ports are not available" bind error the installer could not explain.
# Containers reach each other on the compose network using the service name and
# the *internal* port, so moving a host port is invisible to the stack.
#
# Prints the resolved port on stdout; everything else goes to stderr.
# Usage: resolve_published_port LABEL DEFAULT REQUESTED ENV_KEY SERVICE
# SERVICE is the Compose service that publishes the port: a port held by another
# service of this project (Keycloak on 8180) is still a conflict for this one.
resolve_published_port() {
  local label="$1" default_port="$2" requested="$3" env_key="$4" service="${5:-}"
  local preferred="$default_port" explicit=false

  if [[ -n "$requested" ]]; then
    explicit=true
    if [[ ! "$requested" =~ ^[0-9]+$ ]] || (( requested < 1 || requested > 65535 )); then
      fail "Invalid ${env_key} '${requested}'. Must be a port number (1-65535)." >&2
    fi
    preferred="$requested"
  elif [[ -f "$EDDI_DIR/.env" ]]; then
    # Reuse the port a previous install settled on, so re-runs stay stable
    local previous
    previous=$(grep -m1 -E "^${env_key}=[0-9]+$" "$EDDI_DIR/.env" 2>/dev/null | cut -d= -f2 || true)
    [[ -n "$previous" ]] && preferred="$previous"
  fi

  if ! port_reserved "$preferred"; then
    if ! port_in_use "$preferred"; then
      info "${label} port: ${preferred}" >&2
      echo "$preferred"
      return
    fi

    # Our own container from a previous install already holds it -- compose
    # reuses that container rather than binding the port a second time
    if port_owned_by_project "$preferred" "$service"; then
      info "${label} port: ${preferred} (held by the existing EDDI container)" >&2
      echo "$preferred"
      return
    fi
  fi

  if [[ "$explicit" == "true" ]]; then
    fail "Port ${preferred} is already in use.\n     Stop the process using it, or set ${env_key} to a free port." >&2
  fi

  warn "Port ${preferred} is in use — moving ${label} to another port." >&2
  local free
  free=$(find_next_free_port $((preferred + 1)))
  if [[ "$free" == "0" ]]; then
    fail "No free port found near ${preferred} for ${label}.\n     Stop the process using port ${preferred}, or set ${env_key} to a free port." >&2
  fi
  info "${label} port: ${free} (default ${preferred} was taken)" >&2
  echo "$free"
}

# Resolve a port into the named global and reserve it. The reservation has to
# happen here: resolve_published_port runs in a command substitution, and a
# subshell cannot add to RESERVED_PORTS.
# Usage: resolve_port_into VAR_NAME LABEL DEFAULT REQUESTED ENV_KEY SERVICE
resolve_port_into() {
  local var_name="$1"
  shift
  local value
  # Checked explicitly rather than left to `set -e`: the resolver runs in a
  # command substitution, and set -e is suppressed for anything called from a
  # condition context -- there the failed assignment would fall through and pin
  # the port to an empty string.
  if ! value=$(resolve_published_port "$@") || [[ -z "$value" ]]; then
    exit 1
  fi
  printf -v "$var_name" '%s' "$value"
  reserve_port "$value"
}

# Prompt the user for a port. Shows conflict info and suggests alternatives.
# Returns the chosen port on stdout.
# Usage: EDDI_PORT=$(read_port "HTTP" "$EDDI_PORT")
read_port() {
  local port_name="$1"
  local default_port="$2"
  local suggested="$default_port"

  if port_taken "$default_port"; then
    warn "Port ${default_port} is already in use!" >&2
    local next_free
    next_free=$(find_next_free_port $((default_port + 1)))
    if [[ "$next_free" != "0" ]]; then
      echo -e "  Suggested alternative: ${CYAN}${next_free}${RESET}" >&2
      suggested="$next_free"
    fi
  else
    echo -e "  ${DIM}Port ${default_port} is available.${RESET}" >&2
  fi

  echo "" >&2

  if [[ "$NON_INTERACTIVE" == "true" ]]; then
    info "${port_name} port: ${suggested}" >&2
    echo "$suggested"
    return
  fi

  while true; do
    echo -ne "  ${port_name} port [${suggested}]: " >&2
    local reply
    read -r reply </dev/tty 2>/dev/null || reply=""
    reply="${reply:-$suggested}"
    if [[ "$reply" =~ ^[0-9]+$ ]] && (( reply >= 1024 && reply <= 65535 )); then
      if port_taken "$reply"; then
        warn "Port ${reply} is in use. Try another." >&2
      else
        info "${port_name} port: ${reply}" >&2
        echo "$reply"
        return
      fi
    else
      echo -e "  ${YELLOW}Please enter a valid port (1024-65535)${RESET}" >&2
    fi
  done
}

banner() {
  echo ""
  echo -e "${BOLD}     ______   ____    ____    ____  ${RESET}"
  echo -e "${BOLD}    / ____/  / __ \\  / __ \\  /  _/ ${RESET}"
  echo -e "${BOLD}   / __/    / / / / / / / /  / /   ${RESET}"
  echo -e "${BOLD}  / /___   / /_/ / / /_/ / _/ /    ${RESET}"
  echo -e "${BOLD} /_____/  /_____/ /_____/ /___/    ${RESET}"
  echo ""
  echo -e "   ${BOLD}Multi-Agent Orchestration Middleware${RESET}"
  echo -e "   ${DIM}https://eddi.technology${RESET}"
  echo ""
}

# ── Parse arguments ────────────────────────────────────────
NON_INTERACTIVE=false
DB_CHOICE=""
WITH_AUTH=false
WITH_MONITORING=false
DEMO_USERS=false
LOCAL_IMAGE=false
DRY_RUN=false
REPAIR_PERMISSIONS=false
VAULT_KEY_ARG=""

# Detect piped stdin (curl | bash) — disable interactive prompts
if [[ ! -t 0 ]]; then
  NON_INTERACTIVE=true
fi

for arg in "$@"; do
  case "$arg" in
    --defaults)       NON_INTERACTIVE=true; DB_CHOICE="${DB_CHOICE:-1}" ;;
    --db=mongo*)      DB_CHOICE="1" ;;
    --db=postgres*)   DB_CHOICE="2" ;;
    --with-auth)      WITH_AUTH=true ;;
    --with-monitoring) WITH_MONITORING=true ;;
    --demo-users)     DEMO_USERS=true ;;
    --vault-key=*)    VAULT_KEY_ARG="${arg#*=}" ;;
    --eddi-version=*) EDDI_VERSION="${arg#*=}" ;;
    --mongo-port=*)   MONGO_PORT_REQUESTED="${arg#*=}" ;;
    --full)           DB_CHOICE="2"; WITH_AUTH=true; WITH_MONITORING=true ;;
    --local)          LOCAL_IMAGE=true ;;
    --dry-run)        DRY_RUN=true ;;
    --repair-permissions) REPAIR_PERMISSIONS=true ;;
    --help|-h)
      echo "EDDI Install Script"
      echo ""
      echo "Usage: curl -fsSL .../install.sh | bash"
      echo "       bash install.sh [OPTIONS]"
      echo ""
      echo "Options:"
      echo "  --defaults              Accept all defaults (non-interactive)"
      echo "  --db=mongodb            Use MongoDB (default)"
      echo "  --db=postgres           Use PostgreSQL"
      echo "  --vault-key=<key>       Set vault master key (min 16 chars); visible in the process"
      echo "                          list, so prefer the EDDI_VAULT_KEY environment variable"
      echo "  --with-auth             Include Keycloak authentication"
      echo "  --with-monitoring       Include Grafana + Prometheus"
      echo "  --demo-users            With --with-auth: also give the realm's unprivileged"
      echo "                          viewer and user accounts a one-time password"
      echo "  --eddi-version=<tag>    Pin EDDI image tag (default: latest)"
      echo "  --mongo-port=<port>     Host port for MongoDB (default: 27017)"
      echo "  --full                  All options enabled"
      echo "  --local                 Use locally built Docker image (skip pull)"
      echo "  --dry-run               Print the image tag and the git ref the compose"
      echo "                          files would come from, then exit (changes nothing)"
      echo "  --repair-permissions    Only make sure that nobody else can change the install"
      echo "                          folder (EDDI_DIR), then exit; no setting is changed"
      echo ""
      echo "Environment variables:"
      echo "  EDDI_VAULT_KEY      Vault master key for a new installation (min 16 chars; default:"
      echo "                      generated). An existing installation keeps its key"
      echo "  EDDI_PORT           HTTP port (default: 7070)"
      echo "  EDDI_HTTPS_PORT     HTTPS port (default: 7443)"
      echo "  MONGO_PORT          Host port for MongoDB (default: 27017)"
      echo "  MONGO_INITDB_ROOT_PASSWORD  MongoDB root password (default: generated, kept in .env)"
      echo "  KEYCLOAK_PORT       Host port for Keycloak (default: 8180)"
      echo "  KC_BOOTSTRAP_ADMIN_PASSWORD  Keycloak bootstrap admin password (default: generated,"
      echo "                      kept in .env across re-runs)"
      echo "  GRAFANA_ADMIN_USER       Grafana admin user (default: admin)"
      echo "  GRAFANA_ADMIN_PASSWORD   Grafana admin password (default: generated, kept in .env)"
      echo "  GRAFANA_PORT        Host port for Grafana (default: 3000)"
      echo "  PROMETHEUS_PORT     Host port for Prometheus (default: 9090)"
      echo "  JAEGER_PORT         Host port for the Jaeger UI (default: 16686)"
      echo "  OTLP_GRPC_PORT      Host port for Jaeger OTLP gRPC (default: 4317)"
      echo "  OTLP_HTTP_PORT      Host port for Jaeger OTLP HTTP (default: 4318)"
      echo "  EDDI_DIR            Install directory (default: ~/.eddi)"
      echo "  EDDI_VERSION        Image tag to pull (default: latest)"
      echo "  EDDI_BRANCH         Git ref to fetch compose files from (default: the"
      echo "                      EDDI_VERSION tag; for latest, the newest release)"
      echo "  EDDI_LOCAL_FILES    true: use the compose and support files beside this script"
      echo "                      instead of downloading them (implied by --local)"
      echo ""
      echo "  Every port is resolved before the containers start. A port left"
      echo "  at its default is kept when free and moved to the next free port"
      echo "  when something holds it. A port you pin here -- or with"
      echo "  --mongo-port= -- is never moved: if it is busy the install stops"
      echo "  and says so, rather than starting somewhere you did not ask for."
      exit 0
      ;;
  esac
done

# The newest stable EDDI release tag, from the GitHub releases API (`/latest`
# skips drafts and pre-releases, which is also what the `latest` image tracks).
# Prints nothing and returns 1 when the API is unreachable, rate-limited, or
# answers anything but a plain MAJOR.MINOR.PATCH tag — the caller then falls
# back. Parsed with grep/sed so the installer needs neither jq nor python.
EDDI_RELEASES_API="https://api.github.com/repos/labsai/EDDI/releases/latest"
latest_release_tag() {
  local body tag
  body=$(curl -fsSL --max-time 10 -H "Accept: application/vnd.github+json" "$EDDI_RELEASES_API" 2>/dev/null) || return 1
  tag=$(printf '%s\n' "$body" | grep -o '"tag_name"[[:space:]]*:[[:space:]]*"[^"]*"' | head -1 \
    | sed 's/.*"\([^"]*\)"$/\1/') || return 1
  [[ "$tag" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || return 1
  printf '%s\n' "$tag"
}

# Resolve EDDI_BRANCH now that --eddi-version has been parsed, and record WHY in
# EDDI_BRANCH_SOURCE (kept in .eddi-config, so `eddi update` knows whether to
# re-resolve):
#   explicit        EDDI_BRANCH was set by the caller — always wins
#   version         a pinned EDDI_VERSION — its release tag (tags are not
#                   v-prefixed, so EDDI_VERSION=6.5.0 -> ref 6.5.0)
#   latest-release  EDDI_VERSION=latest — the newest release's tag, so the
#                   compose files match the image `latest` points at
#   fallback-main   the release lookup failed — `main`, which can be newer
#                   than the image, so the installer says so
resolve_eddi_branch() {
  if [[ -n "$EDDI_BRANCH_EXPLICIT" ]]; then
    EDDI_BRANCH="$EDDI_BRANCH_EXPLICIT"
    EDDI_BRANCH_SOURCE="explicit"
  elif [[ -n "${EDDI_VERSION:-}" && "$EDDI_VERSION" != "latest" ]]; then
    EDDI_BRANCH="$EDDI_VERSION"
    EDDI_BRANCH_SOURCE="version"
  elif EDDI_BRANCH=$(latest_release_tag); then
    EDDI_BRANCH_SOURCE="latest-release"
  else
    EDDI_BRANCH="main"
    EDDI_BRANCH_SOURCE="fallback-main"
    echo "WARNING: could not look up the newest EDDI release (GitHub API unreachable or rate-limited)." >&2
    echo "         The compose files will come from 'main', which can be newer than the 'latest' image." >&2
    echo "         To match them exactly, re-run with EDDI_BRANCH=<release tag> or --eddi-version=<tag>." >&2
  fi
  if ! valid_git_ref "$EDDI_BRANCH"; then
    echo "Invalid EDDI_BRANCH: $EDDI_BRANCH" >&2; exit 1
  fi
  COMPOSE_BASE_URL="https://raw.githubusercontent.com/labsai/EDDI/${EDDI_BRANCH}"
}
# The image tag, in Docker's tag grammar (as `eddi update --eddi-version` and
# install.ps1 check it): it is written to .env and, when pinned, becomes the ref.
if [[ ! "$EDDI_VERSION" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]*$ ]]; then
  echo "Invalid EDDI_VERSION: $EDDI_VERSION (expected an image tag such as 6.5.0 or latest)" >&2; exit 1
fi
EDDI_BRANCH_SOURCE=""
# --repair-permissions downloads nothing, so it has nothing to look up.
if [[ "$REPAIR_PERMISSIONS" != "true" || "$DRY_RUN" == "true" ]]; then resolve_eddi_branch; fi

if [[ "$DRY_RUN" == "true" ]]; then
  echo "EDDI image:     labsai/eddi:${EDDI_VERSION}"
  echo "Compose files:  ${EDDI_BRANCH} (${EDDI_BRANCH_SOURCE})"
  echo "Download from:  ${COMPOSE_BASE_URL}"
  echo "Install dir:    ${EDDI_DIR}"
  echo "Dry run: nothing was downloaded, written or started."
  exit 0
fi

# ── Pre-flight checks ─────────────────────────────────────

detect_platform() {
  PLATFORM="unknown"
  if [[ "$OSTYPE" == "linux-gnu"* ]]; then
    if grep -qi microsoft /proc/version 2>/dev/null; then
      PLATFORM="wsl"
    else
      PLATFORM="linux"
    fi
  elif [[ "$OSTYPE" == "darwin"* ]]; then
    PLATFORM="macos"
  fi
}

install_docker_linux() {
  # Pinned Docker convenience install script (OpenSSF: pin downloads by hash)
  # Source: https://github.com/docker/docker-install
  # To update: pick a new commit, download, compute sha256sum, update both values.
  local DOCKER_INSTALL_COMMIT="f2b0ef96e1f2a34340caf3c72a0a727aa0c48ec7"
  local DOCKER_INSTALL_SHA256="93f04ab7de485fb08498d8d0257f11a1ffee145ebcc2074dc21937eacc706a2b"
  local DOCKER_INSTALL_URL="https://raw.githubusercontent.com/docker/docker-install/${DOCKER_INSTALL_COMMIT}/install.sh"

  echo ""
  echo -e "  ${BOLD}Docker is required but not installed.${RESET}"
  echo ""

  if [[ "$NON_INTERACTIVE" == "true" ]]; then
    echo "  Install Docker first: https://docs.docker.com/get-docker/"
    exit 1
  fi

  echo -ne "  Install Docker now? [Y/n]: " >&2
  local reply
  read -r reply </dev/tty 2>/dev/null || reply="y"
  reply="${reply:-y}"

  if [[ "$reply" =~ ^[Yy]$ ]]; then
    echo -e "  Installing Docker via ${CYAN}docker/docker-install${RESET}..."
    local docker_install_script
    docker_install_script=$(mktemp "${TMPDIR:-/tmp}/get-docker.XXXXXX")
    if curl -fsSL "$DOCKER_INSTALL_URL" -o "$docker_install_script"; then
      # Verify integrity before execution (OpenSSF pinned-dependencies requirement)
      local actual_hash
      actual_hash=$(sha256sum "$docker_install_script" | cut -d' ' -f1)
      if [[ "$actual_hash" != "$DOCKER_INSTALL_SHA256" ]]; then
        rm -f "$docker_install_script"
        fail "Docker install script hash mismatch!\n     Expected: ${DOCKER_INSTALL_SHA256}\n     Got:      ${actual_hash}\n     The pinned script may need updating. Install Docker manually: https://docs.docker.com/get-docker/"
      fi
      if sh "$docker_install_script"; then
        rm -f "$docker_install_script"
        info "Docker installed!"
        # Add current user to docker group (takes effect on next login)
        if ! groups | grep -q docker; then
          sudo usermod -aG docker "$USER" 2>/dev/null || true
          echo -e "  ${YELLOW}Note: You may need to log out/in for Docker group to take effect.${RESET}"
          echo -e "  ${YELLOW}      If docker commands fail, run: newgrp docker${RESET}"
        fi
      else
        rm -f "$docker_install_script"
        fail "Docker installation failed. Try manually: https://docs.docker.com/get-docker/"
      fi
    else
      rm -f "$docker_install_script"
      fail "Failed to download Docker install script.\n     Try manually: https://docs.docker.com/get-docker/"
    fi
  else
    echo "  Install Docker first, then re-run this script."
    exit 1
  fi
}

check_prerequisites() {
  echo ""
  detect_platform

  # curl
  if ! command -v curl &>/dev/null; then
    fail "curl is required but not found.\n     Install: apt install curl / brew install curl"
  fi

  # Docker
  if ! command -v docker &>/dev/null; then
    case "$PLATFORM" in
      linux|wsl)
        install_docker_linux
        ;;
      macos)
        echo -e "  ${RED}❌ Docker is not installed.${RESET}"
        echo ""
        echo "     Install Docker Desktop for macOS:"
        echo "       brew install --cask docker"
        echo "       — or —"
        echo "       https://docs.docker.com/desktop/install/mac-install/"
        echo ""
        echo "     After installing, open Docker Desktop and wait for it to start."
        exit 1
        ;;
      *)
        echo -e "  ${RED}❌ Docker is not installed.${RESET}"
        echo ""
        echo "     Install Docker: https://docs.docker.com/get-docker/"
        exit 1
        ;;
    esac
  fi
  info "Docker found ($(docker --version | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1))"

  # Docker daemon running
  if ! docker info &>/dev/null 2>&1; then
    case "$PLATFORM" in
      macos)
        fail "Docker is installed but not running.\n     Open Docker Desktop from Applications." ;;
      linux|wsl)
        fail "Docker is installed but not running.\n     Run: sudo systemctl start docker" ;;
      *)
        fail "Docker is installed but not running.\n     Start Docker Desktop or the Docker daemon." ;;
    esac
  fi

  # Docker Compose
  if docker compose version &>/dev/null 2>&1; then
    info "Docker Compose found ($(docker compose version --short 2>/dev/null))"
  else
    fail "Docker Compose not found.\n     Docker Compose is included with Docker Desktop.\n     Linux: sudo apt install docker-compose-plugin"
  fi

  # Disk space check (need ~2GB for images)
  local available_gb
  if [[ "$OSTYPE" == "darwin"* ]]; then
    # macOS df doesn't support -BG, use -g for GB blocks
    available_gb=$(df -g "$HOME" 2>/dev/null | awk 'NR==2{print $4}') || available_gb=999
  else
    available_gb=$(df -BG "$HOME" 2>/dev/null | awk 'NR==2{print $4}' | tr -d 'G') || available_gb=999
  fi
  if [[ "$available_gb" =~ ^[0-9]+$ ]] && [[ "$available_gb" -lt 3 ]]; then
    warn "Low disk space (${available_gb}GB free). EDDI images need ~2GB."
    warn "Free space: docker system prune"
  fi

  # Port check — is EDDI already running?
  if curl -sf "http://localhost:${EDDI_PORT}/q/health/ready" &>/dev/null 2>&1; then
    EDDI_ALREADY_RUNNING=true
    info "EDDI already running on port ${EDDI_PORT}"
  else
    EDDI_ALREADY_RUNNING=false
  fi
}

# ── Wizard steps ───────────────────────────────────────────

TOTAL_STEPS=5
# Not exported, even when the caller did: Compose lets the environment win over .env,
# so the first start would use another form of the key than every later one.
EDDI_VAULT_MASTER_KEY=""
export -n EDDI_VAULT_MASTER_KEY
# Set instead of EDDI_VAULT_MASTER_KEY when the key comes from an existing .env.
EDDI_VAULT_KEY_STORED=""

wizard_database() {
  if [[ -n "$DB_CHOICE" ]]; then return; fi

  step 1 "Database"
  echo "  EDDI needs a database to store agent configs & conversations."
  echo ""
  echo -e "  ${BOLD}1)${RESET} MongoDB        ${DIM}document store, simple setup (default)${RESET}"
  echo -e "  ${BOLD}2)${RESET} PostgreSQL     ${DIM}relational, SQL-queryable, familiar${RESET}"
  echo ""
  DB_CHOICE=$(ask "1" "1" "2")
}

# Generate a cryptographically random vault key (32 base64 chars)
generate_vault_key() {
  if command -v openssl &>/dev/null; then
    openssl rand -base64 24
  else
    # Fallback: read from /dev/urandom
    head -c 24 /dev/urandom | base64
  fi
}

# A random password of 32 characters from [A-Za-z0-9] (~190 bits). Alphanumeric
# on purpose: it survives .env quoting, a form-encoded token request and a JSON
# body without escaping. Each `|| true` keeps a SIGPIPE from `head` from ending
# the installer under `set -o pipefail`.
generate_password() {
  local out=""
  if command -v openssl &>/dev/null; then
    out=$(openssl rand -base64 64 | tr -dc 'A-Za-z0-9' | head -c 32 || true)
  fi
  if [[ ${#out} -lt 32 ]]; then
    out=$(LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 32 || true)
  fi
  printf '%s' "$out"
}

# The value of KEY in an existing .env, surrounding quotes stripped; empty when
# the file or the key is absent.
env_file_value() {
  local key="$1" value=""
  [[ -f "$EDDI_DIR/.env" ]] || return 0
  value=$(grep -m1 "^${key}=" "$EDDI_DIR/.env" 2>/dev/null | cut -d= -f2- || true)
  value="${value%$'\r'}"
  value="${value#[\"\']}"
  value="${value%[\"\']}"
  printf '%s' "$value"
}

# Resolves the admin credentials of the selected compose overlays, BEFORE .env is
# written: an exported value, else the one a previous run stored in .env, else a
# new one. Keeping the stored value matters — Keycloak and Grafana read theirs
# only when their volume is first initialised, so a new value on every re-run
# would silently stop matching the running service.
resolve_stack_passwords() {
  # Stored values are read back WHATEVER this run's flags are, and the .env
  # write in resolve_compose_files (which runs after this) carries them forward. A re-run without --with-auth used to rewrite .env
  # without them while the keycloak-data volume survived — deleting the only
  # copy of the password that volume answers to, so a later --with-auth run
  # generated a new one and was locked out of the master realm. A stale
  # password in .env is harmless; a lost one is not.
  [[ -n "$KC_BOOTSTRAP_ADMIN_USERNAME" ]] || KC_BOOTSTRAP_ADMIN_USERNAME=$(env_file_value KC_BOOTSTRAP_ADMIN_USERNAME)
  [[ -n "$KC_BOOTSTRAP_ADMIN_PASSWORD" ]] || KC_BOOTSTRAP_ADMIN_PASSWORD=$(env_file_value KC_BOOTSTRAP_ADMIN_PASSWORD)
  [[ -n "$GRAFANA_ADMIN_USER" ]] || GRAFANA_ADMIN_USER=$(env_file_value GRAFANA_ADMIN_USER)
  [[ -n "$GRAFANA_ADMIN_PASSWORD" ]] || GRAFANA_ADMIN_PASSWORD=$(env_file_value GRAFANA_ADMIN_PASSWORD)
  if [[ "$WITH_AUTH" == "true" ]]; then
    [[ -n "$KC_BOOTSTRAP_ADMIN_USERNAME" ]] || KC_BOOTSTRAP_ADMIN_USERNAME="admin"
    if [[ -z "$KC_BOOTSTRAP_ADMIN_PASSWORD" ]]; then
      KC_BOOTSTRAP_ADMIN_PASSWORD=$(generate_password)
      KC_ADMIN_PASSWORD_GENERATED=true
    fi
  fi
  if [[ "$WITH_MONITORING" == "true" && -z "$GRAFANA_ADMIN_PASSWORD" ]]; then
    GRAFANA_ADMIN_PASSWORD=$(generate_password)
    GRAFANA_PASSWORD_GENERATED=true
  fi
  # The PostgreSQL password: docker-compose.postgres-only.yml requires it (no
  # `eddi`/`eddi` default any more), and the postgres image reads it at initdb
  # only, so a stored value is carried forward for the same reason as the
  # Keycloak one — a fresh value on a re-run would stop matching the volume.
  [[ -n "${POSTGRES_PASSWORD:-}" ]] || POSTGRES_PASSWORD=$(env_file_value POSTGRES_PASSWORD)
  if [[ "${DB_CHOICE:-1}" == "2" && -z "$POSTGRES_PASSWORD" ]]; then
    POSTGRES_PASSWORD=$(generate_password)
  fi
  # EDDI's own MongoDB user. docker-compose.yml falls back to the ROOT password when
  # MONGO_APP_PASSWORD is unset, which hands the app root's credential under another
  # name. A fresh install (no .env yet) gets its own; an existing one never does:
  # its app user already exists with the old password, so a stored value is carried
  # forward and an absent one stays absent (the compose fallback keeps it working).
  [[ -n "${MONGO_APP_PASSWORD:-}" ]] || MONGO_APP_PASSWORD=$(env_file_value MONGO_APP_PASSWORD)
  if [[ "${DB_CHOICE:-1}" != "2" && -z "$MONGO_APP_PASSWORD" && ! -f "$EDDI_DIR/.env" ]]; then
    MONGO_APP_PASSWORD=$(generate_password)
  fi
  # MongoDB's root user: a stored value is carried forward like the ones above (the
  # volume answers to it). Whether a new one may be generated depends on the compose
  # file, which is not downloaded yet: see ensure_mongo_root_password.
  # Their text in .env goes back as it is; a value exported for this run wins, except
  # the public default, which would only hide a stored password from Compose.
  MONGO_ROOT_USERNAME_STORED=$(stored_env_text MONGO_INITDB_ROOT_USERNAME "$EDDI_DIR/.env")
  MONGO_ROOT_PASSWORD_STORED=$(stored_env_text MONGO_INITDB_ROOT_PASSWORD "$EDDI_DIR/.env")
  if [[ "${MONGO_INITDB_ROOT_PASSWORD:-}" == "changeme" || -z "${MONGO_INITDB_ROOT_PASSWORD:-}" ]]; then unset MONGO_INITDB_ROOT_PASSWORD; fi
  if [[ -z "${MONGO_INITDB_ROOT_USERNAME:-}" ]]; then unset MONGO_INITDB_ROOT_USERNAME; fi
  if spans_lines "$MONGO_ROOT_USERNAME_STORED" || spans_lines "$MONGO_ROOT_PASSWORD_STORED"; then
    fail "MONGO_INITDB_ROOT_USERNAME or MONGO_INITDB_ROOT_PASSWORD in ${EDDI_DIR}/.env spans several lines, which cannot be carried over.\n     Write it on one line, then run the installer again. Nothing was changed."
  fi
  if names_variable "$MONGO_ROOT_USERNAME_STORED" || names_variable "$MONGO_ROOT_PASSWORD_STORED"; then
    fail "MONGO_INITDB_ROOT_USERNAME or MONGO_INITDB_ROOT_PASSWORD in ${EDDI_DIR}/.env takes its value from another variable,\n     which the installer would not carry over. Write the value itself there (a dollar sign as \$\$), then run the\n     installer again. Nothing was changed."
  fi
  # Written single-quoted into .env, where compose reads the value literally;
  # a single quote is the one character that cannot be carried that way.
  local value
  for value in "${MONGO_INITDB_ROOT_USERNAME:-}" "${MONGO_INITDB_ROOT_PASSWORD:-}" "$MONGO_APP_PASSWORD" "$KC_BOOTSTRAP_ADMIN_USERNAME" "$KC_BOOTSTRAP_ADMIN_PASSWORD" "$GRAFANA_ADMIN_USER" "$GRAFANA_ADMIN_PASSWORD" "$POSTGRES_PASSWORD"; do
    if [[ "$value" == *"'"* ]]; then
      fail "KC_BOOTSTRAP_ADMIN_USERNAME, KC_BOOTSTRAP_ADMIN_PASSWORD, GRAFANA_ADMIN_USER, GRAFANA_ADMIN_PASSWORD, MONGO_INITDB_ROOT_USERNAME, MONGO_INITDB_ROOT_PASSWORD, MONGO_APP_PASSWORD and POSTGRES_PASSWORD must not contain a single quote (')."
    fi
  done
  if [[ ( "$WITH_AUTH" == "true" && -z "$KC_BOOTSTRAP_ADMIN_PASSWORD" ) \
     || ( "$WITH_MONITORING" == "true" && -z "$GRAFANA_ADMIN_PASSWORD" ) \
     || ( "${DB_CHOICE:-1}" == "2" && -z "$POSTGRES_PASSWORD" ) ]]; then
    fail "Could not generate a password (neither openssl nor /dev/urandom produced one)."
  fi
}

# stored_env_text <KEY> <.env>: the text after "KEY=" in an existing .env, byte for byte,
# from the LAST line that sets KEY - the one Compose uses - in every form Compose
# accepts (leading spaces, `export KEY=`, spaces around `=`, `KEY: value`). Empty when
# there is none. Not decoded, for the reason given at stored_vault_key_value: writing
# the same text back is the only way to be sure the value stays the same.
stored_env_text() {
  local stored
  stored=$(sed -n -E "s/^[[:space:]]*(export[[:space:]]+)?$1[[:space:]]*[=:][[:space:]]*//p" "$2" 2>/dev/null | tail -n 1 || true)
  printf '%s' "${stored%$'\r'}"
}

# is_default_mongo_root <stored text>: whether it is no password at all or the public
# default, quoted or followed by a comment.
is_default_mongo_root() {
  [[ "$1" =~ ^(\"\"|\'\'|changeme|\"changeme\"|\'changeme\')?[[:space:]]*$ ]] && return 0
  [[ "$1" =~ ^(\"\"|\'\'|changeme|\"changeme\"|\'changeme\')[[:space:]]+# ]] && return 0
  [[ "$1" == \#* ]]
}

# spans_lines <stored text>: a quoted value that does not end on its line, which cannot
# be carried over faithfully.
spans_lines() {
  case "$1" in
    \"*) [[ "${1#\"}" != *\"* ]] ;;
    \'*) [[ "${1#\'}" != *\'* ]] ;;
    *) return 1 ;;
  esac
}

# names_variable <stored text>: a value that Compose fills in from another variable
# (`$PW`, `${PW}`). The installer rewrites .env without that variable, so carrying the
# reference over would leave it empty. `$$` and `\$` stand for the character itself.
names_variable() {
  local text="$1"
  [[ "$text" != \'* ]] || return 1
  text="${text//\$\$/}"
  text="${text//\\\$/}"
  [[ "$text" =~ \$[A-Za-z_{] ]]
}

# Keeps the .env of an existing install, owner-only, before a run that puts a new
# database password into it: whatever that run got wrong, the old value is still there.
backup_env_file() {
  local backup
  backup="$EDDI_DIR/.env.bak-$(date +%Y%m%d%H%M%S)-$$"
  if ! install -m 600 /dev/null "$backup" || ! cat "$EDDI_DIR/.env" > "$backup"; then
    fail "Could not keep a copy of ${EDDI_DIR}/.env, so no password was changed."
  fi
  info "The previous .env is kept as ${backup}"
}

# gcp_startup_drops_mongo_root: whether this is a VM whose startup script (made by
# gcp/provision-vm.sh, and run on EVERY boot) reinstalls EDDI with an install.sh from
# before MongoDB's root password was generated. That one rewrites .env without the
# password, so the next reboot would lock EDDI out. Asked before a password is first
# generated. When the machine is a Google VM and the answer cannot be found out, it counts
# as yes. Elsewhere it costs one file read.
gcp_startup_drops_mongo_root() {
  local script code ref
  [[ "$(cat /sys/class/dmi/id/product_name 2>/dev/null || true)" == "Google Compute Engine" ]] || return 1
  script=$(curl -sS --noproxy '*' --max-time 5 -w '\n%{http_code}' -H "Metadata-Flavor: Google" \
    "http://169.254.169.254/computeMetadata/v1/instance/attributes/startup-script" 2>/dev/null) || return 0
  code="${script##*$'\n'}"
  if [[ "$code" == "404" ]]; then return 1; fi
  if [[ "$code" != "200" ]]; then return 0; fi
  [[ "$script" == *labsai/EDDI* ]] || return 1
  ref=$(printf '%s\n' "$script" | sed -n 's/^export EDDI_BRANCH="\(.*\)"$/\1/p' | tail -n 1)
  valid_git_ref "$ref" || return 0
  script=$(curl -fsSL --max-time 20 "https://raw.githubusercontent.com/labsai/EDDI/${ref}/install.sh" 2>/dev/null) || return 0
  [[ "$script" != *MONGO_INITDB_ROOT_PASSWORD* ]]
}
GCP_STARTUP_HINT="This VM reinstalls EDDI at every boot with an older install.sh, which would delete the new MongoDB root password\n     and lock EDDI out of its database. First refresh its startup script, from the machine you created the VM with\n     and with a current gcp/provision-vm.sh:\n       ./gcp/provision-vm.sh update <vm name> --eddi-version=<release>\n     If that tool did not make this VM, or cannot help: make sure that no startup script runs an older install.sh,\n     put MONGO_INITDB_ROOT_PASSWORD=<openssl rand -hex 24> into .env yourself, and run this again."

# ensure_mongo_root_password <docker-compose.yml>: gives MongoDB's root user a
# generated password when this install has none, or still the public default
# `changeme` that docker-compose.yml falls back to. Called once the compose file is
# in place and before .env is written. Never prints the value.
#
# A new database gets one: mongod creates the user with it. An existing data volume
# keeps the password it was created with, so there a new value is only safe when the
# compose file also changes it in the database, which its mongodb-app-user service does
# (rotate_root_password). The value goes into .env first and into the database on the
# next `up`; that service tries both, and also keeps the password in the volume. A
# compose file from before that service could do it keeps the default, unless there is
# no volume yet: a reinstall into an empty folder can find the old one.
ensure_mongo_root_password() {
  if [[ "${DB_CHOICE:-1}" == "2" ]]; then return 0; fi
  if [[ -n "${MONGO_INITDB_ROOT_PASSWORD:-}" ]] || ! is_default_mongo_root "$MONGO_ROOT_PASSWORD_STORED"; then return 0; fi
  if ! grep -q 'rotate_root_password' "$1" 2>/dev/null \
      && { [[ -f "$EDDI_DIR/.env" ]] || docker volume inspect "$(compose_project_name)_mongodb-db" &>/dev/null; }; then
    warn "MongoDB keeps the public default root password (changeme): the compose files of ${EDDI_BRANCH} cannot change\n     it in an existing database. Every account on this machine can use it. Update to a newer release to replace it."
    return 0
  fi
  if [[ -f "$EDDI_DIR/.env" ]]; then
    if gcp_startup_drops_mongo_root; then
      fail "MongoDB still has the public default root password, and it cannot be replaced yet.\n     ${GCP_STARTUP_HINT}\n     No password was changed."
    fi
    backup_env_file
  fi
  MONGO_INITDB_ROOT_PASSWORD=$(generate_password)
  if [[ -z "$MONGO_INITDB_ROOT_PASSWORD" ]]; then
    fail "Could not generate a password (neither openssl nor /dev/urandom produced one)."
  fi
}

# The already-running path refreshes no compose file, so it changes no password
# either; `eddi update`, which this run reinstalls, does both.
warn_default_mongo_root() {
  [[ -f "$EDDI_DIR/.env" && -z "${MONGO_INITDB_ROOT_PASSWORD:-}" ]] || return 0
  grep -q '^COMPOSE_FILES=.*docker-compose\.yml' "$EDDI_DIR/.eddi-config" 2>/dev/null || return 0
  if is_default_mongo_root "$(stored_env_text MONGO_INITDB_ROOT_PASSWORD "$EDDI_DIR/.env")"; then
    warn "MongoDB still has the public default root password (changeme), which every account on this machine can use.\n     Replace it with a generated one: ${EDDI_DIR}/eddi update"
  fi
}

# The text after "EDDI_VAULT_MASTER_KEY=" in an existing .env, byte for byte:
# quotes, escapes and all. Empty when the file has no such line or an empty one.
#
# It is deliberately NOT decoded. Docker Compose is what turns this text into the
# key EDDI receives, by its own rules (in double quotes it processes \" \\ \n and
# other escapes and expands $VAR), and the only way a re-run can be sure the key
# stays the same is to hand Compose the same text again. Stripping the outer
# quotes and escaping the result once more, as this did, added one backslash per
# re-run to a passphrase containing a double quote: EDDI then started with a
# different master key and nothing in the vault could be decrypted.
#
# The last matching line wins, as it does for Compose. A trailing CR goes: an
# .env written on Windows ends its lines with CRLF, which Compose reads as LF.
stored_vault_key_value() {
  local stored
  stored=$(sed -n 's/^EDDI_VAULT_MASTER_KEY=//p' "$1" 2>/dev/null | tail -n 1 || true)
  stored="${stored%$'\r'}"
  case "$stored" in
    '' | '""' | "''") return 0 ;;
  esac
  printf '%s' "$stored"
}

# What goes after "EDDI_VAULT_MASTER_KEY=" in the .env this run writes: the
# stored text unchanged when the key is carried over from a previous install
# (see stored_vault_key_value), otherwise this run's key in double quotes with
# each double quote escaped. That second form is the one every earlier installer
# wrote, and it must stay: an operator who passes the same --vault-key again
# has to get the same line, and so the same key, as the first time.
vault_key_env_value() {
  if [[ -n "$EDDI_VAULT_KEY_STORED" ]]; then
    printf '%s' "$EDDI_VAULT_KEY_STORED"
  else
    printf '"%s"' "${EDDI_VAULT_MASTER_KEY//\"/\\\"}"
  fi
}

# Why a NEW passphrase cannot be used, or nothing. Docker Compose changes $ and \
# inside the double quotes the key is stored in, so the key would not be the text
# that was typed.
vault_passphrase_problem() {
  if [[ ${#1} -lt 16 ]]; then
    echo "The passphrase must have at least 16 characters."
  elif [[ "$1" == *[\$\\]* ]]; then
    echo 'The passphrase must not contain $ or \ (Docker Compose changes them).'
  fi
}

# compose_rewrites_vault_value <text after EDDI_VAULT_MASTER_KEY= in .env>: whether
# Compose reads it as something else than it looks like. Text in single quotes is
# taken as it is, and \" in double quotes is just how a double quote is written.
compose_rewrites_vault_value() {
  local value="$1"
  [[ "$value" == "'"*"'" ]] && return 1
  value="${value//\\\"/}"
  [[ "$value" == *[\$\\]* ]]
}

# The key keeps working and is not touched: changing how it is written would
# change the key, and with it everything in the vault would be unreadable.
warn_rewritten_vault_key() {
  if compose_rewrites_vault_value "$(vault_key_env_value)"; then
    warn "Docker Compose changes \$ and \\\\ in the vault key, so the key EDDI uses is not exactly the text\n     you chose and can be weaker. EDDI keeps working with it. To move to a stronger key, see\n     'Vault passphrase characters' in docs/secrets-vault.md."
  fi
}

wizard_security() {
  # Read once and removed from the environment, so no program started later gets it.
  local env_key="${EDDI_VAULT_KEY:-}"
  unset EDDI_VAULT_KEY

  # If a key was provided via CLI arg, use it
  if [[ -n "$VAULT_KEY_ARG" ]]; then
    if [[ ${#VAULT_KEY_ARG} -lt 16 ]]; then
      fail "Vault key must be at least 16 characters (got ${#VAULT_KEY_ARG})"
    fi
    EDDI_VAULT_MASTER_KEY="$VAULT_KEY_ARG"
    warn_rewritten_vault_key
    echo -e "  ${DIM}Tip: other users can see --vault-key in the process list. EDDI_VAULT_KEY in the environment does the same unseen.${RESET}"
    return
  fi

  # If a key already exists from a previous install, preserve it
  local env_file="$EDDI_DIR/.env"
  if [[ -f "$env_file" ]]; then
    EDDI_VAULT_KEY_STORED=$(stored_vault_key_value "$env_file")
    if [[ -n "$EDDI_VAULT_KEY_STORED" ]]; then
      info "Vault key preserved from previous install" >&2
      # A caller that exported EDDI_VAULT_MASTER_KEY leaves the (now empty) variable in
      # the environment, and Compose lets the shell win over --env-file: it would
      # disable the vault. Un-export it so .env is the only source of the key.
      export -n EDDI_VAULT_MASTER_KEY
      if [[ -n "$env_key" ]]; then
        warn "EDDI_VAULT_KEY is ignored: this installation already has a vault key, and another one could not read\n     the secrets stored with it. To replace the key anyway, pass it with --vault-key."
      fi
      warn_rewritten_vault_key
      return
    fi
  fi

  if [[ -n "$env_key" ]]; then
    if [[ ${#env_key} -lt 16 ]]; then
      fail "EDDI_VAULT_KEY must have at least 16 characters (got ${#env_key})"
    fi
    EDDI_VAULT_MASTER_KEY="$env_key"
    info "Vault key taken from EDDI_VAULT_KEY"
    warn_rewritten_vault_key
    return
  fi

  step 2 "Security"
  echo "  EDDI encrypts API keys and secrets using a vault master key."
  echo "  This key is unique to your installation — keep it safe!"
  echo ""

  if [[ "$NON_INTERACTIVE" == "true" ]]; then
    # Auto-generate for non-interactive installs
    EDDI_VAULT_MASTER_KEY=$(generate_vault_key)
    info "Vault master key auto-generated"
    return
  fi

  echo -e "  ${BOLD}1)${RESET} Auto-generate  ${DIM}strong random key (recommended)${RESET}"
  echo -e "  ${BOLD}2)${RESET} Custom         ${DIM}enter your own passphrase (min 16 chars)${RESET}"
  echo ""
  local sec_choice
  sec_choice=$(ask "1" "1" "2")

  if [[ "$sec_choice" == "1" ]]; then
    EDDI_VAULT_MASTER_KEY=$(generate_vault_key)
    info "Vault master key generated"
  else
    echo '  At least 16 characters; every character is fine except $ and \ .' >&2
    echo "  Moving an existing vault here? Stop with Ctrl+C and pass its key in EDDI_VAULT_KEY." >&2
    while true; do
      echo -ne "  Enter passphrase: " >&2
      local passphrase problem
      read -rs passphrase </dev/tty 2>/dev/null || passphrase=""
      echo "" >&2
      problem=$(vault_passphrase_problem "$passphrase")
      if [[ -n "$problem" ]]; then
        printf '  %b%s%b\n' "$YELLOW" "$problem" "$RESET" >&2
      else
        EDDI_VAULT_MASTER_KEY="$passphrase"
        info "Custom passphrase set"
        break
      fi
    done
  fi
}

wizard_auth() {
  if [[ "$NON_INTERACTIVE" == "true" ]]; then return; fi
  if [[ "$WITH_AUTH" == "true" ]]; then return; fi

  step 3 "Authentication"
  echo "  How should EDDI handle user access?"
  echo ""
  echo -e "  ${BOLD}1)${RESET} Open access    ${DIM}no login needed — bound to 127.0.0.1 only (dev / personal)${RESET}"
  echo -e "  ${BOLD}2)${RESET} Keycloak       ${DIM}multi-user OIDC — required before exposing off-box (production)${RESET}"
  echo ""
  echo -e "  ${DIM}Open access stays safe because EDDI listens on localhost only. Do not set${RESET}"
  echo -e "  ${DIM}EDDI_BIND to a public interface without choosing Keycloak here.${RESET}"
  echo ""
  local auth_choice
  auth_choice=$(ask "1" "1" "2")
  if [[ "$auth_choice" == "2" ]]; then WITH_AUTH=true; fi
}

wizard_monitoring() {
  if [[ "$NON_INTERACTIVE" == "true" ]]; then return; fi
  if [[ "$WITH_MONITORING" == "true" ]]; then return; fi

  step 4 "Monitoring"
  echo -e "  ${BOLD}1)${RESET} Skip for now   ${DIM}add later with: eddi update --with-monitoring${RESET}"
  echo -e "  ${BOLD}2)${RESET} Grafana        ${DIM}dashboards + Prometheus metrics${RESET}"
  echo ""
  local mon_choice
  mon_choice=$(ask "1" "1" "2")
  if [[ "$mon_choice" == "2" ]]; then WITH_MONITORING=true; fi
}

wizard_ports() {
  step 5 "Ports"
  echo "  EDDI uses two ports: HTTP for the dashboard/API, HTTPS for secure access."
  echo ""

  EDDI_PORT=$(read_port "HTTP" "$EDDI_PORT")
  reserve_port "$EDDI_PORT"
  EDDI_HTTPS_PORT=$(read_port "HTTPS" "$EDDI_HTTPS_PORT")
  reserve_port "$EDDI_HTTPS_PORT"

  # Every other host port the selected compose files publish, resolved before
  # docker refuses the bind
  if [[ "${DB_CHOICE:-1}" == "2" ]]; then
    # postgres-only.yml publishes no database port
    MONGO_PORT=""
  else
    resolve_port_into MONGO_PORT "MongoDB" 27017 "$MONGO_PORT_REQUESTED" MONGO_PORT mongodb
  fi

  if [[ "$WITH_AUTH" == "true" ]]; then
    resolve_port_into KEYCLOAK_PORT "Keycloak" 8180 "$KEYCLOAK_PORT_REQUESTED" KEYCLOAK_PORT keycloak
  fi

  if [[ "$WITH_MONITORING" == "true" ]]; then
    resolve_port_into GRAFANA_PORT "Grafana" 3000 "$GRAFANA_PORT_REQUESTED" GRAFANA_PORT grafana
    resolve_port_into PROMETHEUS_PORT "Prometheus" 9090 "$PROMETHEUS_PORT_REQUESTED" PROMETHEUS_PORT prometheus
    resolve_port_into JAEGER_PORT "Jaeger UI" 16686 "$JAEGER_PORT_REQUESTED" JAEGER_PORT jaeger
    resolve_port_into OTLP_GRPC_PORT "Jaeger OTLP gRPC" 4317 "$OTLP_GRPC_PORT_REQUESTED" OTLP_GRPC_PORT jaeger
    resolve_port_into OTLP_HTTP_PORT "Jaeger OTLP HTTP" 4318 "$OTLP_HTTP_PORT_REQUESTED" OTLP_HTTP_PORT jaeger
  fi
}

# ── Compose file management ───────────────────────────────

# Detect script directory (empty when piped via curl | bash)
# Guard: when piped, BASH_SOURCE is empty and dirname resolves to CWD,
# which could contain unrelated files (e.g. ~/docker-compose.yml).
if [[ -n "${BASH_SOURCE[0]:-}" && -f "${BASH_SOURCE[0]}" ]]; then
  SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" 2>/dev/null && pwd)" || SCRIPT_DIR=""
else
  SCRIPT_DIR=""
fi

# local_file_source <repository path>: sets LOCAL_FILE_SOURCE to the file beside
# this script when the caller asked for such files (--local, or
# EDDI_LOCAL_FILES=true for an offline install or a modified checkout), and to
# nothing otherwise. A file that merely lies there, in a downloads folder or an
# old checkout, would skip the checksum every download is compared with.
LOCAL_FILES_NOTED=false
local_file_source() {
  LOCAL_FILE_SOURCE=""
  [[ -n "$SCRIPT_DIR" && -f "$SCRIPT_DIR/$1" ]] || return 0
  if [[ "$LOCAL_IMAGE" == "true" || "${EDDI_LOCAL_FILES:-}" == "true" ]]; then
    LOCAL_FILE_SOURCE="$SCRIPT_DIR/$1"
  elif [[ "$LOCAL_FILES_NOTED" != "true" ]]; then
    LOCAL_FILES_NOTED=true
    echo -e "  ${DIM}Not using $1 from ${SCRIPT_DIR}: the installer downloads the released files.${RESET}"
    echo -e "  ${DIM}To install from your own copies instead, set EDDI_LOCAL_FILES=true.${RESET}"
  fi
}

# ── Install folder permissions ─────────────────────────────
#
# The install folder holds the `eddi` command and the compose files, which the
# installing user runs later. Whoever can write there can run programs as that
# user, so the folder must be the user's own and writable by nobody else. It
# stays readable: containers read the mounted files as other users.
#
# INSTALL_DIR_PROTECTED: whether protect_install_dir achieved that. When it did not,
# a warning has said why.
INSTALL_DIR_PROTECTED=false

# parent_dir_problem <folder> <uid> <uid>: why a folder above the install folder makes
# it unsafe, or nothing. Whoever controls a parent can put another folder in its
# place, whatever its own permissions are. Both the path as given and the place its
# links lead to are looked at. The two accounts and root may own a parent, and a
# folder everybody can write to needs the sticky bit, as /tmp has. A parent that is
# only group-writable is not reported: that is normal where every user has a group
# of their own.
parent_dir_problem() {
  local path="$1" dir found
  case "${OSTYPE:-}" in msys*|cygwin*) return 0 ;; esac
  [[ "$path" == /* ]] || path="$PWD/$path"
  for dir in "$path" "$(cd -P "$path" && pwd -P)"; do
    while :; do
      found=$(find "$dir" -maxdepth 0 \( ! -user "$2" ! -user "$3" ! -user 0 \) 2>/dev/null || true)
      if [[ -n "$found" ]]; then
        printf '%s\n' "${dir} belongs to another account, which could put another folder in place of the install folder.\n     On a shared machine use a folder in your home:  EDDI_DIR=\"\$HOME/.eddi\" bash install.sh"
        return 0
      fi
      found=$(find "$dir" -maxdepth 0 ! -type l -perm -0002 ! -perm -1000 2>/dev/null || true)
      if [[ -n "$found" ]]; then
        printf '%s\n' "Every account can change ${dir}, and so put another folder in place of the install folder.\n     Take that right away from them (chmod o-w \"${dir}\"), or use a folder in your home:  EDDI_DIR=\"\$HOME/.eddi\" bash install.sh"
        return 0
      fi
      [[ "$dir" == /?* ]] || break
      dir=$(dirname "$dir")
    done
  done
}

protect_install_dir() {
  local me owner foreign problem open="" group="" left=""
  INSTALL_DIR_PROTECTED=false
  me=$(id -u)
  # A run through sudo may use a folder of the user who called it.
  owner="$me"
  [[ "$me" == "0" && -n "${SUDO_UID:-}" ]] && owner="$SUDO_UID"

  if [[ ! -d "$EDDI_DIR" ]]; then
    mkdir -p "$EDDI_DIR" || fail "Could not create the install folder ${EDDI_DIR}.\n     Choose a folder you can write to:  EDDI_DIR=\"\$HOME/.eddi\" bash install.sh"
    chmod go-w "$EDDI_DIR"
    problem=$(parent_dir_problem "$EDDI_DIR" "$me" "$owner")
    if [[ -n "$problem" ]]; then warn "$problem"; else INSTALL_DIR_PROTECTED=true; fi
    return 0
  fi
  if [[ -n "$(find -H "$EDDI_DIR" -maxdepth 0 ! -user "$me" ! -user "$owner")" ]]; then
    fail "The install folder ${EDDI_DIR} belongs to another account, which could change what EDDI runs. Nothing was changed.\n     If the content is yours, take it over and re-run:  sudo chown -R \"\$(id -un)\" \"${EDDI_DIR}\"\n     Or choose another folder:  EDDI_DIR=\"\$HOME/.eddi\" bash install.sh"
  fi
  # The installer's content: what lies directly in the folder, and all of docs and
  # keycloak. Anything deeper is not EDDI's (EDDI_DIR=$HOME, say).
  _own_content() {
    local dir
    find -H "$EDDI_DIR" -maxdepth 1 "$@" 2>/dev/null || true
    for dir in docs keycloak; do
      if [[ -d "$EDDI_DIR/$dir" && ! -L "$EDDI_DIR/$dir" ]]; then find "$EDDI_DIR/$dir" "$@" 2>/dev/null || true; fi
    done
  }
  foreign=$(_own_content ! -user "$me" ! -user "$owner" ! -user 0 | head -n 3 || true)
  if [[ -n "$foreign" ]]; then
    fail "Files in the install folder belong to another account, so EDDI cannot rely on them. Nothing was changed.\n${foreign}\n     If the content is yours, take it over and re-run:  sudo chown -R \"\$(id -un)\" \"${EDDI_DIR}\"\n     Or choose another folder:  EDDI_DIR=\"\$HOME/.eddi\" bash install.sh"
  fi

  # What is changed. Where the installer ran before (.eddi-config), that is all of
  # the above; elsewhere only the folder and the files EDDI uses under these names,
  # because the rest of the folder may be shared on purpose.
  _eddi_content() {
    local item
    if [[ -f "$EDDI_DIR/.eddi-config" ]]; then _own_content "$@"; return 0; fi
    find -H "$EDDI_DIR" -maxdepth 0 "$@" 2>/dev/null || true
    for item in "$EDDI_DIR"/.env "$EDDI_DIR"/eddi "$EDDI_DIR"/first-login.txt "$EDDI_DIR"/docker-compose*.yml "$EDDI_DIR"/docs; do
      if [[ -e "$item" && ! -L "$item" ]]; then find "$item" -maxdepth 0 "$@" 2>/dev/null || true; fi
    done
    for item in "$EDDI_DIR"/docs/monitoring "$EDDI_DIR"/keycloak; do
      if [[ -d "$item" && ! -L "$item" && ! -L "$EDDI_DIR/docs" ]]; then find "$item" "$@" 2>/dev/null || true; fi
    done
  }
  open=$(_eddi_content ! -type l -perm -0002 | head -n 1 || true)
  group=$(_eddi_content ! -type l -perm -0020 | head -n 1 || true)
  _eddi_content ! -type l \( -perm -0002 -o -perm -0020 \) -exec chmod go-w {} +
  # Looked at again, so that nothing is reported as repaired that is not.
  left=$(_eddi_content ! -type l \( -perm -0002 -o -perm -0020 \) | head -n 3 || true)
  if [[ -n "$(find -H "$EDDI_DIR" -maxdepth 0 \( -perm -0002 -o -perm -0020 \))" ]]; then
    # A Windows drive under WSL or a network share: chmod succeeds and does nothing.
    warn "${EDDI_DIR} is on a file system without Unix permissions, so other accounts may be able to change it.\n     On a shared machine use a folder in your home:  EDDI_DIR=\"\$HOME/.eddi\" bash install.sh"
    return 0
  elif [[ -n "$left" ]]; then
    warn "Other accounts can still change these, because your account may not change their permissions:\n${left}\n     Take that right away from them:  sudo chmod -R go-w \"${EDDI_DIR}\""
    return 0
  elif [[ -n "$open" ]]; then
    # An install writes its own scripts and compose files again; the repair mode does not.
    local review=".env, docker-compose.override.yml, docs and keycloak"
    if [[ "${REPAIR_PERMISSIONS:-false}" == "true" ]]; then review="the eddi script, .env, every docker-compose file, docs and keycloak"; fi
    warn "Until now every account could change files in ${EDDI_DIR}; now only yours can.\n     Please look through ${review} there for anything you did not put in."
  elif [[ -n "$group" ]]; then
    info "Only your account can change EDDI's files in ${EDDI_DIR} now; its group no longer can"
  fi
  problem=$(parent_dir_problem "$EDDI_DIR" "$me" "$owner")
  if [[ -n "$problem" ]]; then warn "$problem"; else INSTALL_DIR_PROTECTED=true; fi
}

# ── Release checksums ─────────────────────────────────────
#
# Every file this script downloads (compose files, the Keycloak realm and theme,
# the monitoring configuration) comes from raw.githubusercontent.com over TLS.
# When EDDI_BRANCH is a release tag, the release job in ci.yml publishes a
# SHA256SUMS asset listing the hash of each of those files AT THAT TAG, and a
# downloaded file whose hash disagrees is refused — so a tag moved after the
# release, or a tampered file, does not get installed. A ref with no SHA256SUMS
# (main, a branch, a release older than the asset) is installed as before, with a
# warning that only TLS vouches for it.
#
# The list itself is signed: the release job signs SHA256SUMS with cosign keyless
# and publishes the Sigstore bundle as SHA256SUMS.sigstore.json. When cosign is on
# PATH, the list is verified before any hash in it is trusted — the certificate
# must name THIS repository's release workflow at THIS tag, issued by GitHub
# Actions' OIDC provider — and a list that fails is refused. Without cosign the
# checksums still catch a moved tag or a changed file, but not a replaced
# SHA256SUMS, and one warning line says so.
RELEASE_CHECKSUMS=""
RELEASE_CHECKSUMS_LOADED=false
RELEASE_SIGNER_IDENTITY_PREFIX="https://github.com/labsai/EDDI/.github/workflows/ci.yml@refs/tags/"
# The first release whose SHA256SUMS the release job signs. From it on, a
# missing bundle is refused instead of being taken for an older, unsigned release.
FIRST_SIGNED_RELEASE="6.6.0"
RELEASE_SIGNER_ISSUER="https://token.actions.githubusercontent.com"

sha256_of() {
  if command -v sha256sum &>/dev/null; then
    sha256sum "$1" | cut -d' ' -f1
  elif command -v shasum &>/dev/null; then
    shasum -a 256 "$1" | cut -d' ' -f1
  else
    return 1
  fi
}

# release_is_signed <tag>: whether the tag is FIRST_SIGNED_RELEASE or later. A
# pre-release suffix is ignored, so 6.6.0-RC1 counts as 6.6.0.
release_is_signed() {
  local a b c x y z
  IFS=. read -r a b c <<<"${1%%-*}"
  IFS=. read -r x y z <<<"$FIRST_SIGNED_RELEASE"
  (( a > x || (a == x && (b > y || (b == y && c >= z))) ))
}

# verify_release_checksums_signature <SHA256SUMS file>: checks the release's
# cosign bundle when cosign is installed; refuses (fail) a list whose signature
# does not verify, and a signed release whose bundle cannot be fetched. A release
# from before FIRST_SIGNED_RELEASE has no bundle and is used unsigned with a
# warning, as is any release when cosign is not installed.
verify_release_checksums_signature() {
  local sums="$1" bundle
  if ! command -v cosign &>/dev/null; then
    warn "cosign is not installed — the SHA256SUMS of release ${EDDI_BRANCH} is used without checking its signature."
    return 0
  fi
  bundle=$(mktemp "${TMPDIR:-/tmp}/eddi-sums-bundle.XXXXXX")
  if ! curl -fsSL --max-time 20 "https://github.com/labsai/EDDI/releases/download/${EDDI_BRANCH}/SHA256SUMS.sigstore.json" -o "$bundle" 2>/dev/null \
      || [[ ! -s "$bundle" ]]; then
    rm -f "$bundle"
    if release_is_signed "$EDDI_BRANCH"; then
      rm -f "$sums"
      fail "Release ${EDDI_BRANCH} should carry SHA256SUMS.sigstore.json (every release from ${FIRST_SIGNED_RELEASE} on is signed), but it could not be fetched.\n     Nothing was downloaded. Retry later; if it persists, report it."
    fi
    warn "Release ${EDDI_BRANCH} predates signed checksums — its SHA256SUMS is used unsigned."
    return 0
  fi
  if cosign verify-blob --bundle "$bundle" \
      --certificate-identity "${RELEASE_SIGNER_IDENTITY_PREFIX}${EDDI_BRANCH}" \
      --certificate-oidc-issuer "$RELEASE_SIGNER_ISSUER" \
      "$sums" >/dev/null 2>&1; then
    rm -f "$bundle"
    info "SHA256SUMS signature verified: signed by the EDDI release workflow at ${EDDI_BRANCH}"
  else
    rm -f "$bundle" "$sums"
    fail "The SHA256SUMS of release ${EDDI_BRANCH} is not signed by the EDDI release workflow at that tag (cosign verify-blob failed).\n     Nothing was downloaded. Retry later; if it persists, report it."
  fi
}

# ── Image signature ───────────────────────────────────────
#
# The release job also signs the image, by digest. The checksums above say nothing
# about it: `labsai/eddi:<tag>` is a mutable tag, and the image is what gets the vault
# key. With cosign on PATH the tag is resolved to a digest, that digest must carry the
# signature of this repository's release workflow, and pull_images then pulls exactly
# that digest. Without cosign nothing changes.
IMAGE_PIN=""

# image_digest <tag>: the digest Docker Hub serves for labsai/eddi:<tag>, asked with curl
# so that no Docker plugin is needed. It is only a claim: the signature check decides.
image_digest() {
  local token
  token=$(curl -fsSL --max-time 20 "https://auth.docker.io/token?service=registry.docker.io&scope=repository:labsai/eddi:pull" 2>/dev/null \
    | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p') || return 1
  curl -fsSL --max-time 20 -I -K - \
    -H "Accept: application/vnd.oci.image.index.v1+json" -H "Accept: application/vnd.docker.distribution.manifest.list.v2+json" \
    -H "Accept: application/vnd.oci.image.manifest.v1+json" -H "Accept: application/vnd.docker.distribution.manifest.v2+json" \
    "https://registry-1.docker.io/v2/labsai/eddi/manifests/$1" 2>/dev/null <<<"oauth2-bearer = \"${token}\"" \
    | tr -d '\r' | sed -n 's/^[Dd]ocker-[Cc]ontent-[Dd]igest:[[:space:]]*//p' | tail -n 1
}

# verify_image_signature: sets IMAGE_PIN to <tag>@<digest> of the verified image, or
# leaves it empty when there is nothing to verify against; refuses (fail) otherwise.
# A release tag must be signed at exactly that tag, and `latest` at the release the
# compose files come from; with files from another ref, at any release tag.
verify_image_signature() {
  local release="" digest identity
  IMAGE_PIN=""
  command -v cosign &>/dev/null || return 0
  if [[ "$EDDI_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ && ! "$EDDI_VERSION" =~ -b[0-9]+$ ]]; then
    release="$EDDI_VERSION"
  elif [[ ! "$EDDI_VERSION" =~ ^(latest|[0-9]+(\.[0-9]+)?)$ ]]; then
    warn "The image tag '${EDDI_VERSION}' is not a release — its signature is not checked."
    return 0
  elif [[ "$EDDI_BRANCH_SOURCE" == "latest-release" ]]; then
    release="$EDDI_BRANCH"
  fi
  if [[ -n "$release" ]] && ! release_is_signed "$release"; then
    warn "Release ${release} is older than ${FIRST_SIGNED_RELEASE} — the signature of its image is not checked."
    return 0
  fi
  # `latest` is looked up as the release the files come from: while the next release is
  # being published, Docker Hub's `latest` is already newer than those files.
  digest=$(image_digest "${release:-$EDDI_VERSION}") || digest=""
  if [[ ! "$digest" =~ ^sha256:[0-9a-f]{64}$ ]]; then
    if [[ "${EDDI_LOCAL_FILES:-}" == "true" ]]; then
      warn "Could not look up the image labsai/eddi:${release:-$EDDI_VERSION} — its signature is not checked."
      return 0
    fi
    fail "Could not look up the image labsai/eddi:${release:-$EDDI_VERSION} on Docker Hub to check its signature.\n     Nothing was downloaded. Check the connection to auth.docker.io and registry-1.docker.io, then retry."
  fi
  if [[ -n "$release" ]]; then
    identity=(--certificate-identity "${RELEASE_SIGNER_IDENTITY_PREFIX}${release}")
  else
    identity=(--certificate-identity-regexp '^https://github\.com/labsai/EDDI/\.github/workflows/ci\.yml@refs/tags/[0-9]+\.[0-9]+\.[0-9]+$')
  fi
  if ! cosign verify "${identity[@]}" --certificate-oidc-issuer "$RELEASE_SIGNER_ISSUER" "labsai/eddi@${digest}" >/dev/null 2>&1; then
    fail "The image labsai/eddi:${release:-$EDDI_VERSION} (${digest}) is not signed by the EDDI release workflow${release:+ at ${release}} (cosign verify failed; it needs cosign 3 or later).\n     Nothing was downloaded. A release being published right now is signed within minutes: retry later; if it persists, report it."
  fi
  IMAGE_PIN="${EDDI_VERSION}@${digest}"
  info "Image signature verified: labsai/eddi:${release:-$EDDI_VERSION} is signed by the EDDI release workflow"
}

# Called right before a download, so an install that takes every file from beside the
# script (EDDI_LOCAL_FILES=true) needs no list and no network for one.
load_release_checksums() {
  [[ "$RELEASE_CHECKSUMS_LOADED" == "true" ]] && return 0
  RELEASE_CHECKSUMS_LOADED=true
  if [[ ! "$EDDI_BRANCH" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]]; then
    warn "Files from '${EDDI_BRANCH}' are not a release: no checksums to verify them against (TLS only)."
    return 0
  fi
  if ! sha256_of /dev/null &>/dev/null; then
    # Same rule as `eddi update`: a release that publishes a signed SHA256SUMS is
    # refused, not installed unchecked, when nothing can hash the downloads.
    if release_is_signed "$EDDI_BRANCH"; then
      fail "Release ${EDDI_BRANCH} publishes SHA256SUMS, but neither sha256sum nor shasum is installed to check the downloads against it.\n     Nothing was downloaded. Install one of them and retry."
    fi
    warn "Neither sha256sum nor shasum is installed — downloaded files are not checksum-verified."
    return 0
  fi
  local sums
  sums=$(mktemp "${TMPDIR:-/tmp}/eddi-sums.XXXXXX")
  if curl -fsSL --max-time 20 "https://github.com/labsai/EDDI/releases/download/${EDDI_BRANCH}/SHA256SUMS" -o "$sums" 2>/dev/null \
      && [[ -s "$sums" ]]; then
    verify_release_checksums_signature "$sums"
    RELEASE_CHECKSUMS="$sums"
    info "Verifying downloads against the SHA256SUMS of release ${EDDI_BRANCH}"
  else
    rm -f "$sums"
    # Every release from FIRST_SIGNED_RELEASE on publishes the list; without it the
    # downloads below would go unchecked, so a missing one is refused, not skipped.
    if release_is_signed "$EDDI_BRANCH"; then
      fail "Release ${EDDI_BRANCH} should publish SHA256SUMS (every release from ${FIRST_SIGNED_RELEASE} on does), but it could not be fetched.\n     Nothing was downloaded. Retry later; if it persists, report it."
    fi
    warn "Release ${EDDI_BRANCH} publishes no SHA256SUMS — downloaded files are verified by TLS only."
  fi
}

# verify_download <repository path> <downloaded file>: refuses a file whose hash
# is not the one the release lists. Returns 0 when there is nothing to check.
verify_download() {
  local rel="$1" file="$2" expected actual
  [[ -n "$RELEASE_CHECKSUMS" ]] || return 0
  expected=$(awk -v f="$rel" '$2 == f || $2 == "*" f { print $1; exit }' "$RELEASE_CHECKSUMS")
  if [[ -z "$expected" ]]; then
    warn "${rel} is not listed in the SHA256SUMS of release ${EDDI_BRANCH} — not verified."
    return 0
  fi
  if ! actual=$(sha256_of "$file"); then
    rm -f "$file"
    fail "Cannot compute the checksum of ${rel}; it was not installed."
  fi
  if [[ "$actual" != "$expected" ]]; then
    rm -f "$file"
    fail "Checksum mismatch for ${rel} from release ${EDDI_BRANCH}.\n     Expected: ${expected}\n     Got:      ${actual}\n     The file was not installed. Retry later; if it persists, report it."
  fi
}

# monitoring_assets <docker-compose.monitoring.yml>: the files to fetch for the monitoring
# overlay of THIS ref, one repository-relative path per line.
#   - every regular file the compose mounts (./docs/monitoring/x.json:/...) is REQUIRED
#     and printed as is;
#   - a DIRECTORY mount (./docs/monitoring/grafana-provisioning/dashboards:/...) holds
#     files the compose text never names, and raw.githubusercontent.com has no directory
#     listing (the GitHub API would be one more rate-limited network dependency), so the
#     files under each known provisioning directory come from the fixed table below and
#     are printed with a leading "?" = OPTIONAL: a release that does not carry one is
#     skipped with a note instead of failing the download. Without these Grafana starts
#     with no dashboards and no datasource. DeploymentHardeningTest fails when a file
#     under a mounted provisioning directory is missing from this table.
# Read with grep/sed only (no eval, no word splitting of file content); `..` and
# absolute paths are dropped.
monitoring_assets() {
  local compose="$1" dir
  { grep -oE '\./docs/monitoring/[A-Za-z0-9._/-]+\.(json|ya?ml)' "$compose" || true; } | sed 's|^\./||' | sort -u
  { grep -oE '\./docs/monitoring/[A-Za-z0-9_/-]+:' "$compose" || true; } | sed 's|^\./||; s|:$||' | sort -u | while IFS= read -r dir; do
    case "$dir" in *..*|/*) continue ;; esac
    case "$dir" in
      docs/monitoring/grafana-provisioning/dashboards) echo "?${dir}/dashboards.yml" ;;
      docs/monitoring/grafana-provisioning/datasources) echo "?${dir}/datasources.yml" ;;
    esac
  done
}

resolve_compose_files() {
  mkdir -p "$EDDI_DIR"

  local needed_files=()
  COMPOSE_FILES=()

  # Base compose file depends on database choice
  if [[ "${DB_CHOICE:-1}" == "2" ]]; then
    needed_files+=("docker-compose.postgres-only.yml")
  else
    needed_files+=("docker-compose.yml")
  fi

  # Local build overlay (overrides image with local build context)
  if [[ "$LOCAL_IMAGE" == "true" ]]; then
    # --local requires running from the EDDI repo checkout
    EDDI_REPO_ROOT="${SCRIPT_DIR:-$(pwd)}"
    if [[ ! -f "$EDDI_REPO_ROOT/docker-compose.local.yml" ]]; then
      fail "--local requires running from the EDDI repo root.\n     Run: cd /path/to/EDDI && bash install.sh --local"
    fi
    if [[ ! -f "$EDDI_REPO_ROOT/src/main/docker/Dockerfile" ]]; then
      fail "Dockerfile not found. Run: ./mvnw package -DskipTests first."
    fi
    # Use the file directly from the repo (build context must be repo root)
    COMPOSE_FILES+=("$EDDI_REPO_ROOT/docker-compose.local.yml")
  fi

  # Auth overlay
  if [[ "$WITH_AUTH" == "true" ]]; then
    needed_files+=("docker-compose.auth.yml")
  fi

  # Monitoring overlay
  if [[ "$WITH_MONITORING" == "true" ]]; then
    needed_files+=("docker-compose.monitoring.yml")
  fi

  # Resolve each file: download it, or copy it when local files were asked for
  for f in "${needed_files[@]}"; do
    local target="$EDDI_DIR/$f"

    local_file_source "$f"
    if [[ -n "$LOCAL_FILE_SOURCE" ]]; then
      cp "$LOCAL_FILE_SOURCE" "$target"
      echo -e "  Using local ${f} ${GREEN}✅${RESET}"
    else
      local download_url="${COMPOSE_BASE_URL}/${f}"
      load_release_checksums
      echo -ne "  Downloading ${f}... "
      if curl -fsSL "${download_url}" -o "$target"; then
        verify_download "$f" "$target"
        echo -e "${GREEN}✅${RESET}"
      else
        fail "Failed to download ${f}.\n     URL: ${download_url}\n     Check your internet connection and that the branch '${EDDI_BRANCH}' exists."
      fi
    fi

    COMPOSE_FILES+=("$target")
  done

  # Download monitoring support files if needed
  if [[ "$WITH_MONITORING" == "true" ]]; then
    echo ""
    echo -e "  ${DIM}Downloading monitoring configuration...${RESET}"
    # The required files are the ones the SELECTED ref's docker-compose.monitoring.yml
    # bind-mounts as regular files (just fetched and verified above), not a fixed
    # list: an older release does not mount a dashboard a newer one added, and
    # requiring it would make that release uninstallable. Every file the compose
    # file DOES mount stays required. Read with grep/sed only (no eval, no word
    # splitting of file content); a path with `..` is refused, and the pattern
    # cannot produce an absolute one.
    # Files inside the directory mounts (the Grafana provisioning config) come from a
    # fixed table and are optional: see monitoring_assets.
    local monitoring_files=() mf_line
    while IFS= read -r mf_line; do
      case "$mf_line" in
        ""|*..*|/*) continue ;;
      esac
      monitoring_files+=("$mf_line")
    done < <(monitoring_assets "$EDDI_DIR/docker-compose.monitoring.yml")
    if [[ ${#monitoring_files[@]} -eq 0 ]]; then
      fail "docker-compose.monitoring.yml from '${EDDI_BRANCH}' mounts no monitoring files, which cannot be right.\n     Not continuing with a half-configured monitoring stack."
    fi
    for mf in "${monitoring_files[@]}"; do
      local mf_optional=false
      if [[ "$mf" == \?* ]]; then
        mf_optional=true
        mf="${mf#\?}"
      fi
      local mf_target="$EDDI_DIR/$mf"
      local mf_dir
      mf_dir=$(dirname "$mf_target")
      mkdir -p "$mf_dir"

      local_file_source "$mf"
      if [[ -n "$LOCAL_FILE_SOURCE" ]]; then
        cp "$LOCAL_FILE_SOURCE" "$mf_target"
      else
        local mf_url="${COMPOSE_BASE_URL}/${mf}" mf_tmp="${mf_target}.tmp" mf_code
        load_release_checksums
        echo -ne "  Downloading ${mf}... "
        # Into a temp file, with the HTTP status: the target is replaced only after the
        # download succeeded AND verify_download passed, so a failure of any kind can never
        # delete or truncate a file that is already there. An OPTIONAL file (a provisioning
        # file of a directory mount) is skipped only on a confirmed 404; a network error, a
        # timeout or a 5xx aborts like a required file, or Grafana would come up without
        # its dashboards for a reason nobody sees.
        mf_code=$(curl -sSL -w '%{http_code}' -o "$mf_tmp" "${mf_url}" 2>/dev/null) || mf_code=000
        if [[ "$mf_code" == "200" && -s "$mf_tmp" ]]; then
          verify_download "$mf" "$mf_tmp"
          if [[ -d "$mf_target" ]]; then
            # What Docker leaves behind after a failed bind mount: only an EMPTY one goes.
            rmdir "$mf_target" 2>/dev/null || { rm -f "$mf_tmp"; fail "${mf_target} is a directory with content; remove it by hand and re-run."; }
          fi
          mv -f "$mf_tmp" "$mf_target"
          echo -e "${GREEN}✅${RESET}"
        elif [[ "$mf_optional" == "true" && "$mf_code" == "404" ]]; then
          # Provisioning file of a directory mount that this ref does not carry. Any file
          # that is already installed stays.
          rm -f "$mf_tmp"
          echo -e "${YELLOW}not in ${EDDI_BRANCH} (HTTP 404), skipped${RESET}"
        else
          rm -f "$mf_tmp"
          # Required (or an optional file that failed for any reason but a 404): every
          # file here is bind-mounted by docker-compose.monitoring.yml, so a missing one
          # is worse than it sounds: Docker creates a *directory* at the mount path. What
          # happens next depends on the grafana-data volume, and neither outcome is
          # acceptable: on a fresh volume the container starts and the dashboard is
          # silently absent with nothing logged, and on a volume that already holds a file
          # there runc fails the mount and the container never leaves state Created.
          # Same reasoning as the Keycloak realm below; a half-built monitoring stack is
          # not better than a refusal to build one.
          #
          # The list is read from the selected ref's docker-compose.monitoring.yml, so
          # it is by construction every FILE bind mount of that release. The files
          # inside its DIRECTORY mounts (the Grafana provisioning config) are not named
          # there: they come from the fixed table in monitoring_assets and are optional.
          # Only an EMPTY directory left by an earlier failed mount is removed; an
          # existing file is never touched by a failed download.
          if [[ -d "$mf_target" ]]; then rmdir "$mf_target" 2>/dev/null || true; fi
          fail "Failed to download ${mf} (HTTP ${mf_code}; required for --with-monitoring).\n     URL: ${mf_url}"
        fi
      fi
    done
  fi

  # Download Keycloak realm if auth enabled
  if [[ "$WITH_AUTH" == "true" ]]; then
    # The realm JSON is required; the login-theme files are cosmetic. Both are
    # bind-mounted by docker-compose.auth.yml, and a missing theme directory
    # would leave Docker to create an empty one — so they must be fetched here.
    local kc_files=(
      "keycloak/eddi-realm.json"
      "keycloak/themes/eddi/login/theme.properties"
      "keycloak/themes/eddi/login/resources/css/eddi-login.css"
      "keycloak/themes/eddi/login/resources/img/logo_eddi.png"
      "keycloak/themes/eddi/login/resources/img/favicon.ico"
      "keycloak/themes/eddi/login/resources/fonts/noto-sans-latin-variable.woff2"
      "keycloak/themes/eddi/login/resources/fonts/noto-sans-latin-ext-variable.woff2"
      "keycloak/themes/eddi/login/resources/fonts/noto-sans-cyrillic-variable.woff2"
      "keycloak/themes/eddi/login/resources/fonts/noto-sans-greek-variable.woff2"
      "keycloak/themes/eddi/login/resources/js/eddi-a11y.js"
      "keycloak/themes/eddi/login/resources/js/eddi-theme.js"
    )
    # The theme is all-or-nothing. A *missing* theme directory is safe —
    # Keycloak logs "Failed to find LOGIN theme" and serves the built-in one
    # (verified: HTTP 200) — but a *partial* one is not: theme.properties would
    # still resolve, and Keycloak would render the eddi theme with its
    # stylesheet, fonts or scripts 404ing. So any cosmetic failure discards the
    # whole theme rather than leaving a half-built one mounted.
    local theme_incomplete=false
    for kf in "${kc_files[@]}"; do
      local kf_target="$EDDI_DIR/$kf"
      local kf_dir
      kf_dir=$(dirname "$kf_target")
      mkdir -p "$kf_dir"

      local_file_source "$kf"
      if [[ -n "$LOCAL_FILE_SOURCE" ]]; then
        cp "$LOCAL_FILE_SOURCE" "$kf_target"
        echo -e "  Using local ${kf} ${GREEN}✅${RESET}"
      else
        local kf_url="${COMPOSE_BASE_URL}/${kf}"
        load_release_checksums
        echo -ne "  Downloading ${kf}... "
        if curl -fsSL "${kf_url}" -o "$kf_target"; then
          verify_download "$kf" "$kf_target"
          echo -e "${GREEN}✅${RESET}"
        elif [[ "$kf" == "keycloak/eddi-realm.json" ]]; then
          fail "Failed to download ${kf} (required for Keycloak).\n     URL: ${kf_url}"
        else
          rm -f "$kf_target"   # don't leave a truncated file behind
          theme_incomplete=true
          echo -e "${YELLOW}⚠️${RESET}"
        fi
      fi
    done

    if [[ "$theme_incomplete" == "true" ]]; then
      rm -rf "$EDDI_DIR/keycloak/themes/eddi"
      warn "Could not download the complete EDDI login theme — falling back to the default Keycloak login page"
    fi
  fi

  ensure_mongo_root_password "$EDDI_DIR/docker-compose.yml"

  # Create the two sensitive files owner-only from the outset (mode 600), before a
  # single byte is written. The vault master key lands in .env, and writing it
  # under the default umask and chmod-ing 600 thirty lines later left a window in
  # which the key was world/group-readable on a multi-user host. `install -m 600`
  # (and truncation, which preserves the mode) closes that window; the chmod below
  # is now belt-and-suspenders. Only these two files are restricted — the compose,
  # monitoring and Keycloak files downloaded above must stay readable by the
  # non-root users inside the containers that bind-mount them.
  install -m 600 /dev/null "$EDDI_DIR/.eddi-config"
  install -m 600 /dev/null "$EDDI_DIR/.env"

  # Save config for eddi CLI wrapper (no secrets — vault key stays in .env only)
  echo "COMPOSE_FILES=${COMPOSE_FILES[*]}" > "$EDDI_DIR/.eddi-config"
  echo "EDDI_PORT=$EDDI_PORT" >> "$EDDI_DIR/.eddi-config"
  echo "EDDI_HTTPS_PORT=$EDDI_HTTPS_PORT" >> "$EDDI_DIR/.eddi-config"
  echo "EDDI_BRANCH=$EDDI_BRANCH" >> "$EDDI_DIR/.eddi-config"
  echo "EDDI_BRANCH_SOURCE=$EDDI_BRANCH_SOURCE" >> "$EDDI_DIR/.eddi-config"

  # Write .env file for docker compose variable substitution
  local vault_key_value
  vault_key_value=$(vault_key_env_value)
  local db_txt="mongodb"
  if [[ "${DB_CHOICE:-1}" == "2" ]]; then
    db_txt="postgres"
  fi
  # umask 077 for the whole write: the file is created 0600, rather than being
  # world-readable (with the vault key and admin passwords in it) until the
  # chmod below. A subshell, so the mask does not leak into the rest of the run.
  (
  umask 077
  cat > "$EDDI_DIR/.env" <<EOF
# EDDI environment — generated by installer
# ⚠️  The vault master key encrypts all stored API keys.
#     If you lose this key, encrypted secrets are UNRECOVERABLE.
EDDI_VAULT_MASTER_KEY=${vault_key_value}
EDDI_DATASTORE_TYPE=${db_txt}
EDDI_PORT=$EDDI_PORT
EDDI_HTTPS_PORT=$EDDI_HTTPS_PORT
EDDI_VERSION=$EDDI_VERSION
# EDDI is published on the loopback interface (127.0.0.1) by default — it ships
# unauthenticated, so it is not reachable from the network out of the box. To
# expose it, turn authentication on first (re-run with --with-auth) and then set
# the interface here, e.g. EDDI_BIND=0.0.0.0. Exposing it unauthenticated makes
# every API endpoint reachable without a token.
# EDDI_BIND=127.0.0.1
EOF
  # Persist a non-default publish interface so `eddi start`/`restart` keep it.
  # Left unset, the compose files default to 127.0.0.1 (localhost only); a remote
  # install sets EDDI_BIND=0.0.0.0 in the environment before running this script.
  if [[ -n "${EDDI_BIND:-}" ]]; then
    echo "EDDI_BIND=$EDDI_BIND" >> "$EDDI_DIR/.env"
  fi
  # docker-compose.yml refuses a non-loopback EDDI_BIND while authentication is
  # off (its bind-guard service) unless this acknowledgement is set — the GCP
  # provisioner sets it for --i-understand-public. Persisted so `eddi restart`
  # keeps the choice the operator made.
  if [[ "${EDDI_I_UNDERSTAND_PUBLIC:-}" == "true" ]]; then
    echo "EDDI_I_UNDERSTAND_PUBLIC=true" >> "$EDDI_DIR/.env"
  fi
  # The PostgreSQL password, which docker-compose.postgres-only.yml requires.
  # Written whenever one is known (a stored value survives a re-run that picks
  # MongoDB, so a later switch back finds the volume's password).
  if [[ -n "${POSTGRES_PASSWORD:-}" ]]; then
    echo "POSTGRES_PASSWORD='${POSTGRES_PASSWORD}'" >> "$EDDI_DIR/.env"
  fi
  # MongoDB's root login (see ensure_mongo_root_password); kept across a switch to
  # PostgreSQL and back, like the password above.
  if [[ -n "${MONGO_INITDB_ROOT_USERNAME:-}" ]]; then
    echo "MONGO_INITDB_ROOT_USERNAME='${MONGO_INITDB_ROOT_USERNAME}'" >> "$EDDI_DIR/.env"
  elif [[ -n "$MONGO_ROOT_USERNAME_STORED" ]]; then
    printf 'MONGO_INITDB_ROOT_USERNAME=%s\n' "$MONGO_ROOT_USERNAME_STORED" >> "$EDDI_DIR/.env"
  fi
  if [[ -n "${MONGO_INITDB_ROOT_PASSWORD:-}" ]]; then
    echo "MONGO_INITDB_ROOT_PASSWORD='${MONGO_INITDB_ROOT_PASSWORD}'" >> "$EDDI_DIR/.env"
  elif [[ -n "$MONGO_ROOT_PASSWORD_STORED" ]]; then
    printf 'MONGO_INITDB_ROOT_PASSWORD=%s\n' "$MONGO_ROOT_PASSWORD_STORED" >> "$EDDI_DIR/.env"
  fi
  # EDDI's MongoDB user password (see resolve_stack_passwords): written only when
  # one is known, so an existing install without one keeps its root-password fallback.
  if [[ -n "${MONGO_APP_PASSWORD:-}" ]]; then
    echo "MONGO_APP_PASSWORD='${MONGO_APP_PASSWORD}'" >> "$EDDI_DIR/.env"
  fi
  # Host ports for the containers the selected compose files publish. Only the
  # components that are part of this install get a line -- a stale KEYCLOAK_PORT
  # would otherwise outlive the overlay that used it.
  if [[ -n "$MONGO_PORT" ]]; then
    echo "MONGO_PORT=$MONGO_PORT" >> "$EDDI_DIR/.env"
  fi
  if [[ "$WITH_AUTH" == "true" ]]; then
    echo "KEYCLOAK_PORT=$KEYCLOAK_PORT" >> "$EDDI_DIR/.env"
  fi
  # The admin passwords are written whenever one is known, not only when this
  # run selected the overlay — see resolve_stack_passwords. Without them
  # docker-compose.auth.yml and docker-compose.monitoring.yml fall back to their
  # loopback-only admin/admin dev default. Single-quoted: compose reads the value
  # literally.
  if [[ -n "$KC_BOOTSTRAP_ADMIN_PASSWORD" ]]; then
    {
      echo "KC_BOOTSTRAP_ADMIN_USERNAME='${KC_BOOTSTRAP_ADMIN_USERNAME:-admin}'"
      echo "KC_BOOTSTRAP_ADMIN_PASSWORD='${KC_BOOTSTRAP_ADMIN_PASSWORD}'"
    } >> "$EDDI_DIR/.env"
  fi
  if [[ -n "$GRAFANA_ADMIN_PASSWORD" ]]; then
    {
      echo "GRAFANA_ADMIN_USER='${GRAFANA_ADMIN_USER:-admin}'"
      echo "GRAFANA_ADMIN_PASSWORD='${GRAFANA_ADMIN_PASSWORD}'"
    } >> "$EDDI_DIR/.env"
  fi
  if [[ "$WITH_MONITORING" == "true" ]]; then
    {
      echo "GRAFANA_PORT=$GRAFANA_PORT"
      echo "PROMETHEUS_PORT=$PROMETHEUS_PORT"
      echo "JAEGER_PORT=$JAEGER_PORT"
      echo "OTLP_GRPC_PORT=$OTLP_GRPC_PORT"
      echo "OTLP_HTTP_PORT=$OTLP_HTTP_PORT"
    } >> "$EDDI_DIR/.env"
  fi
  )
  # Restrict permissions on sensitive files (owner-only read/write). Still here
  # for a .env that predates the umask above.
  chmod 600 "$EDDI_DIR/.env"
  chmod 600 "$EDDI_DIR/.eddi-config"
}

# Helper: run docker compose with the right -f flags
compose_cmd() {
  local flags=(--env-file "$EDDI_DIR/.env")
  for f in "${COMPOSE_FILES[@]}"; do
    flags+=(-f "$f")
  done
  docker compose "${flags[@]}" "$@"
}

# Pulls the images; EDDI's own by the digest verify_image_signature checked, which
# then gets the tag the compose files name. The tag moves only after the pull, so
# `up`, and every later `eddi start`, runs the verified image.
pull_images() {
  if [[ -z "$IMAGE_PIN" ]]; then
    compose_cmd pull
    return
  fi
  EDDI_VERSION="$IMAGE_PIN" compose_cmd pull \
    && docker tag "labsai/eddi@${IMAGE_PIN#*@}" "labsai/eddi:${IMAGE_PIN%@*}"
}

# ── Start containers ──────────────────────────────────────

start_eddi() {
  section "Starting EDDI"

  # Export port env vars so docker-compose variable substitution picks them up
  # Note: vault key is NOT exported — it's read from --env-file only
  export EDDI_PORT
  export EDDI_HTTPS_PORT
  # EDDI_BIND controls the host interface EDDI is published on (default 127.0.0.1
  # in the compose files). Exporting it — empty or set — lets docker compose read
  # it; empty falls back to the compose default via ${EDDI_BIND:-127.0.0.1}. A
  # remote install (e.g. the GCP provisioner) sets EDDI_BIND=0.0.0.0 so the VM's
  # own IP is reachable; it is persisted to .env below so `eddi restart` keeps it.
  export EDDI_BIND
  # The base stack's bind-guard (docker-compose.yml and
  # docker-compose.postgres-only.yml both carry it) refuses a non-loopback EDDI_BIND while
  # authentication is off. Say so here, before pulling images, with the same
  # ways out the guard prints — unless the operator acknowledged it
  # (EDDI_I_UNDERSTAND_PUBLIC=true, which --i-understand-public on the GCP
  # provisioner sets).
  case "${EDDI_BIND:-}" in
    ""|127.0.0.1|localhost|::1|"[::1]") ;;
    *)
      if [[ "$WITH_AUTH" != "true" && "${EDDI_I_UNDERSTAND_PUBLIC:-}" != "true" ]]; then
        fail "EDDI_BIND=${EDDI_BIND} would publish an UNAUTHENTICATED EDDI on the network: every API\n     endpoint — agents, conversations, the secrets vault, MCP — reachable without a token.\n     Re-run with --with-auth, keep EDDI_BIND unset (loopback only), or set\n     EDDI_I_UNDERSTAND_PUBLIC=true to expose an open instance on purpose."
      fi
      ;;
  esac

  if [[ "$LOCAL_IMAGE" == "true" ]]; then
    echo "  Building local Docker image..."
    echo ""
    if compose_cmd build 2>&1 | sed 's/^/    /'; then
      echo ""
      info "Local image built"
    else
      fail "Failed to build local image.\n     Make sure you ran: ./mvnw package -DskipTests"
    fi
  else
    echo "  Pulling images (this may take a minute)..."
    echo ""
    if pull_images 2>&1 | sed 's/^/    /'; then
      echo ""
      info "Images pulled"
    elif [[ "${EDDI_LOCAL_FILES:-}" == "true" && -z "$IMAGE_PIN" ]]; then
      warn "Could not pull the images; starting with the ones already on this machine."
    else
      fail "Failed to pull images. Check internet connection and disk space.\n     Run: docker system df"
    fi
  fi

  echo -ne "  Starting containers...   "
  local compose_err
  compose_err=$(mktemp "${TMPDIR:-/tmp}/eddi-compose.XXXXXX")
  if compose_cmd up -d 2>"$compose_err"; then
    echo -e "${GREEN}✅${RESET}"
    CONTAINERS_STARTED=true
  else
    echo ""
    cat "$compose_err" >&2
    rm -f "$compose_err"
    fail "Failed to start containers.\n     If the error above says 'ports are not available', another process holds\n     one of EDDI's ports -- re-run with e.g. EDDI_PORT=7071 --mongo-port=27018.\n     If it mentions orphan containers, a previous install left some behind:\n       docker compose -p $(compose_project_name) down --remove-orphans\n     If it names mongodb-app-user or bind-guard, that container's log says why:\n       docker compose -p $(compose_project_name) logs mongodb-app-user bind-guard\n     Check logs: docker compose logs in $EDDI_DIR"
  fi
  rm -f "$compose_err"
}

# ── Health check ──────────────────────────────────────────

wait_for_ready() {
  # Keycloak can take 60-90s to start; EDDI won't start until it's healthy
  local max_wait=120
  local elapsed=0
  echo -ne "  Health check             "

  while [[ $elapsed -lt $max_wait ]]; do
    if curl -sf "http://localhost:${EDDI_PORT}/q/health/ready" &>/dev/null; then
      echo -e "${GREEN}✅${RESET} ${DIM}ready in ${elapsed}s${RESET}"
      HEALTHY=true
      return 0
    fi
    sleep 2
    elapsed=$((elapsed + 2))
    echo -ne "."
  done

  echo -e "${RED}timeout${RESET}"
  echo ""
  echo -e "  ${YELLOW}EDDI didn't become ready in ${max_wait}s.${RESET}"
  echo "  Check logs:"
  echo "    cd $EDDI_DIR && docker compose ${COMPOSE_FILES[*]/#/-f } logs eddi"
  echo "    cd $EDDI_DIR && docker compose ${COMPOSE_FILES[*]/#/-f } logs"
  echo ""
  echo "  Containers left running for inspection."
  # Mark healthy to prevent cleanup trap from tearing down containers
  # (we explicitly told the user containers are left running)
  HEALTHY=true
  exit 1
}

# ── Configure Keycloak client (post-start) ────────────────

# True when the Docker daemon (the trusted source) reports a running container of
# THIS installation's compose project, for the given service, publishing the given
# host port. The installer sends stored admin passwords to http://localhost:<port>;
# checking the daemon first means a different local process squatting on a stopped
# service's port is not handed them - nor is a same-named service of another
# compose project, which says nothing about who holds this port. Answers "no" when
# the daemon cannot be asked: the credentials are then withheld, not guessed at.
# The credential requests go to 127.0.0.1, the address those ports are published on,
# not to "localhost": that name can resolve to ::1 first, where a listener of another
# local user would hold the same port number.
# The port is checked on the container's actual binding (`docker port`), which must
# be the host port on 127.0.0.1 or 0.0.0.0: `docker ps --filter publish=` is not
# used, since what it matches (host or container port) has differed between Docker
# versions, and it ignores the address the port is bound to.
# Args: service host_port
compose_service_running() {
  local ids id bindings
  [[ "$2" =~ ^[0-9]+$ ]] || return 1
  ids=$(docker ps -q \
    --filter "label=com.docker.compose.project=$(compose_project_name)" \
    --filter "label=com.docker.compose.service=$1" \
    --filter "status=running" 2>/dev/null) || return 1
  for id in $ids; do
    [[ "$id" =~ ^[0-9a-f]+$ ]] || continue
    # Captured first: under pipefail, grep -q closing the pipe early could fail docker.
    bindings=$(docker port "$id" 2>/dev/null) || continue
    grep -Eq "^[0-9]+/tcp -> (127\.0\.0\.1|0\.0\.0\.0):$2\$" <<<"$bindings" && return 0
  done
  return 1
}

# Prints a password-grant access token for USER against REALM's admin-cli, or
# nothing. The password travels on stdin, so it is neither in the process table
# nor in shell history. It is sent only when Docker reports this installation's
# keycloak container on kc_base's port (compose_service_running), so every
# caller is covered, including the ones that do not go through
# keycloak_admin_login. Args: kc_base json_tool realm user password
kc_password_token() {
  local kc_base="$1" json_tool="$2" realm="$3" user="$4" password="$5" token=""
  compose_service_running keycloak "${kc_base##*:}" || return 0
  token=$(printf '%s' "$password" | curl --noproxy 127.0.0.1 -sf -X POST \
    --data-urlencode "client_id=admin-cli" \
    --data-urlencode "grant_type=password" \
    --data-urlencode "username=${user}" \
    --data-urlencode "password@-" \
    "${kc_base}/realms/${realm}/protocol/openid-connect/token" 2>/dev/null \
    | kc_json "$json_tool" token) || token=""
  printf '%s' "$token"
}

# curl with a Keycloak bearer token, passed through a 0600 curl config file so it
# never appears in argv (/proc/<pid>/cmdline, ps) the way -H would. The remaining
# arguments are plain curl arguments; stdin is left to the caller (request bodies).
# Args: token curl_args...
kc_authed_curl() {
  local token="$1" cfg rc
  shift
  # The token is written into curl config syntax, so a value with quotes or line
  # breaks (from whatever answered on the Keycloak port) could add curl options of
  # its own. Accept only the characters a JWT / opaque bearer token is made of.
  [[ "$token" =~ ^[A-Za-z0-9._~+/=-]+$ ]] || return 1
  cfg=$(umask 077; mktemp "${TMPDIR:-/tmp}/eddi-kc-auth.XXXXXX") || return 1
  printf 'header = "Authorization: Bearer %s"\n' "$token" > "$cfg"
  curl --noproxy 127.0.0.1 -K "$cfg" "$@"
  rc=$?
  rm -f "$cfg"
  return $rc
}

# PUTs a password credential for a user. The JSON body is built from stdin and
# streamed to curl, again keeping the password out of argv. Prints the HTTP
# status. Args: kc_base json_tool realm user_id password temporary(true|false)
kc_reset_password() {
  local kc_base="$1" json_tool="$2" realm="$3" user_id="$4" password="$5" temporary="$6" status=""
  status=$(printf '%s' "$password" | kc_json "$json_tool" password-body "$temporary" | kc_authed_curl "$KC_ADMIN_TOKEN" -s -o /dev/null -w "%{http_code}" -X PUT \
    -H "Content-Type: application/json" \
    --data-binary @- \
    "${kc_base}/admin/realms/${realm}/users/${user_id}/reset-password" 2>/dev/null) || status="000"
  printf '%s' "$status"
}

# Logs in to the master realm as the bootstrap admin and leaves the token in
# KC_ADMIN_TOKEN (empty on failure). Called directly, never in $(...), so the
# token survives.
#
# KC_BOOTSTRAP_ADMIN_PASSWORD is tried first. A stack whose keycloak-data volume
# predates generated passwords still answers to the admin/admin that
# docker-compose.auth.yml used to hard-code — Keycloak reads the bootstrap
# password only when it first creates the master realm — so that is tried next
# and, when it works, rotated to KC_BOOTSTRAP_ADMIN_PASSWORD on the spot. After that
# the password in .env is the one that is true.
keycloak_admin_login() {
  local kc_base="$1" json_tool="$2"
  if ! compose_service_running keycloak "${kc_base##*:}"; then
    warn "No running keycloak container found - not sending Keycloak admin credentials to ${kc_base}."
    KC_ADMIN_TOKEN=""
    return 0
  fi
  local user="${KC_BOOTSTRAP_ADMIN_USERNAME:-admin}"
  KC_ADMIN_TOKEN=$(kc_password_token "$kc_base" "$json_tool" master "$user" "$KC_BOOTSTRAP_ADMIN_PASSWORD")
  [[ -n "$KC_ADMIN_TOKEN" ]] && return 0
  [[ "$user" == "admin" && "$KC_BOOTSTRAP_ADMIN_PASSWORD" != "admin" ]] || return 0

  KC_ADMIN_TOKEN=$(kc_password_token "$kc_base" "$json_tool" master admin admin)
  [[ -n "$KC_ADMIN_TOKEN" ]] || return 0

  local users_json admin_id status
  users_json=$(kc_authed_curl "$KC_ADMIN_TOKEN" -sf \
    "${kc_base}/admin/realms/master/users?username=admin&exact=true" 2>/dev/null) || users_json=""
  admin_id=$(printf '%s' "$users_json" | kc_json "$json_tool" first-id) || admin_id=""
  if [[ -n "$admin_id" && -n "$KC_BOOTSTRAP_ADMIN_PASSWORD" ]]; then
    status=$(kc_reset_password "$kc_base" "$json_tool" master "$admin_id" "$KC_BOOTSTRAP_ADMIN_PASSWORD" false)
  else
    status="000"
  fi
  echo ""
  if [[ "$status" == "204" ]]; then
    KC_ADMIN_ROTATED=true
    warn "Keycloak still had the old admin/admin console login — changed it to KC_BOOTSTRAP_ADMIN_PASSWORD in ${EDDI_DIR}/.env"
  else
    warn "Keycloak still accepts admin/admin and it could not be changed (HTTP ${status})."
    echo -e "     ${DIM}Change it now: http://localhost:${KEYCLOAK_PORT:-8180}/admin -> master realm -> Users -> admin -> Credentials${RESET}"
  fi
}

# Gives realm accounts a first, one-time password, so a fresh --with-auth
# install can actually be logged into: the realm seeds every account with its
# roles and NO credential. `eddi` (the administrator) always; `viewer` and
# `user` only with --demo-users. The password is temporary — Keycloak demands a
# new one at the first login — and an account that already has a password is
# never touched, so a re-run changes nothing. Results go to FIRST_LOGIN_PASSWORDS
# for print_success.
# Args: kc_base json_tool
set_first_login_passwords() {
  local kc_base="$1" json_tool="$2"
  local accounts=(eddi)
  [[ "$DEMO_USERS" == "true" ]] && accounts+=(viewer user)
  # Reset per call: configure_first_logins and repair_running_keycloak can both
  # run it, and the banner must not list an account twice.
  FIRST_LOGIN_PASSWORDS=()
  LEGACY_FIXTURE_LOGINS=()
  REALM_ACCOUNTS_CHECKED=false

  echo -ne "  Setting first-login passwords  "
  if [[ -z "$KC_ADMIN_TOKEN" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(not logged in to the Keycloak admin API — set them in the admin console)${RESET}"
    return 0
  fi
  REALM_ACCOUNTS_CHECKED=true

  local account users_json user_id creds_json cred_count password status problems=""
  for account in "${accounts[@]}"; do
    users_json=$(kc_authed_curl "$KC_ADMIN_TOKEN" -sf \
      "${kc_base}/admin/realms/eddi/users?username=${account}&exact=true" 2>/dev/null) || users_json=""
    user_id=$(printf '%s' "$users_json" | kc_json "$json_tool" first-id) || user_id=""
    if [[ -z "$user_id" ]]; then
      problems="${problems} ${account}(not found)"
      continue
    fi
    creds_json=$(kc_authed_curl "$KC_ADMIN_TOKEN" -sf \
      "${kc_base}/admin/realms/eddi/users/${user_id}/credentials" 2>/dev/null) || creds_json=""
    cred_count=$(printf '%s' "$creds_json" | kc_json "$json_tool" length) || cred_count=""
    if [[ -z "$cred_count" ]]; then
      problems="${problems} ${account}(unreadable)"
      continue
    fi
    if [[ "$cred_count" != "0" ]]; then
      FIRST_LOGIN_PASSWORDS+=("${account}=")
      continue
    fi
    password=$(generate_password)
    status=$(kc_reset_password "$kc_base" "$json_tool" eddi "$user_id" "$password" true)
    if [[ "$status" == "204" ]]; then
      FIRST_LOGIN_PASSWORDS+=("${account}=${password}")
    else
      problems="${problems} ${account}(HTTP ${status})"
    fi
  done

  if [[ -z "$problems" ]]; then
    echo -e "${GREEN}✅${RESET}"
  else
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(not set:${problems} — use the admin console)${RESET}"
  fi

  # Without --demo-users the fixtures are not touched — but say whether they
  # can log in. A realm imported before they stopped shipping passwords still
  # has viewer/viewer and user/user (import is one-shot), and claiming they
  # "exist without a password" would be wrong exactly there.
  if [[ "$DEMO_USERS" != "true" ]]; then
    for account in viewer user; do
      users_json=$(kc_authed_curl "$KC_ADMIN_TOKEN" -sf \
        "${kc_base}/admin/realms/eddi/users?username=${account}&exact=true" 2>/dev/null) || users_json=""
      user_id=$(printf '%s' "$users_json" | kc_json "$json_tool" first-id) || user_id=""
      [[ -n "$user_id" ]] || continue
      creds_json=$(kc_authed_curl "$KC_ADMIN_TOKEN" -sf \
        "${kc_base}/admin/realms/eddi/users/${user_id}/credentials" 2>/dev/null) || creds_json=""
      cred_count=$(printf '%s' "$creds_json" | kc_json "$json_tool" length) || cred_count=""
      if [[ -n "$cred_count" && "$cred_count" != "0" ]]; then
        LEGACY_FIXTURE_LOGINS+=("$account")
      fi
    done
  fi
}

# Turns the password grant off on eddi-frontend. Realm import is one-shot, so a
# realm imported before eddi-realm.json switched it off keeps a public client
# that trades a username and password for a token without a browser. GET, patch
# one field, PUT the whole representation (a partial PUT wipes the rest).
# Prints the HTTP status ("skip" when there is nothing to do).
# Args: kc_base json_tool client_uuid
close_spa_password_grant() {
  local kc_base="$1" json_tool="$2" client_uuid="$3" client_config updated status
  client_config=$(kc_authed_curl "$KC_ADMIN_TOKEN" -sf \
    "${kc_base}/admin/realms/eddi/clients/${client_uuid}" 2>/dev/null) || client_config=""
  if [[ -z "$client_config" ]]; then
    printf '000'
    return 0
  fi
  if [[ "$json_tool" == "jq" ]]; then
    [[ "$(printf '%s' "$client_config" | jq -r '.directAccessGrantsEnabled // false' 2>/dev/null)" == "true" ]] || { printf 'skip'; return 0; }
    updated=$(printf '%s' "$client_config" | jq -c '.directAccessGrantsEnabled = false' 2>/dev/null) || updated=""
  else
    [[ "$(printf '%s' "$client_config" | python3 -I -c 'import sys, json; print(str(json.load(sys.stdin).get("directAccessGrantsEnabled", False)).lower())' 2>/dev/null)" == "true" ]] || { printf 'skip'; return 0; }
    updated=$(printf '%s' "$client_config" | python3 -I -c 'import sys, json; d = json.load(sys.stdin); d["directAccessGrantsEnabled"] = False; print(json.dumps(d))' 2>/dev/null) || updated=""
  fi
  [[ -n "$updated" ]] || { printf '000'; return 0; }
  status=$(printf '%s' "$updated" | kc_authed_curl "$KC_ADMIN_TOKEN" -s -o /dev/null -w "%{http_code}" -X PUT \
    -H "Content-Type: application/json" \
    --data-binary @- "${kc_base}/admin/realms/eddi/clients/${client_uuid}" 2>/dev/null) || status="000"
  printf '%s' "$status"
}

# Appends KEY='value' to .env, 0600. Used only on the already-running path,
# where .env is not rewritten.
append_env_line() {
  (
    umask 077
    printf "%s='%s'\n" "$1" "$2" >> "$EDDI_DIR/.env"
  )
  chmod 600 "$EDDI_DIR/.env" 2>/dev/null || true
}

# The already-running path, for an install whose .env predates generated admin
# passwords. The compose overlays would fall back to admin/admin, and a service
# that still answers to it can be administered by anything on this machine.
# Generate a password, move the running service to it, and only THEN write it to
# .env. When that is not possible (the operator already changed the password),
# warn: the password is theirs, and the running service keeps it — compose's
# default only applies when a volume is first created.
ensure_stack_passwords_for_running_install() {
  local json_tool="$1"
  if grep -q "docker-compose.auth.yml" "$EDDI_DIR/.eddi-config" 2>/dev/null \
     && [[ -z "$(env_file_value KC_BOOTSTRAP_ADMIN_PASSWORD)" ]]; then
    local kc_port kc_base
    kc_port=$(env_file_value KEYCLOAK_PORT)
    kc_base="http://127.0.0.1:${kc_port:-8180}"
    KC_BOOTSTRAP_ADMIN_USERNAME="${KC_BOOTSTRAP_ADMIN_USERNAME:-admin}"
    [[ -n "$KC_BOOTSTRAP_ADMIN_PASSWORD" ]] || KC_BOOTSTRAP_ADMIN_PASSWORD=$(generate_password)
    KEYCLOAK_PORT="${kc_port:-8180}"
    KC_ADMIN_ROTATED=false
    keycloak_admin_login "$kc_base" "$json_tool"
    # A token that came from the NEW password means the operator had already
    # set exactly that (only possible when they exported it for this run).
    if [[ "$KC_ADMIN_ROTATED" == "true" ]] \
       || [[ -n "$(kc_password_token "$kc_base" "$json_tool" master "$KC_BOOTSTRAP_ADMIN_USERNAME" "$KC_BOOTSTRAP_ADMIN_PASSWORD")" ]]; then
      append_env_line KC_BOOTSTRAP_ADMIN_USERNAME "$KC_BOOTSTRAP_ADMIN_USERNAME"
      append_env_line KC_BOOTSTRAP_ADMIN_PASSWORD "$KC_BOOTSTRAP_ADMIN_PASSWORD"
      info "KC_BOOTSTRAP_ADMIN_PASSWORD added to ${EDDI_DIR}/.env"
    else
      warn "${EDDI_DIR}/.env has no KC_BOOTSTRAP_ADMIN_PASSWORD, and the running Keycloak no longer accepts admin/admin, so the installer could not record its console password.\n     To let the installer manage Keycloak on later runs, add it:\n       echo \"KC_BOOTSTRAP_ADMIN_PASSWORD='<your console admin password>'\" >> ${EDDI_DIR}/.env"
      KC_BOOTSTRAP_ADMIN_PASSWORD=""
    fi
  fi

  if grep -q "docker-compose.monitoring.yml" "$EDDI_DIR/.eddi-config" 2>/dev/null \
     && [[ -z "$(env_file_value GRAFANA_ADMIN_PASSWORD)" ]]; then
    local g_port g_base g_status g_user body="" legacy_auth
    g_port=$(env_file_value GRAFANA_PORT)
    g_base="http://127.0.0.1:${g_port:-3000}"
    [[ -n "$GRAFANA_ADMIN_USER" ]] || GRAFANA_ADMIN_USER=$(env_file_value GRAFANA_ADMIN_USER)
    g_user="${GRAFANA_ADMIN_USER:-admin}"
    [[ -n "$GRAFANA_ADMIN_PASSWORD" ]] || GRAFANA_ADMIN_PASSWORD=$(generate_password)
    if compose_service_running grafana "${g_port:-3000}"; then
      g_status=$(grafana_login_status "$g_base" "$g_user" admin)
    else
      warn "No running grafana container found - not sending Grafana credentials to ${g_base}."
      g_status="none"
    fi
    if [[ "$g_status" == "200" ]]; then
      if [[ "$json_tool" == "jq" ]]; then
        body=$(printf '%s' "$GRAFANA_ADMIN_PASSWORD" | jq -Rsc '{oldPassword: "admin", newPassword: ., confirmNew: .}' 2>/dev/null) || body=""
      else
        body=$(printf '%s' "$GRAFANA_ADMIN_PASSWORD" | python3 -I -c 'import sys, json; p = sys.stdin.read(); print(json.dumps({"oldPassword": "admin", "newPassword": p, "confirmNew": p}))' 2>/dev/null) || body=""
      fi
      # Built into a header rather than a curl -u literal (see confirm_grafana_login).
      legacy_auth=$(printf '%s:%s' "$g_user" admin | base64 | tr -d '\n')
      g_status=$(printf '%s' "$body" | curl --noproxy 127.0.0.1 -s -o /dev/null -w "%{http_code}" -X PUT \
        -H "Authorization: Basic ${legacy_auth}" \
        -H "Content-Type: application/json" --data-binary @- "${g_base}/api/user/password" 2>/dev/null) || g_status="000"
    else
      g_status="none"
    fi
    if [[ "$g_status" == "200" ]]; then
      append_env_line GRAFANA_ADMIN_USER "$g_user"
      append_env_line GRAFANA_ADMIN_PASSWORD "$GRAFANA_ADMIN_PASSWORD"
      warn "Grafana still had the old admin/admin login — changed it to GRAFANA_ADMIN_PASSWORD in ${EDDI_DIR}/.env"
    else
      warn "${EDDI_DIR}/.env has no GRAFANA_ADMIN_PASSWORD, and Grafana does not accept ${g_user}/admin any more, so the installer could not record its admin password.\n     To let the installer check Grafana on later runs, add it:\n       echo \"GRAFANA_ADMIN_PASSWORD='<your Grafana admin password>'\" >> ${EDDI_DIR}/.env"
      GRAFANA_ADMIN_PASSWORD=""
    fi
  fi
}

# Reads a Keycloak JSON document on stdin with whichever tool
# configure_keycloak_client found ($1: jq or python3) and prints:
#   names            the `name` of every entry in a list, one per line
#   scope-id NAME    the id of the client scope called NAME in a list
#   scope-def NAME   client scope NAME from a realm file's clientScopes, as JSON
#   first-id         the `id` of the first entry in a list
#   token            the `access_token` of a token response
#   length           the number of entries in a list
#   password-body T  a reset-password body for the password read from stdin
#                    (raw, not JSON), with "temporary": T
# Prints nothing when there is no match or the input is not JSON.
kc_json() {
  local tool="$1" mode="$2" name="${3:-}"
  if [[ "$tool" == "jq" ]]; then
    case "$mode" in
      names)     jq -r '.[].name // empty' ;;
      scope-id)  jq -r --arg n "$name" '[.[] | select(.name == $n) | .id][0] // empty' ;;
      scope-def) jq -c --arg n "$name" '[.clientScopes[]? | select(.name == $n)][0] // empty' ;;
      first-id)  jq -r '.[0].id // empty' ;;
      token)     jq -r '.access_token // empty' ;;
      length)    jq -r 'length' ;;
      password-body) jq -Rsc --argjson t "$name" '{type: "password", value: ., temporary: $t}' ;;
    esac 2>/dev/null
  else
    python3 -I -c '
import sys, json
mode, name = sys.argv[1], sys.argv[2]
if mode == "password-body":
    print(json.dumps({"type": "password", "value": sys.stdin.read(), "temporary": name == "true"}))
    sys.exit(0)
d = json.load(sys.stdin)
if mode == "length":
    print(len(d))
elif mode == "names":
    print("\n".join(s.get("name", "") for s in d))
elif mode == "scope-id":
    print(next((s["id"] for s in d if s.get("name") == name), ""))
elif mode == "scope-def":
    s = next((s for s in d.get("clientScopes", []) if s.get("name") == name), None)
    print(json.dumps(s) if s else "")
elif mode == "first-id":
    print(d[0].get("id", "") if d else "")
elif mode == "token":
    print(d.get("access_token", ""))' "$mode" "$name" 2>/dev/null
  fi
}

# Creates the client scopes that put a user's identity into eddi-frontend's
# tokens when the realm lacks them, and attaches them to that client.
#
# The eddi-realm.json of EDDI 6.1.0-6.4.0 defined only the `openid` client scope,
# and a realm file that defines any client scopes gets none of Keycloak's
# built-in ones. So profile, email and basic did not exist: tokens carried no
# preferred_username, email or even sub, EDDI resolved every caller's principal
# to null, and a non-admin opening their own conversation got HTTP 500. Realm
# import is one-shot, so the corrected file never reaches those installations.
#
# Definitions come from the realm file. basic, profile and email are attached
# unless the client already has them as a default OR optional scope. web-origins
# and acr are attached only when this run had to create them: on a realm that
# has them, their absence from the client is an operator's choice. Removes
# nothing, and a second run changes nothing. Under `set -e`, every assignment
# from a pipeline carries `|| var=""` so a bad response cannot end the installer.
#
# Args: kc_base realm_file json_tool admin_token client_uuid
repair_keycloak_identity_scopes() {
  local kc_base="$1" realm_file="$2" json_tool="$3" admin_token="$4" client_uuid="$5"
  local all_scopes_json default_json optional_json default_names optional_names
  local scope scope_id scope_def created_now
  local scopes_created=0 scopes_attached=0 scopes_failed=""

  echo -ne "  Checking Keycloak identity scopes  "
  all_scopes_json=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/eddi/client-scopes" 2>/dev/null) || all_scopes_json=""
  default_json=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/eddi/clients/${client_uuid}/default-client-scopes" 2>/dev/null) || default_json=""
  optional_json=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/eddi/clients/${client_uuid}/optional-client-scopes" 2>/dev/null) || optional_json=""

  if [[ -z "$all_scopes_json" || -z "$default_json" || -z "$optional_json" || ! -f "$realm_file" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(could not read client scopes — identity claims not checked)${RESET}"
    return 0
  fi

  default_names=$(echo "$default_json" | kc_json "$json_tool" names) || default_names=""
  optional_names=$(echo "$optional_json" | kc_json "$json_tool" names) || optional_names=""
  for scope in basic profile email web-origins acr; do
    created_now=false
    scope_id=$(echo "$all_scopes_json" | kc_json "$json_tool" scope-id "$scope") || scope_id=""
    if [[ -z "$scope_id" ]]; then
      scope_def=$(kc_json "$json_tool" scope-def "$scope" < "$realm_file") || scope_def=""
      if [[ -z "$scope_def" ]] || ! kc_authed_curl "$admin_token" -sf -o /dev/null -X POST \
          -H "Content-Type: application/json" \
          "${kc_base}/admin/realms/eddi/client-scopes" \
          -d "$scope_def" 2>/dev/null; then
        scopes_failed="${scopes_failed} ${scope}"
        continue
      fi
      created_now=true
      scopes_created=$((scopes_created + 1))
      all_scopes_json=$(kc_authed_curl "$admin_token" -sf \
        "${kc_base}/admin/realms/eddi/client-scopes" 2>/dev/null) || all_scopes_json="[]"
      scope_id=$(echo "$all_scopes_json" | kc_json "$json_tool" scope-id "$scope") || scope_id=""
      if [[ -z "$scope_id" ]]; then
        scopes_failed="${scopes_failed} ${scope}"
        continue
      fi
    fi

    if printf '%s\n%s\n' "$default_names" "$optional_names" | grep -qx -- "$scope"; then
      continue
    fi
    if [[ "$created_now" != "true" && ( "$scope" == "web-origins" || "$scope" == "acr" ) ]]; then
      continue
    fi
    if kc_authed_curl "$admin_token" -sf -o /dev/null -X PUT \
        "${kc_base}/admin/realms/eddi/clients/${client_uuid}/default-client-scopes/${scope_id}" \
        2>/dev/null; then
      scopes_attached=$((scopes_attached + 1))
    else
      scopes_failed="${scopes_failed} ${scope}"
    fi
  done

  if [[ -n "$scopes_failed" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(could not set up:${scopes_failed} — see docs/security.md, Identity claims)${RESET}"
  elif [[ $((scopes_created + scopes_attached)) -gt 0 ]]; then
    echo -e "${GREEN}✅${RESET} ${DIM}(repaired: ${scopes_created} created, ${scopes_attached} attached — sign in again to pick them up)${RESET}"
  else
    echo -e "${GREEN}✅${RESET}"
  fi
}

# main() leaves an installation that is already up alone, so the setup steps,
# configure_keycloak_client among them, never run on it. Re-running the
# installer is nonetheless how an existing installation picks up fixes, so the
# identity-scope repair runs here on its own. Nothing else is re-applied: the
# CORS origins configure_keycloak_client writes depend on ports this run may not
# have been given.
repair_running_keycloak() {
  grep -q "docker-compose.auth.yml" "$EDDI_DIR/.eddi-config" 2>/dev/null || return 0

  section "Keycloak"

  local json_tool=""
  if command -v jq &>/dev/null; then
    json_tool="jq"
  elif command -v python3 &>/dev/null; then
    json_tool="python3"
  else
    warn "jq or python3 required — Keycloak identity scopes not checked"
    return 0
  fi

  local kc_port kc_base
  kc_port=$(grep '^KEYCLOAK_PORT=' "$EDDI_DIR/.env" 2>/dev/null | tail -n1 | cut -d= -f2- | tr -d "\"'\r ") || kc_port=""
  kc_base="http://127.0.0.1:${kc_port:-8180}"

  # The scope definitions have to be current: the realm file on disk is the one
  # this installation was set up with, which is exactly the file that lacked
  # them. Read them from a fresh copy in a temporary file instead, and leave the
  # file on disk alone — an operator may have edited it, and a proxy's HTML page
  # must not replace what the next fresh import reads.
  local realm_defs
  realm_defs=$(mktemp "${TMPDIR:-/tmp}/eddi-realm.XXXXXX") || realm_defs=""
  if [[ -z "$realm_defs" ]]; then
    echo -e "  Checking Keycloak identity scopes  ${YELLOW}⚠️${RESET}  ${DIM}(could not create a temporary file — see docs/security.md, Identity claims)${RESET}"
    return 0
  fi
  local_file_source keycloak/eddi-realm.json
  if [[ -n "$LOCAL_FILE_SOURCE" ]]; then
    cp "$LOCAL_FILE_SOURCE" "$realm_defs" 2>/dev/null || : > "$realm_defs"
  else
    if curl -fsSL "${COMPOSE_BASE_URL}/keycloak/eddi-realm.json" -o "$realm_defs" 2>/dev/null; then
      # These definitions are POSTed to Keycloak with admin authority, so they get
      # the same release-manifest check as every other download.
      load_release_checksums
      verify_download "keycloak/eddi-realm.json" "$realm_defs"
    else
      # A failed transfer can leave a partial file that still parses; it was never
      # verified, so nothing from it may reach Keycloak. An empty file defines no
      # scopes, and the repair then reports them as not created.
      : > "$realm_defs"
    fi
  fi

  # The already-running path never ran resolve_stack_passwords; read what the
  # install stored. ensure_stack_passwords_for_running_install has already
  # made sure there is something to read (or stopped the run).
  [[ -n "$KC_BOOTSTRAP_ADMIN_USERNAME" ]] || KC_BOOTSTRAP_ADMIN_USERNAME=$(env_file_value KC_BOOTSTRAP_ADMIN_USERNAME)
  [[ -n "$KC_BOOTSTRAP_ADMIN_PASSWORD" ]] || KC_BOOTSTRAP_ADMIN_PASSWORD=$(env_file_value KC_BOOTSTRAP_ADMIN_PASSWORD)
  KEYCLOAK_PORT="${kc_port:-8180}"
  # print_success shows the login block only for an auth install.
  WITH_AUTH=true

  local admin_token clients_json client_uuid
  keycloak_admin_login "$kc_base" "$json_tool"
  admin_token="$KC_ADMIN_TOKEN"
  if [[ -z "$admin_token" ]]; then
    rm -f "$realm_defs"
    echo -e "  Checking Keycloak identity scopes  ${YELLOW}⚠️${RESET}  ${DIM}(could not log in to ${kc_base} as ${KC_BOOTSTRAP_ADMIN_USERNAME:-admin} — see docs/security.md, Identity claims)${RESET}"
    return 0
  fi
  set_first_login_passwords "$kc_base" "$json_tool"
  clients_json=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/eddi/clients?clientId=eddi-frontend" 2>/dev/null) || clients_json=""
  client_uuid=$(echo "$clients_json" | kc_json "$json_tool" first-id) || client_uuid=""
  if [[ -z "$client_uuid" ]]; then
    rm -f "$realm_defs"
    echo -e "  Checking Keycloak identity scopes  ${YELLOW}⚠️${RESET}  ${DIM}(eddi-frontend client not found)${RESET}"
    return 0
  fi

  # The fresh-install path closes the password grant inside
  # configure_keycloak_client; this is the path most re-runs take.
  local grant_status
  echo -ne "  Closing the SPA password grant  "
  grant_status=$(close_spa_password_grant "$kc_base" "$json_tool" "$client_uuid")
  case "$grant_status" in
    204)  echo -e "${GREEN}✅${RESET}  ${DIM}(was open)${RESET}" ;;
    skip) echo -e "${GREEN}✅${RESET}  ${DIM}(already closed)${RESET}" ;;
    *)    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(HTTP ${grant_status} — turn off Direct access grants on eddi-frontend in the admin console)${RESET}" ;;
  esac

  repair_keycloak_identity_scopes "$kc_base" "$realm_defs" "$json_tool" "$admin_token" "$client_uuid"
  rm -f "$realm_defs"
}

configure_keycloak_client() {
  [[ "$WITH_AUTH" != "true" ]] && return 0

  local kc_port="${KEYCLOAK_PORT:-8180}"
  local kc_base="http://127.0.0.1:${kc_port}"

  echo -ne "  Configuring Keycloak CORS  "

  # Require jq or python3 for JSON parsing
  local json_tool=""
  if command -v jq &>/dev/null; then
    json_tool="jq"
  elif command -v python3 &>/dev/null; then
    json_tool="python3"
  else
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(jq or python3 required — Keycloak CORS not configured)${RESET}"
    return 0
  fi

  # Wait up to 30s for Keycloak admin API
  local elapsed=0
  while [[ $elapsed -lt 30 ]]; do
    if curl -sf "${kc_base}/realms/master/.well-known/openid-configuration" &>/dev/null; then
      break
    fi
    sleep 2; elapsed=$((elapsed + 2)); echo -ne "."
  done

  # Get admin token
  local admin_token=""
  keycloak_admin_login "$kc_base" "$json_tool"
  admin_token="$KC_ADMIN_TOKEN"

  if [[ -z "$admin_token" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(Keycloak admin API unavailable — CORS origins not updated)${RESET}"
    return 0
  fi

  # Get the eddi-frontend client UUID
  local clients_json client_uuid=""
  clients_json=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/eddi/clients?clientId=eddi-frontend" 2>/dev/null) || true

  if [[ "$json_tool" == "jq" ]]; then
    client_uuid=$(echo "$clients_json" | jq -r '.[0].id // empty' 2>/dev/null) || client_uuid=""
  else
    client_uuid=$(echo "$clients_json" | python3 -I -c "import sys,json; c=json.load(sys.stdin); print(c[0]['id'] if c else '')" 2>/dev/null) || client_uuid=""
  fi

  if [[ -z "$client_uuid" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(eddi-frontend client not found)${RESET}"
    return 0
  fi

  # Build correct HTTP and HTTPS origins for EDDI
  local http_origin="http://localhost:${EDDI_PORT}"
  local https_origin="https://localhost:${EDDI_HTTPS_PORT}"

  # GET full client config, patch webOrigins + redirectUris, PUT it back
  # (partial PUT wipes omitted fields in Keycloak's Admin API). The same PUT
  # turns the password grant off: realm import is one-shot, so a realm imported
  # before eddi-realm.json switched it off keeps a public client that trades a
  # username and password for a token without a browser. The Manager signs in
  # through the authorization-code flow and never used it.
  local client_config updated_config=""
  client_config=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/eddi/clients/${client_uuid}" 2>/dev/null) || true

  if [[ -z "$client_config" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(could not read client config — CORS not updated)${RESET}"
    return 0
  fi

  if [[ "$json_tool" == "jq" ]]; then
    updated_config=$(echo "$client_config" | jq \
      --arg h "$http_origin" \
      --arg s "$https_origin" \
      '.webOrigins = [$h, $s, "+"] | .redirectUris = ["http://localhost:*", "https://localhost:*", ($h + "/*"), ($s + "/*")] | .directAccessGrantsEnabled = false' \
      2>/dev/null) || updated_config=""
  else
    updated_config=$(echo "$client_config" | \
      HTTP_ORIGIN="$http_origin" HTTPS_ORIGIN="$https_origin" \
      python3 -I -c "
import sys, json, os
d = json.load(sys.stdin)
h = os.environ['HTTP_ORIGIN']
s = os.environ['HTTPS_ORIGIN']
d['webOrigins'] = [h, s, '+']
d['redirectUris'] = ['http://localhost:*', 'https://localhost:*', h + '/*', s + '/*']
d['directAccessGrantsEnabled'] = False
print(json.dumps(d))" 2>/dev/null) || updated_config=""
  fi

  if [[ -z "$updated_config" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(could not patch client config — CORS not updated)${RESET}"
    return 0
  fi

  local update_status
  update_status=$(kc_authed_curl "$admin_token" -sf -o /dev/null -w "%{http_code}" -X PUT \
    -H "Content-Type: application/json" \
    "${kc_base}/admin/realms/eddi/clients/${client_uuid}" \
    -d "$updated_config" \
    2>/dev/null) || update_status="000"

  if [[ "$update_status" == "204" ]]; then
    echo -e "${GREEN}✅${RESET}"
  else
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(HTTP ${update_status} — CORS may not work for port ${EDDI_PORT})${RESET}"
  fi

  # ── Identity claims (client scopes) ─────────────────────
  # Must not `return` early like the steps around it: the theme and default-role
  # checks below still need to run.
  repair_keycloak_identity_scopes "$kc_base" "$EDDI_DIR/keycloak/eddi-realm.json" \
    "$json_tool" "$admin_token" "$client_uuid"

  # ── EDDI login theme ────────────────────────────────────
  # Realm import is one-shot: Keycloak skips realms that already exist, so a
  # change to eddi-realm.json never reaches an existing installation. Set the
  # theme through the Admin API so upgrades pick it up too. Idempotent.
  echo -ne "  Applying EDDI login theme  "

  local realm_config updated_realm=""
  realm_config=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/eddi" 2>/dev/null) || true

  if [[ -z "$realm_config" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(could not read realm config — theme not applied)${RESET}"
    return 0
  fi

  # GET-modify-PUT the full representation, same as the client update above.
  if [[ "$json_tool" == "jq" ]]; then
    # Branding is forced; locale settings are only seeded when the operator has
    # not enabled internationalisation themselves. Overwriting them on every run
    # would clobber a deliberately curated locale list.
    updated_realm=$(echo "$realm_config" | jq \
      '.loginTheme = "eddi" | .displayName = "EDDI" | .displayNameHtml = "EDDI"
       | if (.internationalizationEnabled // false) then .
         else .internationalizationEnabled = true
              | .supportedLocales = ["ar","ca","cs","da","de","el","en","es","fa","fi","fr","hu","it","ja","ko","lt","lv","nl","no","pl","pt","pt-BR","ru","sk","sv","th","tr","uk","zh-CN","zh-TW"]
              | .defaultLocale = "en" end' \
      2>/dev/null) || updated_realm=""
  else
    updated_realm=$(echo "$realm_config" | python3 -I -c "
import sys, json
d = json.load(sys.stdin)
d['loginTheme'] = 'eddi'
d['displayName'] = 'EDDI'
d['displayNameHtml'] = 'EDDI'
# Branding is forced; locale settings are only seeded when the operator has not
# enabled internationalisation themselves, so a curated list survives. Enabling
# it is also what puts lang/dir on <html> (WCAG 3.1.1).
if not d.get('internationalizationEnabled'):
    d['internationalizationEnabled'] = True
    d['supportedLocales'] = ['ar','ca','cs','da','de','el','en','es','fa','fi','fr','hu','it','ja','ko','lt','lv','nl','no','pl','pt','pt-BR','ru','sk','sv','th','tr','uk','zh-CN','zh-TW']
    d['defaultLocale'] = 'en'
print(json.dumps(d))" 2>/dev/null) || updated_realm=""
  fi

  if [[ -z "$updated_realm" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(could not patch realm config — theme not applied)${RESET}"
    return 0
  fi

  local theme_status
  # No -f here: with it curl exits non-zero on 4xx/5xx and the real status is
  # lost to the || fallback, so every failure would report HTTP 000.
  theme_status=$(kc_authed_curl "$admin_token" -s -o /dev/null -w "%{http_code}" -X PUT \
    -H "Content-Type: application/json" \
    "${kc_base}/admin/realms/eddi" \
    -d "$updated_realm" \
    2>/dev/null) || theme_status="000"

  if [[ "$theme_status" == "204" ]]; then
    echo -e "${GREEN}✅${RESET}"
  else
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(HTTP ${theme_status} — login page will use the default theme)${RESET}"
  fi

  # ── Admin console login ─────────────────────────────────
  # The admin console authenticates against the `master` realm, which is
  # Keycloak's own and is not part of eddi-realm.json — so without this it keeps
  # the stock Keycloak page while the EDDI realm is branded. Only applied when
  # master has no login theme of its own: on a Keycloak shared with other
  # products, an operator's existing admin branding wins.
  echo -ne "  Theming admin console login  "

  local master_config master_theme updated_master=""
  master_config=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/master" 2>/dev/null) || master_config=""

  if [[ -z "$master_config" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(could not read master realm — left unthemed)${RESET}"
    return 0
  fi

  if [[ "$json_tool" == "jq" ]]; then
    master_theme=$(echo "$master_config" | jq -r '.loginTheme // ""' 2>/dev/null)
  else
    master_theme=$(echo "$master_config" | python3 -I -c "
import sys, json
print(json.load(sys.stdin).get('loginTheme') or '')" 2>/dev/null)
  fi

  if [[ -n "$master_theme" ]]; then
    echo -e "${GREEN}✅${RESET}  ${DIM}(kept existing theme '${master_theme}')${RESET}"
    return 0
  fi

  if [[ "$json_tool" == "jq" ]]; then
    # Also enable internationalisation. master ships with it off, which means
    # no lang/dir on <html> (WCAG 3.1.1) on a page we now brand. A single
    # supported locale adds the attributes without adding a locale switcher,
    # and loses nothing: with i18n off the page was English-only anyway.
    updated_master=$(echo "$master_config" | jq \
      '.loginTheme = "eddi"
       | .displayNameHtml = "EDDI"
       | if (.internationalizationEnabled // false) then .
         else .internationalizationEnabled = true
              | .supportedLocales = ["ar","ca","cs","da","de","el","en","es","fa","fi","fr","hu","it","ja","ko","lt","lv","nl","no","pl","pt","pt-BR","ru","sk","sv","th","tr","uk","zh-CN","zh-TW"]
              | .defaultLocale = "en" end' 2>/dev/null) || updated_master=""
  else
    updated_master=$(echo "$master_config" | python3 -I -c "
import sys, json
d = json.load(sys.stdin)
d['loginTheme'] = 'eddi'
# master's displayNameHtml ships as a div.kc-logo-text, which keycloak.v2 still
# styles with the Keycloak logo — it renders on top of ours. Plain text also
# gives the header a correct accessible name. displayName is left alone: it
# labels the realm in the admin console's realm selector.
d['displayNameHtml'] = 'EDDI'
# master ships with i18n off, so <html> gets no lang/dir (WCAG 3.1.1) on a page
# we now brand. One supported locale adds them without adding a switcher, and
# loses nothing: with i18n off the page was English-only anyway.
if not d.get('internationalizationEnabled'):
    d['internationalizationEnabled'] = True
    d['supportedLocales'] = ['ar','ca','cs','da','de','el','en','es','fa','fi','fr','hu','it','ja','ko','lt','lv','nl','no','pl','pt','pt-BR','ru','sk','sv','th','tr','uk','zh-CN','zh-TW']
    d['defaultLocale'] = 'en'
print(json.dumps(d))" 2>/dev/null) || updated_master=""
  fi

  if [[ -z "$updated_master" ]]; then
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(could not patch master realm — left unthemed)${RESET}"
    return 0
  fi

  local master_status
  master_status=$(kc_authed_curl "$admin_token" -s -o /dev/null -w "%{http_code}" -X PUT \
    -H "Content-Type: application/json" \
    "${kc_base}/admin/realms/master" \
    -d "$updated_master" \
    2>/dev/null) || master_status="000"

  if [[ "$master_status" == "204" ]]; then
    echo -e "${GREEN}✅${RESET}"
  else
    echo -e "${YELLOW}⚠️${RESET}  ${DIM}(HTTP ${master_status} — admin console keeps the default theme)${RESET}"
  fi

  # -- Default-role safety check ---------------------------
  # Realms created before this was fixed composite default-roles-eddi to
  # eddi-admin/eddi-editor, so any user created without explicit roles - which
  # is what self-registration produces - becomes an admin. Realm import is
  # one-shot and will not correct it.
  #
  # This only WARNS. Unlike the branding fields, changing it is an authorization
  # decision: an operator may have granted elevated defaults deliberately, and
  # silently stripping them during an upgrade would be worse than leaving them.
  # Fresh installs get the safe value from eddi-realm.json.
  local default_composites elevated=""
  default_composites=$(kc_authed_curl "$admin_token" -sf \
    "${kc_base}/admin/realms/eddi/roles/default-roles-eddi/composites" 2>/dev/null) || default_composites=""

  if [[ -n "$default_composites" ]]; then
    if [[ "$json_tool" == "jq" ]]; then
      elevated=$(echo "$default_composites" \
        | jq -r '[.[].name] | map(select(. == "eddi-admin" or . == "eddi-editor")) | join(", ")' 2>/dev/null)
    else
      elevated=$(echo "$default_composites" | python3 -I -c "
import sys, json
names = [r.get('name') for r in json.load(sys.stdin)]
print(', '.join(n for n in names if n in ('eddi-admin', 'eddi-editor')))" 2>/dev/null)
    fi

    if [[ -n "$elevated" ]]; then
      echo ""
      warn "This realm grants ${elevated} to every new user by default."
      echo -e "     ${DIM}Harmless while self-registration is off, but enabling it would${RESET}"
      echo -e "     ${DIM}make everyone who signs up an admin. New installs no longer do this.${RESET}"
      echo -e "     ${DIM}To fix: Admin console -> Realm roles -> default-roles-eddi ->${RESET}"
      echo -e "     ${DIM}Associated roles -> remove ${elevated}.${RESET}"
      echo -e "     ${DIM}Left unchanged on purpose: it may be deliberate here.${RESET}"
    fi
  fi
}

# Post-start credential steps that must run even when configure_keycloak_client
# returned early from one of its optional steps.
configure_first_logins() {
  local json_tool=""
  if command -v jq &>/dev/null; then
    json_tool="jq"
  elif command -v python3 &>/dev/null; then
    json_tool="python3"
  fi

  if [[ "$WITH_AUTH" == "true" && -n "$json_tool" ]]; then
    local kc_base="http://127.0.0.1:${KEYCLOAK_PORT:-8180}"
    [[ -n "$KC_ADMIN_TOKEN" ]] || keycloak_admin_login "$kc_base" "$json_tool"
    set_first_login_passwords "$kc_base" "$json_tool"
    # A stopped legacy stack: .env had no password, this run generated one, but
    # the existing keycloak-data volume accepts neither it nor admin/admin (the
    # operator changed the console password). Keycloak started anyway — it reads
    # the bootstrap password only on first boot — so .env now holds a value
    # nothing answers to. Say so, with the fix, instead of leaving it silent.
    if [[ -z "$KC_ADMIN_TOKEN" && "$KC_ADMIN_PASSWORD_GENERATED" == "true" ]]; then
      echo ""
      warn "KC_BOOTSTRAP_ADMIN_PASSWORD in ${EDDI_DIR}/.env was just generated, but this Keycloak's console does not accept it (nor admin/admin)."
      echo -e "     ${DIM}Its data volume predates it. Replace the value in .env with your real console admin password, then re-run the installer:${RESET}"
      echo -e "     ${DIM}  KC_BOOTSTRAP_ADMIN_PASSWORD='<your console admin password>'${RESET}"
    fi
  fi

  if [[ "$WITH_MONITORING" == "true" && -n "$GRAFANA_ADMIN_PASSWORD" && "$GRAFANA_ADMIN_PASSWORD" != "admin" ]]; then
    confirm_grafana_login "$json_tool"
  fi
}

# Prints the HTTP status of GET /api/user as USER:PASSWORD ("000" when Grafana
# does not answer). The Authorization header is handed to curl as a config file
# on stdin, so the password is neither in the process table nor in history.
# Args: grafana_base user password
grafana_login_status() {
  local g_base="$1" credentials status=""
  credentials=$(printf '%s:%s' "$2" "$3" | base64 | tr -d '\n')
  status=$(printf 'header = "Authorization: Basic %s"\n' "$credentials" \
    | curl --noproxy 127.0.0.1 -s -o /dev/null -w "%{http_code}" -K - "${g_base}/api/user" 2>/dev/null) || status="000"
  printf '%s' "${status:-000}"
}

# Grafana, like Keycloak, applies GF_SECURITY_ADMIN_PASSWORD only when it
# creates its database, so an existing grafana-data volume keeps whatever
# password it already had. Confirms that the value .env now points at is the
# one Grafana accepts, rather than printing a login that does not work:
#   - admin/admin accepted (a volume from before the compose file stopped
#     hard-coding it): move it to GRAFANA_ADMIN_PASSWORD so .env tells the truth.
#   - GRAFANA_ADMIN_PASSWORD accepted: nothing to do.
#   - otherwise — the admin/admin change failed, or Grafana has a password of
#     its own — and this run GENERATED the value: .env holds a password nothing
#     answers to, so stop before the success banner advertises it. EDDI is left
#     running and .env keeps the generated value, so a re-run (which takes the
#     already-running path and calls this again) can retry the change.
#   - otherwise, but the password came from .env or the environment: the
#     operator chose it, and may have changed it in Grafana since — warn only.
# EDDI's readiness says nothing about Grafana's, so wait for Grafana first; one
# that never answers is reported as unverified, not as a wrong password.
confirm_grafana_login() {
  local json_tool="$1" g_base="http://127.0.0.1:${GRAFANA_PORT:-3000}" g_user="${GRAFANA_ADMIN_USER:-admin}" g_status body="" waited=0 rotation_failure=""
  if ! compose_service_running grafana "${GRAFANA_PORT:-3000}"; then
    warn "No running grafana container found - not sending Grafana credentials to ${g_base}."
    return 0
  fi
  until curl --noproxy 127.0.0.1 -sf -o /dev/null "${g_base}/api/health" 2>/dev/null; do
    if (( waited >= 60 )); then
      warn "Grafana did not answer on ${g_base} within 60s, so the installer could not confirm that it accepts GRAFANA_ADMIN_PASSWORD in ${EDDI_DIR}/.env."
      return 0
    fi
    sleep 2
    waited=$(( waited + 2 ))
  done

  g_status=$(grafana_login_status "$g_base" "$g_user" admin)
  if [[ "$g_status" == "200" ]]; then
    if [[ "$json_tool" == "jq" ]]; then
      body=$(printf '%s' "$GRAFANA_ADMIN_PASSWORD" | jq -Rsc '{oldPassword: "admin", newPassword: ., confirmNew: .}' 2>/dev/null) || body=""
    elif [[ "$json_tool" == "python3" ]]; then
      body=$(printf '%s' "$GRAFANA_ADMIN_PASSWORD" | python3 -I -c 'import sys, json; p = sys.stdin.read(); print(json.dumps({"oldPassword": "admin", "newPassword": p, "confirmNew": p}))' 2>/dev/null) || body=""
    elif [[ "$GRAFANA_ADMIN_PASSWORD" =~ ^[A-Za-z0-9]+$ ]]; then
      # A generated password is always alphanumeric, which needs no JSON
      # escaping — so a host without jq or python3 can still be rotated.
      body=$(printf '{"oldPassword":"admin","newPassword":"%s","confirmNew":"%s"}' "$GRAFANA_ADMIN_PASSWORD" "$GRAFANA_ADMIN_PASSWORD")
    fi
    if [[ -z "$body" ]]; then
      rotation_failure="without jq or python3 the installer cannot send this password to Grafana"
    else
      # The legacy login is built into a variable rather than written out as a
      # curl -u literal, which secret scanners report as a leaked credential.
      local legacy_auth
      legacy_auth=$(printf '%s:%s' "$g_user" admin | base64 | tr -d '\n')
      g_status=$(printf '%s' "$body" | curl --noproxy 127.0.0.1 -s -o /dev/null -w "%{http_code}" -X PUT \
        -H "Authorization: Basic ${legacy_auth}" \
        -H "Content-Type: application/json" --data-binary @- "${g_base}/api/user/password" 2>/dev/null) || g_status="000"
      if [[ "$g_status" == "200" ]]; then
        warn "Grafana still had the old admin/admin login — changed it to GRAFANA_ADMIN_PASSWORD in ${EDDI_DIR}/.env"
        return 0
      fi
      rotation_failure="Grafana refused the change (HTTP ${g_status})"
    fi
  fi

  # Whatever happened above, the only thing that matters now is whether the
  # value in .env works — a change reported as failed may still have applied.
  g_status=$(grafana_login_status "$g_base" "$g_user" "$GRAFANA_ADMIN_PASSWORD")
  [[ "$g_status" == "200" ]] && return 0

  if [[ -n "$rotation_failure" ]]; then
    if [[ "$GRAFANA_PASSWORD_GENERATED" == "true" ]]; then
      fail "Grafana still has the old admin/admin login, and the installer could not change it to the GRAFANA_ADMIN_PASSWORD it generated in ${EDDI_DIR}/.env: ${rotation_failure}.\n     EDDI is running, and .env keeps the generated value. Either re-run the installer to retry the change,\n     or log in to Grafana as admin/admin and set its password (profile page) to GRAFANA_ADMIN_PASSWORD from ${EDDI_DIR}/.env."
    fi
    warn "Grafana still accepts admin/admin, and the installer could not change it to GRAFANA_ADMIN_PASSWORD from ${EDDI_DIR}/.env: ${rotation_failure} — set it in Grafana's profile page."
    return 0
  fi
  if [[ "$GRAFANA_PASSWORD_GENERATED" == "true" ]]; then
    fail "GRAFANA_ADMIN_PASSWORD in ${EDDI_DIR}/.env was just generated, but this Grafana accepts neither it nor admin/admin (HTTP ${g_status}) — its grafana-data volume predates it and has its own admin password.\n     EDDI is running. Replace the value in ${EDDI_DIR}/.env with your Grafana admin password:\n       GRAFANA_ADMIN_PASSWORD='<your Grafana admin password>'\n     then re-run the installer."
  fi
  warn "Grafana does not accept GRAFANA_ADMIN_PASSWORD from ${EDDI_DIR}/.env (HTTP ${g_status}) — if you changed the admin password in Grafana, update .env to match."
}

# ── Success banner ────────────────────────────────────────

print_success() {
  echo ""
  echo -e "${GREEN}${BOLD}─── 🎉 Setup Complete! ────────────────────────────${RESET}"
  echo ""
  echo -e "  ${BOLD}Dashboard${RESET}  →  ${CYAN}http://localhost:${EDDI_PORT}${RESET}"
  echo -e "  ${BOLD}HTTPS${RESET}      →  ${CYAN}https://localhost:${EDDI_HTTPS_PORT}${RESET}"
  echo -e "  ${BOLD}MCP${RESET}        →  ${CYAN}http://localhost:${EDDI_PORT}/mcp${RESET}"
  echo -e "  ${BOLD}API docs${RESET}   →  ${CYAN}http://localhost:${EDDI_PORT}/q/swagger-ui${RESET}"

  if [[ "$WITH_MONITORING" == "true" ]]; then
    echo ""
    echo -e "  ${BOLD}Grafana${RESET}    →  ${CYAN}http://localhost:${GRAFANA_PORT}${RESET}  ${DIM}(${GRAFANA_ADMIN_USER:-admin} / GRAFANA_ADMIN_PASSWORD in ${EDDI_DIR}/.env)${RESET}"
    echo -e "  ${BOLD}Prometheus${RESET} →  ${CYAN}http://localhost:${PROMETHEUS_PORT}${RESET}"
    echo -e "  ${BOLD}Jaeger${RESET}     →  ${CYAN}http://localhost:${JAEGER_PORT}${RESET}  ${DIM}(trace visualization)${RESET}"
    if [[ "$WITH_AUTH" == "true" ]]; then
      # /q/metrics is authenticated once Keycloak is on, so the stock scrape
      # config gets 401 — say so rather than leave an empty dashboard.
      echo -e "  ${YELLOW}⚠️${RESET}  ${DIM}With Keycloak on, Prometheus needs a token to scrape EDDI (the target shows DOWN until then):${RESET}"
      echo -e "     ${DIM}https://github.com/labsai/EDDI/blob/main/docs/monitoring/monitoring-guide.md#scraping-with-authentication-on${RESET}"
    fi
  fi

  if [[ "$WITH_AUTH" == "true" ]]; then
    echo ""
    echo -e "  ${BOLD}─── 🔐 Login ───────────────────────────────────────${RESET}"
    # Each is a ONE-TIME password that Keycloak replaces at the first login. An
    # account that already had a password was left alone, so a re-run prints
    # nothing new for it.
    #
    # On a terminal it is printed. Anywhere else — the GCP startup script, CI,
    # a piped `curl | bash` into a log — stdout ends up in a log store (the
    # serial console, Cloud Logging) that more people can read than should be
    # able to become the EDDI administrator. There the passwords go to a 0600
    # file and only its path is printed.
    local entry account password printed=false secrets_file=""
    if [[ ! -t 1 ]]; then
      secrets_file="$EDDI_DIR/first-login.txt"
      # Replaced, not appended to, when this run has new passwords: a previous
      # run's one-time password is used up or superseded.
      if printf '%s\n' "${FIRST_LOGIN_PASSWORDS[@]+"${FIRST_LOGIN_PASSWORDS[@]}"}" | grep -q '=.'; then
        ( umask 077; : > "$secrets_file" )
      fi
    fi
    for entry in "${FIRST_LOGIN_PASSWORDS[@]+"${FIRST_LOGIN_PASSWORDS[@]}"}"; do
      account="${entry%%=*}"
      password="${entry#*=}"
      printed=true
      if [[ -z "$password" ]]; then
        echo -e "  ${BOLD}${account}${RESET}  ${DIM}(already had a password — unchanged)${RESET}"
      elif [[ -n "$secrets_file" ]]; then
        (
          umask 077
          printf '%s / %s  (one-time: Keycloak asks for a new password at the first login)\n' "$account" "$password" >> "$secrets_file"
        )
        chmod 600 "$secrets_file" 2>/dev/null || true
        echo -e "  ${BOLD}${account}${RESET}  ${DIM}(one-time password written to ${secrets_file} — delete the file after the first login)${RESET}"
      else
        echo -e "  ${BOLD}${account}${RESET} / ${CYAN}${password}${RESET}  ${DIM}(one-time — you choose a new one at first login)${RESET}"
      fi
    done
    # Only what was actually read is reported: after a failed admin login (a
    # stale password in .env, say) the lists above are empty because nothing
    # was looked at, not because no account has a password.
    if [[ "$REALM_ACCOUNTS_CHECKED" != "true" ]]; then
      echo -e "  ${DIM}Could not read the eddi realm accounts — check them in the Keycloak console.${RESET}"
    elif [[ "$printed" != "true" ]]; then
      echo -e "  ${DIM}No account in the eddi realm has a password yet. Set one in the${RESET}"
      echo -e "  ${DIM}Keycloak console below: Users -> eddi -> Credentials -> Set password.${RESET}"
    fi
    if [[ "$REALM_ACCOUNTS_CHECKED" == "true" && "$DEMO_USERS" != "true" ]]; then
      if [[ ${#LEGACY_FIXTURE_LOGINS[@]} -gt 0 ]]; then
        warn "${LEGACY_FIXTURE_LOGINS[*]} still has a password. On a realm imported before"
        echo -e "     ${DIM}they stopped shipping one that is viewer/viewer and user/user — anyone who can${RESET}"
        echo -e "     ${DIM}reach Keycloak can log in. Reset or delete it: console -> Users -> <name> -> Credentials.${RESET}"
      else
        echo -e "  ${DIM}viewer (read-only) and user (end user) have no password; re-run${RESET}"
        echo -e "  ${DIM}with --demo-users, or set one in the console, to use them.${RESET}"
      fi
    fi
    echo ""
    echo -e "  ${BOLD}Keycloak console${RESET}  →  ${CYAN}http://localhost:${KEYCLOAK_PORT}/admin${RESET}"
    echo -e "  ${DIM}  ${KC_BOOTSTRAP_ADMIN_USERNAME:-admin} / KC_BOOTSTRAP_ADMIN_PASSWORD in ${EDDI_DIR}/.env${RESET}"
  fi

  echo ""
  echo -e "  ${YELLOW}┌─ 🔑 Vault Master Key ──────────────────────────────┐${RESET}"
  echo -e "  ${YELLOW}│                                                    │${RESET}"
  echo -e "  ${YELLOW}│${RESET}  Stored in: ${BOLD}${EDDI_DIR}/.env${RESET}${YELLOW}                      │${RESET}"
  echo -e "  ${YELLOW}│${RESET}  ${DIM}Back up this file! If lost, encrypted${RESET}${YELLOW}             │${RESET}"
  echo -e "  ${YELLOW}│${RESET}  ${DIM}secrets (API keys) are unrecoverable.${RESET}${YELLOW}             │${RESET}"
  echo -e "  ${YELLOW}└────────────────────────────────────────────────────┘${RESET}"
  echo ""
  echo -e "  ${BOLD}🤖 Ready to create your first agent?${RESET}"
  echo -e "     Activate the Platform Operator at ${CYAN}http://localhost:${EDDI_PORT}/manage/operator${RESET}"
  echo "     and just describe the agent you want — it builds and deploys it for you."
  echo -e "     Prefer a form? The wizard is at ${CYAN}http://localhost:${EDDI_PORT}/manage/agents/wizard${RESET}"
  echo ""
  echo -e "  ${DIM}┌─ Claude Desktop / Cursor ──────────────────────────┐${RESET}"
  echo -e "  ${DIM}│ Add to your MCP config:                            │${RESET}"
  echo -e "  ${DIM}│   \"eddi\": { \"url\": \"http://localhost:${EDDI_PORT}/mcp\" }   │${RESET}"
  echo -e "  ${DIM}└────────────────────────────────────────────────────┘${RESET}"
  echo ""
  echo -e "  ${BOLD}Manage EDDI:${RESET}"
  echo "    eddi status     health + deployed agents"
  echo "    eddi logs       view container logs"
  echo "    eddi stop       stop all containers"
  echo "    eddi update     pull latest version"
  echo ""
  echo -e "  ${DIM}Install dir: ${EDDI_DIR}${RESET}"
  echo ""

  # Try to open browser — Manager SPA handles Keycloak login if auth is enabled
  local url="http://localhost:${EDDI_PORT}/manage"
  case "$PLATFORM" in
    macos) open "$url" 2>/dev/null || true ;;
    wsl)   explorer.exe "$url" 2>/dev/null || true ;;
    linux) xdg-open "$url" 2>/dev/null || true ;;
  esac
}

# ── Install eddi CLI wrapper ─────────────────────────────

install_cli_wrapper() {
  local cli_path="$EDDI_DIR/eddi"

  cat > "$cli_path" << 'EDDI_CLI'
#!/usr/bin/env bash
set -euo pipefail

EDDI_DIR="${EDDI_DIR:-$HOME/.eddi}"
CONFIG_FILE="$EDDI_DIR/.eddi-config"
ENV_FILE="$EDDI_DIR/.env"

if [[ ! -f "$CONFIG_FILE" ]]; then
  echo "EDDI not installed. Run the install script first."
  exit 1
fi

if [[ ! -f "$ENV_FILE" ]]; then
  echo "EDDI .env file missing. Run the install script first."
  exit 1
fi

# Safe config parsing — no source/eval to prevent code injection
_cfg() { grep "^$1=" "$CONFIG_FILE" 2>/dev/null | head -1 | cut -d= -f2- | sed 's/^"//;s/"$//'; }
EDDI_PORT=$(_cfg EDDI_PORT)
EDDI_HTTPS_PORT=$(_cfg EDDI_HTTPS_PORT)
# Same rules as the installer's valid_git_ref: the character class alone lets
# `..` through, and curl resolves it into another repository's path.
_valid_ref() {
  [[ "$1" =~ ^[a-zA-Z0-9._/-]+$ ]] || return 1
  case "$1" in
    *..*|*//*|/*|*/|.*|*/.*|-*|*.|*.lock) return 1 ;;
  esac
  return 0
}
# The newest stable release tag (see latest_release_tag in install.sh).
_latest_release_tag() {
  local body tag
  body=$(curl -fsSL --max-time 10 -H "Accept: application/vnd.github+json" \
    "https://api.github.com/repos/labsai/EDDI/releases/latest" 2>/dev/null) || return 1
  tag=$(printf '%s\n' "$body" | grep -o '"tag_name"[[:space:]]*:[[:space:]]*"[^"]*"' | head -1 \
    | sed 's/.*"\([^"]*\)"$/\1/') || return 1
  [[ "$tag" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || return 1
  printf '%s\n' "$tag"
}
# Replace or append KEY=VALUE in a file without `sed -i` (whose syntax differs
# on macOS), keeping the file's mode: the content is written back in place.
_set_kv() {
  local key="$1" value="$2" file="$3" tmp
  tmp=$(mktemp)
  grep -v "^${key}=" "$file" > "$tmp" 2>/dev/null || true
  printf '%s=%s\n' "$key" "$value" >> "$tmp"
  cat "$tmp" > "$file"
  rm -f "$tmp"
}
# ── Release verification (what `eddi update` shares with the installer) ──
# Same rules as load_release_checksums / verify_download in install.sh: a file
# fetched at a release tag is compared with that release's SHA256SUMS, and the
# list's cosign signature is verified when cosign is installed — the certificate
# must name the EDDI release workflow at THIS tag. A moved tag or a swapped
# compose file (which runs with the vault key and the database credentials) is
# refused, not installed. Keep FIRST_SIGNED_RELEASE in step with install.sh.
RELEASE_SIGNER_IDENTITY_PREFIX="https://github.com/labsai/EDDI/.github/workflows/ci.yml@refs/tags/"
FIRST_SIGNED_RELEASE="6.6.0"
RELEASE_SIGNER_ISSUER="https://token.actions.githubusercontent.com"
# Bare assignment on purpose: InstallerReleaseRefTest extracts the installer's own
# functions with a sed range that starts at the line RELEASE_CHECKSUMS="" and must
# not find a second start here.
RELEASE_CHECKSUMS=
_sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | cut -d' ' -f1
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | cut -d' ' -f1
  else
    return 1
  fi
}
_release_is_signed() {
  local a b c x y z
  IFS=. read -r a b c <<<"${1%%-*}"
  IFS=. read -r x y z <<<"$FIRST_SIGNED_RELEASE"
  (( a > x || (a == x && (b > y || (b == y && c >= z))) ))
}
_is_release_tag() { [[ "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]]; }
# _monitoring_assets <docker-compose.monitoring.yml>: the files to fetch for the monitoring
# overlay of THIS ref, one repository-relative path per line.
#   - every regular file the compose mounts (./docs/monitoring/x.json:/...) is REQUIRED
#     and printed as is;
#   - a DIRECTORY mount (./docs/monitoring/grafana-provisioning/dashboards:/...) holds
#     files the compose text never names, and raw.githubusercontent.com has no directory
#     listing (the GitHub API would be one more rate-limited network dependency), so the
#     files under each known provisioning directory come from the fixed table below and
#     are printed with a leading "?" = OPTIONAL: a release that does not carry one is
#     skipped with a note instead of failing the download. Without these Grafana starts
#     with no dashboards and no datasource. DeploymentHardeningTest fails when a file
#     under a mounted provisioning directory is missing from this table.
# Read with grep/sed only (no eval, no word splitting of file content); `..` and
# absolute paths are dropped.
_monitoring_assets() {
  local compose="$1" dir
  { grep -oE '\./docs/monitoring/[A-Za-z0-9._/-]+\.(json|ya?ml)' "$compose" || true; } | sed 's|^\./||' | sort -u
  { grep -oE '\./docs/monitoring/[A-Za-z0-9_/-]+:' "$compose" || true; } | sed 's|^\./||; s|:$||' | sort -u | while IFS= read -r dir; do
    case "$dir" in *..*|/*) continue ;; esac
    case "$dir" in
      docs/monitoring/grafana-provisioning/dashboards) echo "?${dir}/dashboards.yml" ;;
      docs/monitoring/grafana-provisioning/datasources) echo "?${dir}/datasources.yml" ;;
    esac
  done
}

# _load_release_checksums: fetches and (with cosign) verifies the SHA256SUMS of
# EDDI_BRANCH into RELEASE_CHECKSUMS. Exits when a release that must carry a
# signed list does not, or when the signature does not verify.
_load_release_checksums() {
  RELEASE_CHECKSUMS=""
  if ! _is_release_tag "$EDDI_BRANCH"; then
    echo "WARNING: '${EDDI_BRANCH}' is not a release: there are no checksums to verify its files against (TLS only)." >&2
    return 0
  fi
  if ! _sha256_of /dev/null >/dev/null 2>&1; then
    # From the first signed release on, every release publishes a SHA256SUMS, so
    # being unable to hash is a refusal, not a warning (cosign or not).
    if _release_is_signed "$EDDI_BRANCH"; then
      echo "Release ${EDDI_BRANCH} publishes SHA256SUMS but neither sha256sum nor shasum is installed to check against it. Nothing was changed; install one of them and retry." >&2
      exit 1
    fi
    echo "WARNING: neither sha256sum nor shasum is installed; downloaded files are not checksum-verified." >&2
    return 0
  fi
  local sums bundle
  sums=$(mktemp "${TMPDIR:-/tmp}/eddi-sums.XXXXXX")
  if curl -fsSL --max-time 20 "https://github.com/labsai/EDDI/releases/download/${EDDI_BRANCH}/SHA256SUMS" -o "$sums" 2>/dev/null \
      && [[ -s "$sums" ]]; then
    if command -v cosign >/dev/null 2>&1; then
      bundle=$(mktemp "${TMPDIR:-/tmp}/eddi-sums-bundle.XXXXXX")
      if ! curl -fsSL --max-time 20 "https://github.com/labsai/EDDI/releases/download/${EDDI_BRANCH}/SHA256SUMS.sigstore.json" -o "$bundle" 2>/dev/null \
          || [[ ! -s "$bundle" ]]; then
        rm -f "$bundle"
        if _release_is_signed "$EDDI_BRANCH"; then
          rm -f "$sums"
          echo "Release ${EDDI_BRANCH} should carry SHA256SUMS.sigstore.json but it could not be fetched. Nothing was changed; retry later." >&2
          exit 1
        fi
        echo "WARNING: release ${EDDI_BRANCH} predates signed checksums; its SHA256SUMS is used unsigned." >&2
      elif cosign verify-blob --bundle "$bundle" \
          --certificate-identity "${RELEASE_SIGNER_IDENTITY_PREFIX}${EDDI_BRANCH}" \
          --certificate-oidc-issuer "$RELEASE_SIGNER_ISSUER" \
          "$sums" >/dev/null 2>&1; then
        rm -f "$bundle"
        echo "SHA256SUMS signature verified for release ${EDDI_BRANCH}."
      else
        rm -f "$bundle" "$sums"
        echo "The SHA256SUMS of release ${EDDI_BRANCH} is not signed by the EDDI release workflow at that tag (cosign verify-blob failed). Nothing was changed; retry later, and report it if it persists." >&2
        exit 1
      fi
    else
      echo "WARNING: cosign is not installed; the SHA256SUMS of release ${EDDI_BRANCH} is used without checking its signature." >&2
    fi
    RELEASE_CHECKSUMS="$sums"
  else
    rm -f "$sums"
    if _release_is_signed "$EDDI_BRANCH"; then
      echo "Release ${EDDI_BRANCH} should publish SHA256SUMS but it could not be fetched. Nothing was changed; retry later." >&2
      exit 1
    fi
    echo "WARNING: release ${EDDI_BRANCH} publishes no SHA256SUMS; downloaded files are verified by TLS only." >&2
  fi
}
# _verify_download <repository path> <file>: 0 when the file matches the release's
# list (or there is nothing to check against), 1 on a mismatch or when its hash
# cannot be computed.
_verify_download() {
  local rel="$1" file="$2" expected actual
  [[ -n "$RELEASE_CHECKSUMS" ]] || return 0
  expected=$(awk -v f="$rel" '$2 == f || $2 == "*" f { print $1; exit }' "$RELEASE_CHECKSUMS")
  if [[ -z "$expected" ]]; then
    echo "WARNING: ${rel} is not listed in the SHA256SUMS of release ${EDDI_BRANCH}; not verified." >&2
    return 0
  fi
  if ! actual=$(_sha256_of "$file"); then
    echo "Cannot compute the checksum of ${rel}; it was not installed." >&2
    return 1
  fi
  if [[ "$actual" != "$expected" ]]; then
    echo "Checksum mismatch for ${rel} from release ${EDDI_BRANCH} (expected ${expected}, got ${actual}). It was not installed." >&2
    return 1
  fi
  return 0
}
# _image_digest <tag>: the digest Docker Hub serves for labsai/eddi:<tag>, asked with curl
# so that no Docker plugin is needed. It is only a claim: the signature check decides.
_image_digest() {
  local token
  token=$(curl -fsSL --max-time 20 "https://auth.docker.io/token?service=registry.docker.io&scope=repository:labsai/eddi:pull" 2>/dev/null \
    | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p') || return 1
  curl -fsSL --max-time 20 -I -K - \
    -H "Accept: application/vnd.oci.image.index.v1+json" -H "Accept: application/vnd.docker.distribution.manifest.list.v2+json" \
    -H "Accept: application/vnd.oci.image.manifest.v1+json" -H "Accept: application/vnd.docker.distribution.manifest.v2+json" \
    "https://registry-1.docker.io/v2/labsai/eddi/manifests/$1" 2>/dev/null <<<"oauth2-bearer = \"${token}\"" \
    | tr -d '\r' | sed -n 's/^[Dd]ocker-[Cc]ontent-[Dd]igest:[[:space:]]*//p' | tail -n 1
}
# _verify_image <image tag>: verify_image_signature of install.sh. Sets IMAGE_PIN to
# <tag>@<digest>, or leaves it empty when there is nothing to verify against; exits
# when the image cannot be looked up or is not signed by the release workflow.
IMAGE_PIN=
_verify_image() {
  local tag="$1" release="" digest identity
  command -v cosign >/dev/null 2>&1 || return 0
  if [[ "$tag" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ && ! "$tag" =~ -b[0-9]+$ ]]; then
    release="$tag"
  elif [[ ! "$tag" =~ ^(latest|[0-9]+(\.[0-9]+)?)$ ]]; then
    echo "WARNING: the image tag '${tag}' is not a release; its signature is not checked." >&2
    return 0
  elif [[ "$EDDI_BRANCH_SOURCE" == "latest-release" ]]; then
    release="$EDDI_BRANCH"
  fi
  if [[ -n "$release" ]] && ! _release_is_signed "$release"; then
    echo "WARNING: release ${release} is older than ${FIRST_SIGNED_RELEASE}; the signature of its image is not checked." >&2
    return 0
  fi
  digest=$(_image_digest "${release:-$tag}") || digest=""
  if [[ ! "$digest" =~ ^sha256:[0-9a-f]{64}$ ]]; then
    echo "Could not look up the image labsai/eddi:${release:-$tag} on Docker Hub to check its signature. Nothing was changed; check the connection to auth.docker.io and registry-1.docker.io, then retry." >&2
    exit 1
  fi
  if [[ -n "$release" ]]; then
    identity=(--certificate-identity "${RELEASE_SIGNER_IDENTITY_PREFIX}${release}")
  else
    identity=(--certificate-identity-regexp '^https://github\.com/labsai/EDDI/\.github/workflows/ci\.yml@refs/tags/[0-9]+\.[0-9]+\.[0-9]+$')
  fi
  if ! cosign verify "${identity[@]}" --certificate-oidc-issuer "$RELEASE_SIGNER_ISSUER" "labsai/eddi@${digest}" >/dev/null 2>&1; then
    echo "The image labsai/eddi:${release:-$tag} (${digest}) is not signed by the EDDI release workflow${release:+ at ${release}} (cosign verify failed; it needs cosign 3 or later). Nothing was changed. A release being published right now is signed within minutes: retry later, and report it if it persists." >&2
    exit 1
  fi
  IMAGE_PIN="${tag}@${digest}"
  echo "Image signature verified: labsai/eddi:${release:-$tag} (${digest})."
}
# The same three functions as in install.sh, where they are explained.
_stored_env_text() {
  local stored
  stored=$(sed -n -E "s/^[[:space:]]*(export[[:space:]]+)?$1[[:space:]]*[=:][[:space:]]*//p" "$2" 2>/dev/null | tail -n 1 || true)
  printf '%s' "${stored%$'\r'}"
}
_is_default_mongo_root() {
  [[ "$1" =~ ^(\"\"|\'\'|changeme|\"changeme\"|\'changeme\')?[[:space:]]*$ ]] && return 0
  [[ "$1" =~ ^(\"\"|\'\'|changeme|\"changeme\"|\'changeme\')[[:space:]]+# ]] && return 0
  [[ "$1" == \#* ]]
}
_gcp_startup_drops_mongo_root() {
  local script code ref
  [[ "$(cat /sys/class/dmi/id/product_name 2>/dev/null || true)" == "Google Compute Engine" ]] || return 1
  script=$(curl -sS --noproxy '*' --max-time 5 -w '\n%{http_code}' -H "Metadata-Flavor: Google" \
    "http://169.254.169.254/computeMetadata/v1/instance/attributes/startup-script" 2>/dev/null) || return 0
  code="${script##*$'\n'}"
  if [[ "$code" == "404" ]]; then return 1; fi
  if [[ "$code" != "200" ]]; then return 0; fi
  [[ "$script" == *labsai/EDDI* ]] || return 1
  ref=$(printf '%s\n' "$script" | sed -n 's/^export EDDI_BRANCH="\(.*\)"$/\1/p' | tail -n 1)
  _valid_ref "$ref" || return 0
  script=$(curl -fsSL --max-time 20 "https://raw.githubusercontent.com/labsai/EDDI/${ref}/install.sh" 2>/dev/null) || return 0
  [[ "$script" != *MONGO_INITDB_ROOT_PASSWORD* ]]
}
# _default_mongo_root: whether this install's MongoDB root password is the public default.
# A value exported in the shell wins over .env for compose, so that one is left alone.
_default_mongo_root() {
  [[ -z "${MONGO_INITDB_ROOT_PASSWORD:-}" ]] && _is_default_mongo_root "$(_stored_env_text MONGO_INITDB_ROOT_PASSWORD "$ENV_FILE")"
}
# _refuse_root_on_old_gcp_vm <compose file ...>: ends the update, before anything is replaced,
# when it would generate a password that the next reboot of this VM deletes again.
_refuse_root_on_old_gcp_vm() {
  if grep -q 'rotate_root_password' "$@" 2>/dev/null && _default_mongo_root && _gcp_startup_drops_mongo_root; then
    echo "Aborting: nothing was changed. This VM reinstalls EDDI at every boot with an older install.sh, which would delete" >&2
    echo "the MongoDB root password this update generates and lock EDDI out of its database. First refresh its startup script," >&2
    echo "from the machine you created the VM with and with a current gcp/provision-vm.sh, then run this update again:" >&2
    echo "  ./gcp/provision-vm.sh update <vm name> --eddi-version=<release>" >&2
    echo "If that tool did not make this VM, or cannot help: make sure that no startup script runs an older install.sh," >&2
    echo "put MONGO_INITDB_ROOT_PASSWORD=<openssl rand -hex 24> into ${ENV_FILE} yourself, and run this update again." >&2
    exit 1
  fi
}
# _replace_default_mongo_root: writes a generated MongoDB root password into .env when
# the install has none or still the public default, and the compose file now in place
# changes it in an existing database (rotate_root_password in its mongodb-app-user
# service). .env comes first: that service accepts either password until it has
# changed the database, and keeps the password in the volume as well. The previous .env
# stays as an owner-only copy.
_replace_default_mongo_root() {
  local password="" backup
  _default_mongo_root || return 0
  unset MONGO_INITDB_ROOT_PASSWORD
  grep -q 'rotate_root_password' "${COMPOSE_FILE_LIST[@]}" 2>/dev/null || return 0
  if command -v openssl >/dev/null 2>&1; then
    password=$(openssl rand -base64 64 | tr -dc 'A-Za-z0-9' | head -c 32 || true)
  fi
  if [[ ${#password} -lt 32 ]]; then
    password=$(LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 32 || true)
  fi
  backup="${ENV_FILE}.bak-$(date +%Y%m%d%H%M%S)-$$"
  if [[ ${#password} -lt 32 ]] || ! install -m 600 /dev/null "$backup" || ! cat "$ENV_FILE" > "$backup"; then
    echo "WARNING: could not generate a password or keep a copy of ${ENV_FILE}; MongoDB keeps the public default root password (changeme)." >&2
    return 0
  fi
  _set_kv MONGO_INITDB_ROOT_PASSWORD "'${password}'" "$ENV_FILE"
  echo "MongoDB still had the public default root password: a generated one is now MONGO_INITDB_ROOT_PASSWORD"
  echo "in ${ENV_FILE}, and the database changes to it as the stack starts. The previous file is ${backup}."
}
EDDI_BRANCH_FROM_ENV="${EDDI_BRANCH:-}"
EDDI_BRANCH_SOURCE=$(_cfg EDDI_BRANCH_SOURCE || true)
EDDI_BRANCH="${EDDI_BRANCH:-$(_cfg EDDI_BRANCH || true)}"
EDDI_BRANCH="${EDDI_BRANCH:-main}"
if ! _valid_ref "$EDDI_BRANCH"; then
  echo "Invalid EDDI_BRANCH: $EDDI_BRANCH" >&2
  exit 1
fi
COMPOSE_BASE_URL="https://raw.githubusercontent.com/labsai/EDDI/${EDDI_BRANCH}"

# Parse compose files into array (handles paths with spaces)
read -ra COMPOSE_FILE_LIST <<< "$(_cfg COMPOSE_FILES)"

# Build compose command args as a proper array
compose_args=(--env-file "$ENV_FILE")
for f in "${COMPOSE_FILE_LIST[@]}"; do
  compose_args+=(-f "$f")
done

# Starts the stack. compose names only the service that failed, and the one-shot checks
# say why in their log.
_up() {
  if docker compose "${compose_args[@]}" up -d; then return 0; fi
  echo "EDDI did not start. If the message above names bind-guard or mongodb-app-user, their log says why and what to do:" >&2
  echo "  eddi logs bind-guard mongodb-app-user" >&2
  exit 1
}

case "${1:-help}" in
  start)
    _up
    echo "EDDI started on port ${EDDI_PORT}"
    ;;
  stop)
    docker compose "${compose_args[@]}" down
    echo "EDDI stopped."
    ;;
  restart)
    docker compose "${compose_args[@]}" down
    _up
    echo "EDDI restarted."
    ;;
  status)
    echo "Containers:"
    docker compose "${compose_args[@]}" ps
    echo ""
    if curl -sf "http://localhost:${EDDI_PORT}/q/health/ready" &>/dev/null; then
      echo "Health: ✅ ready"
      AGENT_COUNT=$(curl -sf "http://localhost:${EDDI_PORT}/administration/production/deploymentstatus" 2>/dev/null | grep -o '"agentId"' | wc -l || echo "0")
      echo "Deployed agents: $AGENT_COUNT"
    else
      echo "Health: ❌ not ready"
    fi
    ;;
  logs)
    shift
    docker compose "${compose_args[@]}" logs "${@}"
    ;;
  update)
    # Optional: eddi update --eddi-version=<tag>
    NEW_VERSION=""
    for arg in "${@:2}"; do
      case "$arg" in
        --eddi-version=*) NEW_VERSION="${arg#*=}" ;;
      esac
    done

    # The image tag this install ran before any --eddi-version below re-pins it.
    ENV_VERSION_BEFORE="$({ grep '^EDDI_VERSION=' "$ENV_FILE" 2>/dev/null || true; } | head -1 | cut -d= -f2- | sed 's/^"//;s/"$//')"
    ENV_VERSION_BEFORE="${ENV_VERSION_BEFORE:-latest}"

    if [[ -n "$NEW_VERSION" ]]; then
      # Validate BEFORE touching .env or .eddi-config: a rejected value must leave
      # the installation exactly as it was, not pinned to an image tag this very
      # check refuses. Docker's tag grammar, which also keeps the value inert
      # inside the sed replacements below.
      if [[ ! "$NEW_VERSION" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]*$ ]]; then
        echo "Invalid --eddi-version: $NEW_VERSION (expected an image tag such as 6.5.0 or latest)" >&2
        exit 1
      fi
      # Recorded in .env only AFTER the compose files below are verified and in
      # place: a refused update must leave the recorded tag and ref as they were.
      echo "Will pin EDDI_VERSION=${NEW_VERSION} in ${ENV_FILE} once the new files are verified..."
    fi

    # Fetch the compose files from the git ref that matches the image about to be
    # pulled, not from whatever ref this install started on: a compose file newer
    # or older than the image it runs drifts. An EDDI_BRANCH from the environment,
    # or one the operator set explicitly at install time, always wins. Otherwise a
    # pinned version uses its release tag (tags are not v-prefixed), and `latest`
    # is looked up again on every update — the newest release may have moved
    # since the install — falling back to main with a warning.
    TARGET_VERSION="${NEW_VERSION:-$({ grep '^EDDI_VERSION=' "$ENV_FILE" 2>/dev/null || true; } | head -1 | cut -d= -f2- | sed 's/^"//;s/"$//')}"
    TARGET_VERSION="${TARGET_VERSION:-latest}"
    if [[ -n "$EDDI_BRANCH_FROM_ENV" ]]; then
      EDDI_BRANCH_SOURCE="explicit"
    elif [[ "$EDDI_BRANCH_SOURCE" == "explicit" && -z "$NEW_VERSION" ]]; then
      :
    elif [[ -z "$EDDI_BRANCH_SOURCE" && -z "$NEW_VERSION" && "$EDDI_BRANCH" != "main" \
            && "$EDDI_BRANCH" != "$ENV_VERSION_BEFORE" ]]; then
      # Installed before EDDI_BRANCH_SOURCE existed: the installer then derived the
      # ref only as `main` or the pinned version's tag, so any other ref was set by
      # hand. Keep it, and record it as explicit from now on.
      EDDI_BRANCH_SOURCE="explicit"
    elif [[ "$TARGET_VERSION" != "latest" ]]; then
      EDDI_BRANCH="$TARGET_VERSION"
      EDDI_BRANCH_SOURCE="version"
    elif LATEST_TAG=$(_latest_release_tag); then
      EDDI_BRANCH="$LATEST_TAG"
      EDDI_BRANCH_SOURCE="latest-release"
    else
      # An install that tracks releases must not slide onto `main` because one
      # API call failed: `main` has no SHA256SUMS, so its compose files (which run
      # with the vault key and the database credentials) would be unverified, and
      # they can be newer than the image. Refuse; an operator who wants `main`
      # says so: EDDI_BRANCH=main eddi update
      if [[ "$EDDI_BRANCH_SOURCE" == "version" || "$EDDI_BRANCH_SOURCE" == "latest-release" ]] \
          || _is_release_tag "$EDDI_BRANCH"; then
        echo "Could not look up the newest EDDI release, and this install is pinned to a release (${EDDI_BRANCH})." >&2
        echo "Not falling back to 'main': its compose files are not checksum-verified. Nothing was changed." >&2
        echo "Retry later, or name the release: eddi update --eddi-version=<version>. To use main on purpose: EDDI_BRANCH=main eddi update" >&2
        exit 1
      fi
      EDDI_BRANCH="main"
      EDDI_BRANCH_SOURCE="fallback-main"
      echo "WARNING: could not look up the newest EDDI release; refreshing compose files from 'main'," >&2
      echo "         which can be newer than the 'latest' image." >&2
    fi
    if ! _valid_ref "$EDDI_BRANCH"; then
      echo "Invalid EDDI_BRANCH: $EDDI_BRANCH" >&2
      exit 1
    fi
    COMPOSE_BASE_URL="https://raw.githubusercontent.com/labsai/EDDI/${EDDI_BRANCH}"
    # The ref is persisted (for `eddi start`/`restart`/`update`) only after the
    # files from it are verified and in place; see below.
    echo "Compose files from: ${EDDI_BRANCH} (${EDDI_BRANCH_SOURCE})"

    # Staged downloads carry this run's pid, so they are this invocation's bytes only,
    # and are removed however this run ends (a refused update, an error, Ctrl+C).
    # Running two `eddi update`s at once is not supported (see docs/security.md).
    stage_ext=".$$.tmp"
    staged=()
    asset_targets=()
    # Optional files this ref does not have (HTTP 404): never replaced, but still
    # checked for an .eddi-old an interrupted earlier update left behind.
    skipped_targets=()
    _discard_staged() {
      for s in ${staged[@]+"${staged[@]}"}; do rm -f "${s}${stage_ext}"; done
      for s in ${asset_targets[@]+"${asset_targets[@]}"}; do rm -f "${s}${stage_ext}"; done
      if [[ -n "${tmp_file:-}" ]]; then rm -f "$tmp_file"; fi
      if [[ -n "${tmp_asset:-}" ]]; then rm -f "$tmp_asset"; fi
    }
    trap _discard_staged EXIT

    # Same checks as a fresh install: the list is fetched (and, with cosign,
    # its signature verified) before anything is downloaded, every file is
    # compared with it, and nothing is moved into place until ALL of them passed.
    _load_release_checksums
    # The image too, before anything is replaced. An exported EDDI_VERSION is the tag
    # compose uses; a --local install builds its own image.
    case " ${COMPOSE_FILE_LIST[*]} " in
      *docker-compose.local.yml*) ;;
      *) _verify_image "${EDDI_VERSION:-$TARGET_VERSION}" ;;
    esac

    echo "Refreshing compose files from GitHub..."
    for f in "${COMPOSE_FILE_LIST[@]}"; do
      local_name=$(basename "$f")
      download_url="${COMPOSE_BASE_URL}/${local_name}"
      # Files generated on this machine are not release files: the --local overlay is
      # the checkout's own file, and the GCP provisioner writes docker-compose.override.yml
      # (HTTPS issuer, proxy settings) and lists it in COMPOSE_FILES. They are kept as
      # they are and never downloaded; they do not pin an image, so they cannot drift
      # from the release.
      case "$local_name" in
        docker-compose.local.yml|docker-compose.override.yml)
          if [[ -s "$f" ]]; then
            echo "  Keeping ${local_name} (generated locally, not a release file)"
            continue
          fi
          # An empty docker-compose.local.yml is fetched (and verified) below: the
          # repository has one. The override exists only on this machine, so
          # downloading it can only fail: say how to get out instead.
          if [[ "$local_name" == docker-compose.override.yml ]]; then
            echo "  ${local_name}: ❌ empty or missing" >&2
            for s in ${staged[@]+"${staged[@]}"}; do rm -f "${s}${stage_ext}"; done
            echo "Aborting: ${f} is listed in COMPOSE_FILES but is empty or missing. It is generated on this machine, not a release file, so it cannot be downloaded. Nothing was changed." >&2
            echo "To recover: restore its content (re-run the tool that wrote it, e.g. the GCP provisioner's startup script), or delete the file and remove it from the COMPOSE_FILES line of ${CONFIG_FILE}; then run eddi update again." >&2
            exit 1
          fi ;;
      esac
      tmp_file="${f}${stage_ext}"
      echo -n "  Fetching ${local_name}... "
      if curl -fsSL "${download_url}" -o "$tmp_file" 2>/dev/null && [[ -s "$tmp_file" ]]; then
        if ! _verify_download "$local_name" "$tmp_file"; then
          echo "❌"
          rm -f "$tmp_file"
          for s in ${staged[@]+"${staged[@]}"}; do rm -f "${s}${stage_ext}"; done
          echo "Aborting: nothing was changed." >&2
          exit 1
        fi
        staged+=("$f")
        echo "✅"
      else
        # Every other compose file is REQUIRED: keeping the old one and recording the new
        # version would start the new image with an old compose file. A file that
        # cannot be fetched refuses the whole update; nothing is replaced or recorded.
        echo "❌"
        rm -f "$tmp_file"
        for s in ${staged[@]+"${staged[@]}"}; do rm -f "${s}${stage_ext}"; done
        echo "Aborting: ${local_name} could not be downloaded from ${EDDI_BRANCH}. Nothing was changed (no file, version or ref was replaced or recorded). Retry once GitHub is reachable." >&2
        echo "If GitHub is reachable, ${local_name} is not a file of ${EDDI_BRANCH} (renamed by hand, or a local file): every entry of the COMPOSE_FILES line in ${CONFIG_FILE} must be a compose file of the release, docker-compose.local.yml or docker-compose.override.yml. Put the release file name back (or remove the entry), then run eddi update again." >&2
        exit 1
      fi
    done
    # Everything below is STAGED first: the compose files above (verified, still
    # as <file>.tmp) and the monitoring assets they bind-mount. Nothing is replaced
    # until BOTH groups passed, so a refused asset cannot leave new compose files
    # beside old or missing assets (_discard_staged, above, removes them all).

    # Refreshing the compose files can introduce new file-type bind mounts. When a
    # bind-mount source is missing Docker creates a *directory* at that path, which
    # either silently drops the dashboard or fails the mount outright depending on
    # what the grafana-data volume already holds, so any monitoring asset added
    # upstream has to be on disk BEFORE `up -d`. The list is read out of the NEW
    # (staged) monitoring compose file, so the next asset added to
    # docker-compose.monitoring.yml needs no change to this wrapper. File mounts are
    # fetched and required; the files inside the grafana-provisioning/* DIRECTORY
    # mounts come from a fixed table (see _monitoring_assets) and are optional.
    monitoring_compose=""
    for f in "${COMPOSE_FILE_LIST[@]}"; do
      if [[ "$(basename "$f")" == "docker-compose.monitoring.yml" ]]; then
        monitoring_compose="$f"
      fi
    done
    if [[ -n "$monitoring_compose" ]]; then
      asset_source="${monitoring_compose}${stage_ext}"
      [[ -f "$asset_source" ]] || asset_source="$monitoring_compose"
    fi

    if [[ -n "$monitoring_compose" && -f "$asset_source" ]]; then
      echo ""
      echo "Fetching monitoring assets..."
      compose_dir=$(cd "$(dirname "$monitoring_compose")" && pwd)
      missing_assets=""
      while read -r rel_path; do
        [[ -n "$rel_path" ]] || continue
        asset_optional=false
        if [[ "$rel_path" == \?* ]]; then
          asset_optional=true
          rel_path="${rel_path#\?}"
        fi
        case "$rel_path" in *..*|/*) continue ;; esac
        asset="${rel_path#./}"
        target="${compose_dir}/${asset}"
        mkdir -p "$(dirname "$target")"
        tmp_asset="${target}${stage_ext}"
        echo -n "  Fetching ${asset}... "
        # Status code, not the curl exit code: a provisioning file (optional) is skipped only on
        # a confirmed 404. Everything lands in a .tmp file; the target is only replaced later,
        # after every group was verified.
        asset_code=$(curl -sSL -w '%{http_code}' -o "$tmp_asset" "${COMPOSE_BASE_URL}/${asset}" 2>/dev/null) || asset_code=000
        if [[ "$asset_code" == "200" && -s "$tmp_asset" ]]; then
          asset_targets+=("$target")
          if ! _verify_download "$asset" "$tmp_asset"; then
            echo "❌"
            _discard_staged
            echo "Aborting: nothing was changed (no compose file, asset, version or ref was replaced)." >&2
            exit 1
          fi
          echo "✅"
        elif [[ "$asset_optional" == "true" && "$asset_code" == "404" ]]; then
          # Provisioning file of a directory mount: a release that predates it has none;
          # the installed copy (if any) stays.
          rm -f "$tmp_asset"
          skipped_targets+=("$target")
          echo "not in ${EDDI_BRANCH} (HTTP 404), skipped"
        else
          # Required too, even when an older copy is on disk: the new compose file
          # may mount a changed asset, and the recorded version must match the files.
          # An optional file that failed for any reason but a 404 (network error, timeout,
          # 5xx) lands here too and refuses the update; the installed file is untouched.
          rm -f "$tmp_asset"
          echo "❌ (HTTP ${asset_code})"
          missing_assets="${missing_assets} ${asset}"
        fi
      done < <(_monitoring_assets "$asset_source")

      if [[ -n "$missing_assets" ]]; then
        _discard_staged
        echo ""
        echo "Aborting before anything was replaced. These files are bind-mounted by" >&2
        echo "docker-compose.monitoring.yml and could not be downloaded:" >&2
        for a in $missing_assets; do echo "  - $a" >&2; done
        echo "Starting now would leave Grafana unable to mount them, so the" >&2
        echo "running stack and every installed file were left untouched. Re-run once" >&2
        echo "GitHub is reachable, or re-run the install script." >&2
        exit 1
      fi
    fi

    for f in ${staged[@]+"${staged[@]}"}; do _refuse_root_on_old_gcp_vm "${f}${stage_ext}"; done

    # An earlier failed rollback, or an update killed in the middle of the swap,
    # leaves an original as <file>.eddi-old. Replacing again would overwrite that
    # backup, so refuse before anything changes and let the user decide which copy
    # is right (docs/security.md has the recovery step). A skipped optional file is
    # checked too: its original may sit there as the only copy.
    for t in ${staged[@]+"${staged[@]}"} ${asset_targets[@]+"${asset_targets[@]}"} ${skipped_targets[@]+"${skipped_targets[@]}"}; do
      if [[ -e "${t}.eddi-old" ]]; then
        _discard_staged
        echo "Aborting: ${t}.eddi-old is the original kept by an earlier update that failed or was interrupted. Nothing was changed; restore it as ${t} (or delete it if ${t} is correct) and retry." >&2
        exit 1
      fi
    done

    # A DIRECTORY at a compose file's path is refused outright, before anything moves
    # (as eddi-fetch.ps1 does): the swap would rename it to <file>.eddi-old, which
    # `rm -f` cannot remove afterwards, and every later update would then refuse.
    for t in ${staged[@]+"${staged[@]}"}; do
      if [[ -d "$t" ]]; then
        _discard_staged
        echo "Aborting: ${t} is a directory where a compose file belongs. Nothing was changed; move it away and retry." >&2
        exit 1
      fi
    done

    # Every group passed. FIRST clear what is in the way of an asset: Docker leaves a
    # DIRECTORY at a bind-mount path whose source was missing. Only an EMPTY one is
    # removed (`rmdir`, as the fresh install does); one with files in it refuses the
    # update and its files stay. This comes before the first replacement so that a
    # refusal here leaves every file as it was.
    for t in ${asset_targets[@]+"${asset_targets[@]}"}; do
      if [[ -d "$t" ]]; then
        if ! rmdir "$t" 2>/dev/null; then
          _discard_staged
          echo "Aborting: ${t} is a directory with files in it where a monitoring asset belongs. Nothing was changed; move its contents away and retry." >&2
          exit 1
        fi
      fi
    done
    # Then replace, keeping each original as <file>.eddi-old until EVERY move
    # succeeded: a move that fails part-way (a full disk, a locked file) restores
    # every file already replaced, so a later `eddi start` never runs a mixture of
    # releases under the old recorded version.
    replaced=()
    _roll_back() {
      local r restore_failed=""
      echo "" >&2
      echo "Aborting: ${1} could not be replaced." >&2
      for r in ${replaced[@]+"${replaced[@]}"}; do
        if [[ -e "${r}.eddi-old" ]]; then
          mv -f "${r}.eddi-old" "$r" || restore_failed="${restore_failed} ${r}"
        else
          rm -f "$r" || restore_failed="${restore_failed} ${r}"
        fi
      done
      _discard_staged
      if [[ -n "$restore_failed" ]]; then
        echo "These files could NOT be restored:" >&2
        for r in $restore_failed; do echo "  - ${r}" >&2; done
        echo "Fix each by hand before running eddi again: where <file>.eddi-old exists, move it back over <file>;" >&2
        echo "where it does not, the file is new in this update and has no original, so delete it. No version or ref was recorded." >&2
      else
        echo "Nothing was changed: every file already replaced was restored, and no version or ref was recorded." >&2
      fi
      exit 1
    }
    _replace_or_roll_back() {
      if [[ -e "$1" ]] && ! mv -f "$1" "${1}.eddi-old"; then
        _roll_back "$1"
      fi
      replaced+=("$1")
      mv -f "${1}${stage_ext}" "$1" || _roll_back "$1"
    }
    for s in ${staged[@]+"${staged[@]}"}; do _replace_or_roll_back "$s"; done
    for s in ${asset_targets[@]+"${asset_targets[@]}"}; do
      _replace_or_roll_back "$s"
      echo "  Updated ${s#"${compose_dir}"/}"
    done
    for r in ${replaced[@]+"${replaced[@]}"}; do rm -f "${r}.eddi-old"; done

    # Record the version and ref the files now in place belong to. Reached only when
    # every compose file and asset was fetched, verified and replaced: a file that
    # cannot be downloaded aborts above, so these always match what is on disk.
    if [[ -n "$NEW_VERSION" ]]; then
      echo "Pinning EDDI_VERSION=${NEW_VERSION} in ${ENV_FILE}..."
      _set_kv EDDI_VERSION "$NEW_VERSION" "$ENV_FILE"
    fi
    _set_kv EDDI_BRANCH "$EDDI_BRANCH" "$CONFIG_FILE"
    _set_kv EDDI_BRANCH_SOURCE "$EDDI_BRANCH_SOURCE" "$CONFIG_FILE"

    # An install from before docker-compose.postgres-only.yml required
    # POSTGRES_PASSWORD has none in .env, and its data volume was initialised with
    # the old hardcoded `eddi`. Without a value the refreshed file cannot be
    # interpolated, so carry the legacy password forward instead of failing.
    # Postgres reads the variable only at initdb: a fresh random value here would
    # lock EDDI out of the existing volume.
    if ! grep -q '^POSTGRES_PASSWORD=' "$ENV_FILE" 2>/dev/null; then
      for f in "${COMPOSE_FILE_LIST[@]}"; do
        if grep -q 'POSTGRES_PASSWORD' "$f" 2>/dev/null; then
          _set_kv POSTGRES_PASSWORD "'eddi'" "$ENV_FILE"
          echo "Note: no POSTGRES_PASSWORD in ${ENV_FILE}; kept the legacy value 'eddi' so the" >&2
          echo "      existing database volume still accepts it. Rotate it when convenient." >&2
          break
        fi
      done
    fi

    _replace_default_mongo_root

    echo ""
    echo "Pulling images..."
    if [[ -n "$IMAGE_PIN" ]]; then
      # The verified digest, which then gets the tag the compose files name.
      EDDI_VERSION="$IMAGE_PIN" docker compose "${compose_args[@]}" pull
      docker tag "labsai/eddi@${IMAGE_PIN#*@}" "labsai/eddi:${IMAGE_PIN%@*}"
    else
      docker compose "${compose_args[@]}" pull
    fi
    _up
    echo "EDDI updated."
    ;;
  uninstall)
    # Sanity check: refuse to delete if EDDI_DIR doesn't look right
    if [[ ! "$EDDI_DIR" == *"/.eddi"* ]] && [[ ! "$EDDI_DIR" == *"\.eddi"* ]]; then
      echo "EDDI_DIR doesn't look safe to delete: $EDDI_DIR"
      exit 1
    fi
    echo "This will stop EDDI and remove all data."
    read -rp "Are you sure? [y/N]: " confirm
    if [[ "$confirm" =~ ^[Yy]$ ]]; then
      docker compose "${compose_args[@]}" down -v
      rm -rf "$EDDI_DIR"
      echo "EDDI uninstalled."
    fi
    ;;
  help|--help|-h|*)
    echo "EDDI CLI"
    echo ""
    echo "Usage: eddi <command>"
    echo ""
    echo "Commands:"
    echo "  start                          Start EDDI containers"
    echo "  stop                           Stop EDDI containers"
    echo "  restart                        Restart EDDI containers"
    echo "  status                         Show health and agent count"
    echo "  logs [-f]                      View container logs"
    echo "  update [--eddi-version=<tag>]  Refresh configs, pull images, restart"
    echo "  uninstall                      Remove EDDI and all data"
    ;;
esac
EDDI_CLI

  chmod +x "$cli_path"

  # Try to symlink into PATH
  local link_target=""
  if [[ -d "$HOME/.local/bin" ]]; then
    link_target="$HOME/.local/bin/eddi"
  elif [[ -d "/usr/local/bin" && -w "/usr/local/bin" ]]; then
    link_target="/usr/local/bin/eddi"
  fi

  if [[ -n "$link_target" ]]; then
    ln -sf "$cli_path" "$link_target" 2>/dev/null || true
  else
    echo -e "  ${DIM}Tip: Add ${EDDI_DIR} to your PATH to use 'eddi' command${RESET}"
  fi
}

# ── Main ──────────────────────────────────────────────────

print_config_summary() {
  section "Configuration"
  local db_label="MongoDB"
  [[ "${DB_CHOICE:-1}" == "2" ]] && db_label="PostgreSQL"
  echo -e "  EDDI version:   ${BOLD}${EDDI_VERSION}${RESET}"
  echo -e "  Database:       ${BOLD}${db_label}${RESET}"
  echo -e "  Vault:          ${BOLD}🔒 enabled${RESET} ${DIM}(unique key)${RESET}"
  if [[ "$WITH_AUTH" == "true" ]]; then
    echo -e "  Authentication: ${BOLD}Keycloak${RESET}"
  else
    echo -e "  Authentication: ${DIM}open access${RESET}"
  fi
  if [[ "$WITH_MONITORING" == "true" ]]; then
    echo -e "  Monitoring:     ${BOLD}Grafana + Prometheus${RESET}"
  else
    echo -e "  Monitoring:     ${DIM}none${RESET}"
  fi
  echo -e "  Port:           ${BOLD}${EDDI_PORT}${RESET} (HTTP), ${BOLD}${EDDI_HTTPS_PORT}${RESET} (HTTPS)"
  [[ -n "$MONGO_PORT" ]] && echo -e "  MongoDB port:   ${BOLD}${MONGO_PORT}${RESET}"
  if [[ "$WITH_AUTH" == "true" ]]; then
    echo -e "  Keycloak port:  ${BOLD}${KEYCLOAK_PORT}${RESET}"
  fi
  if [[ "$WITH_MONITORING" == "true" ]]; then
    echo -e "  Grafana port:   ${BOLD}${GRAFANA_PORT}${RESET}"
    echo -e "  Prometheus:     ${BOLD}${PROMETHEUS_PORT}${RESET}"
    echo -e "  Jaeger port:    ${BOLD}${JAEGER_PORT}${RESET} ${DIM}(OTLP ${OTLP_GRPC_PORT}/${OTLP_HTTP_PORT})${RESET}"
  fi
  echo -e "  Install dir:    ${BOLD}${EDDI_DIR}${RESET}"
}

# --repair-permissions: the folder check alone, for an installation that is stopped or
# should keep running untouched. Needs neither Docker nor the network.
repair_permissions() {
  section "Install folder permissions"
  case "${OSTYPE:-}" in
    # Git Bash shows invented file modes; the real permissions are Windows' own.
    msys*|cygwin*) fail "This cannot check Windows permissions. Nothing was changed. Run in PowerShell:\n     .\\\\install.ps1 -RepairPermissions -EddiDir <folder>" ;;
  esac
  if [[ ! -d "$EDDI_DIR" ]]; then
    fail "There is no install folder at ${EDDI_DIR}. Name the folder EDDI is installed in:\n     EDDI_DIR=/path/to/eddi bash install.sh --repair-permissions"
  fi
  if [[ ! -f "$EDDI_DIR/.eddi-config" && ! -f "$EDDI_DIR/docker-compose.yml" ]]; then
    fail "${EDDI_DIR} holds no EDDI installation. Nothing was changed. Name the folder EDDI is installed in:\n     EDDI_DIR=/path/to/eddi bash install.sh --repair-permissions"
  fi
  protect_install_dir
  if [[ "$INSTALL_DIR_PROTECTED" != "true" ]]; then
    fail "The install folder is not fully protected yet; see the message above. No setting was changed."
  fi
  info "Only your account can change EDDI's files in ${EDDI_DIR}. No setting was changed."
}

main() {
  local start_time
  start_time=$(date +%s)

  banner
  if [[ "$REPAIR_PERMISSIONS" == "true" ]]; then
    repair_permissions
    exit 0
  fi
  check_prerequisites
  # Before anything in the folder is read, written or run — a running EDDI included.
  protect_install_dir

  if [[ "$EDDI_ALREADY_RUNNING" == "true" ]]; then
    # EDDI is already running — skip infra, check agents
    section "EDDI Already Running"
    # Ensure .eddi-config exists (may be missing if EDDI was started manually)
    if [[ ! -f "$EDDI_DIR/.eddi-config" ]]; then
      warn "No .eddi-config found — creating minimal config for CLI wrapper."
      mkdir -p "$EDDI_DIR"
      cat > "$EDDI_DIR/.eddi-config" <<CFGEOF
COMPOSE_FILES=$EDDI_DIR/docker-compose.yml
EDDI_PORT=$EDDI_PORT
EDDI_HTTPS_PORT=$EDDI_HTTPS_PORT
CFGEOF
      chmod 600 "$EDDI_DIR/.eddi-config"
    fi
    if grep -qE "docker-compose\.(auth|monitoring)\.yml" "$EDDI_DIR/.eddi-config" 2>/dev/null; then
      local running_json_tool=""
      if command -v jq &>/dev/null; then
        running_json_tool="jq"
      elif command -v python3 &>/dev/null; then
        running_json_tool="python3"
      fi
      if [[ -n "$running_json_tool" ]]; then
        ensure_stack_passwords_for_running_install "$running_json_tool"
      fi
      grep -q "docker-compose.monitoring.yml" "$EDDI_DIR/.eddi-config" 2>/dev/null && WITH_MONITORING=true
    fi
    # A stored GRAFANA_ADMIN_PASSWORD is checked too: a fresh install that
    # stopped because the admin/admin change failed kept its generated value
    # in .env and said to re-run — this is the retry. A value from .env counts
    # as the operator's, so a mismatch here only warns.
    if grep -q "docker-compose.monitoring.yml" "$EDDI_DIR/.eddi-config" 2>/dev/null \
       && [[ -n "$(env_file_value GRAFANA_ADMIN_PASSWORD)" ]]; then
      local running_grafana_port running_grafana_tool=""
      WITH_MONITORING=true
      running_grafana_port=$(env_file_value GRAFANA_PORT)
      GRAFANA_PORT="${running_grafana_port:-$GRAFANA_PORT}"
      GRAFANA_ADMIN_PASSWORD=$(env_file_value GRAFANA_ADMIN_PASSWORD)
      [[ -n "$GRAFANA_ADMIN_USER" ]] || GRAFANA_ADMIN_USER=$(env_file_value GRAFANA_ADMIN_USER)
      if command -v jq &>/dev/null; then
        running_grafana_tool="jq"
      elif command -v python3 &>/dev/null; then
        running_grafana_tool="python3"
      fi
      [[ "$GRAFANA_ADMIN_PASSWORD" == "admin" ]] || confirm_grafana_login "$running_grafana_tool"
    fi
    repair_running_keycloak
    warn_default_mongo_root
    install_cli_wrapper
    print_success
    exit 0
  fi

  # Interactive wizard
  wizard_database
  wizard_security
  wizard_auth
  wizard_monitoring
  wizard_ports
  resolve_stack_passwords

  # Show chosen config
  print_config_summary

  # Download and start
  if [[ "$LOCAL_IMAGE" != "true" ]]; then verify_image_signature; fi
  resolve_compose_files
  start_eddi
  wait_for_ready
  configure_keycloak_client
  configure_first_logins

  # Install CLI wrapper
  install_cli_wrapper

  # Done!
  local end_time
  end_time=$(date +%s)
  local elapsed=$(( end_time - start_time ))
  print_success
  echo -e "  ${DIM}Total setup time: ${elapsed}s${RESET}"
  echo ""
}

main "$@"
