#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
#  EDDI — GCP VM Provisioner
#
#  Creates a Google Cloud VM, installs Docker, and runs EDDI via install.sh.
#  Optionally sets up nginx + Let's Encrypt HTTPS with Keycloak auth.
#
#  Prerequisites:
#    - gcloud CLI installed and authenticated  (gcloud auth login)
#    - A GCP project set                       (gcloud config set project <id>)
#      or pass --project=<id> to every command
#
#  COMMANDS
#  ────────
#    create   Provision a new VM and install EDDI
#    delete   Delete a VM (and its static IP if reserved)
#    list     List all EDDI VMs in the project
#    ssh      Open an interactive SSH session to a VM
#    status   Show VM state and EDDI health
#    logs     Stream the EDDI startup log from the VM
#    ip       Print the external IP of a VM
#
#  USAGE EXAMPLES
#  ──────────────
#    # Auth-protected demo, firewall scoped to your IP (recommended default)
#    ./gcp/provision-vm.sh create --with-auth
#
#    # Quick open-access demo (no auth) — must acknowledge it is unauthenticated;
#    # the firewall is still scoped to your IP unless you also pass --source-ranges
#    ./gcp/provision-vm.sh create --i-understand-public
#
#    # Keycloak + Let's Encrypt HTTPS  ← recommended for demos
#    ./gcp/provision-vm.sh create --with-auth --https \
#        --letsencrypt-email=you@example.com
#
#    # Production with static IP
#    ./gcp/provision-vm.sh create --name=eddi-prod \
#        --machine-type=e2-standard-4 \
#        --with-auth --https --letsencrypt-email=you@example.com \
#        --static-ip --project=my-gcp-project
#
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail

# ── Defaults ─────────────────────────────────────────────────────────────────

DEFAULT_VM_NAME="eddi-demo"
DEFAULT_MACHINE_TYPE="e2-standard-2"   # 2 vCPU, 8 GB RAM
DEFAULT_ZONE="us-central1-a"
DEFAULT_DISK_SIZE="30"                 # GB, SSD boot disk
DEFAULT_IMAGE_FAMILY="ubuntu-2204-lts"
DEFAULT_IMAGE_PROJECT="ubuntu-os-cloud"
DEFAULT_EDDI_PORT="7070"
DEFAULT_EDDI_HTTPS_PORT="7443"
# Empty = the newest stable release tag, looked up at create time (resolve_eddi_branch);
# a failed lookup stops `create` (main only when asked for). It used to be `main`, so a VM ran whatever
# install.sh and compose files main held at that moment, as root.
DEFAULT_EDDI_BRANCH=""
DEFAULT_EDDI_VERSION="latest"
NETWORK_TAG="eddi-server"
FIREWALL_RULE_HTTP="allow-eddi-http"
FIREWALL_RULE_HTTPS="allow-eddi-https"
FIREWALL_RULE_GRAFANA="allow-eddi-grafana"
FIREWALL_RULE_NGINX_HTTP="allow-eddi-nginx-http"
FIREWALL_RULE_NGINX_HTTPS="allow-eddi-nginx-https"

# ── Colors ────────────────────────────────────────────────────────────────────

if [[ -t 1 ]]; then
  BOLD='\033[1m'; GREEN='\033[0;32m'; YELLOW='\033[0;33m'
  RED='\033[0;31m'; CYAN='\033[0;36m'; DIM='\033[2m'; RESET='\033[0m'
else
  BOLD='' GREEN='' YELLOW='' RED='' CYAN='' DIM='' RESET=''
fi

info()    { echo -e "  ${GREEN}✅${RESET}  $1"; }
warn()    { echo -e "  ${YELLOW}⚠️   $1${RESET}"; }
fail()    { echo -e "  ${RED}❌  $1${RESET}" >&2; exit 1; }
step()    { echo -e "\n${BOLD}── $1${RESET}"; echo ""; }
dim()     { echo -e "  ${DIM}$1${RESET}"; }

# ── Help ──────────────────────────────────────────────────────────────────────

usage() {
  cat <<EOF

${BOLD}EDDI GCP VM Provisioner${RESET}

${BOLD}Usage:${RESET}
  $(basename "$0") <command> [options]

${BOLD}Commands:${RESET}
  create        Provision a new GCP VM and install EDDI
  update        Update EDDI image tag on an existing VM
  delete        Delete a VM (pass VM_NAME as first positional arg)
  list          List all EDDI VMs in the project
  ssh           SSH into a VM (pass VM_NAME as first positional arg)
  status        Check VM state and EDDI health
  logs          Stream startup/EDDI logs from the VM
  ip            Print the external IP of a VM

${BOLD}Create options:${RESET}
  --name=NAME               VM name                      [${DEFAULT_VM_NAME}]
  --zone=ZONE               GCP zone                     [${DEFAULT_ZONE}]
  --machine-type=TYPE       GCP machine type             [${DEFAULT_MACHINE_TYPE}]
  --disk-size=GB            Boot disk size in GB         [${DEFAULT_DISK_SIZE}]
  --project=PROJECT_ID      GCP project ID               [from gcloud config]
  --eddi-branch=BRANCH      EDDI git ref for install.sh  [--eddi-version's tag, else the latest release]
  --eddi-version=TAG        EDDI Docker image tag        [${DEFAULT_EDDI_VERSION}]
  --with-auth               Enable Keycloak OIDC auth
  --with-monitoring         Include Grafana + Prometheus
  --with-postgres           Use PostgreSQL instead of MongoDB
  --open-access             No auth — requires --i-understand-public
  --source-ranges=CIDR[,..] Restrict the firewall to these ranges
                            [default: the IP running this script, /32]
  --i-understand-public     Open the firewall to 0.0.0.0/0 AND allow an
                            open-access (no-auth) VM. Exposes EDDI to the whole
                            internet.
  --vault-key=KEY           REMOVED: startup-script metadata is readable by every process
                            on the VM, so the key is generated on the VM instead
                            (read it from /root/.eddi/.env on the VM after install)
  --https                   Set up nginx + Let's Encrypt HTTPS (implies --with-auth)
  --letsencrypt-email=EMAIL Email for Let's Encrypt notifications
  --static-ip               Reserve a static external IP address
  --no-wait                 Don't wait for EDDI to become healthy

${BOLD}Update options:${RESET}
  --eddi-version=TAG        New image tag to deploy (required)
  --no-wait                 Don't wait for EDDI to become healthy after restart

${BOLD}How HTTPS works:${RESET}
  When --https is passed, the VM installs nginx and requests a Let's Encrypt
  certificate for two sslip.io subdomains derived from the VM's external IP:

    EDDI:      https://<ip-with-dashes>.sslip.io/manage
    Keycloak:  https://auth.<ip-with-dashes>.sslip.io

  sslip.io is a free wildcard DNS service — no domain registration needed.
  e.g. for IP 34.27.206.65:  34-27-206-65.sslip.io

${BOLD}Machine type reference:${RESET}
  e2-medium      2 vCPU,  4 GB   minimum for testing
  e2-standard-2  2 vCPU,  8 GB   recommended for demo   (default)
  e2-standard-4  4 vCPU, 16 GB   recommended for production
  e2-standard-8  8 vCPU, 32 GB   high load / full stack

${BOLD}Examples:${RESET}
  # Auth-protected demo, firewall scoped to your IP (the safe default)
  $(basename "$0") create --with-auth

  # Open-access demo (no auth) — must be acknowledged explicitly
  $(basename "$0") create --i-understand-public

  # Keycloak + HTTPS (recommended for demos you share with others)
  $(basename "$0") create --with-auth --https \\
      --letsencrypt-email=you@example.com

  # Full production stack
  $(basename "$0") create --name=eddi-prod \\
      --machine-type=e2-standard-4 \\
      --with-auth --https --letsencrypt-email=you@example.com \\
      --with-postgres --static-ip \\
      --project=my-gcp-project

  # Update EDDI to a specific version
  $(basename "$0") update eddi-demo --eddi-version=6.0.0-RC2

  # Roll back to latest
  $(basename "$0") update eddi-demo --eddi-version=latest

  # Delete
  $(basename "$0") delete eddi-demo

  # SSH
  $(basename "$0") ssh eddi-demo

  # Watch install + HTTPS setup log
  $(basename "$0") logs eddi-demo

EOF
  exit 0
}

# ── Prerequisites ─────────────────────────────────────────────────────────────

check_prerequisites() {
  if ! command -v gcloud &>/dev/null; then
    fail "gcloud CLI not found.\n\n     Install: https://cloud.google.com/sdk/docs/install\n     Then:  gcloud auth login && gcloud config set project PROJECT_ID"
  fi
  if ! gcloud auth print-access-token &>/dev/null 2>&1; then
    fail "Not authenticated. Run: gcloud auth login"
  fi
  info "gcloud CLI found ($(gcloud version --format='value(Google Cloud SDK)' 2>/dev/null || echo 'unknown'))"
}

resolve_project() {
  if [[ -z "${GCP_PROJECT:-}" ]]; then
    GCP_PROJECT=$(gcloud config get-value project 2>/dev/null | tr -d '[:space:]') || true
  fi
  if [[ -z "$GCP_PROJECT" ]]; then
    fail "No GCP project set.\n     Run: gcloud config set project YOUR_PROJECT_ID\n     Or:  --project=YOUR_PROJECT_ID"
  fi
  info "Project: ${CYAN}${GCP_PROJECT}${RESET}"
}

# ── Exposure controls ───────────────────────────────────────────────────────

# The public IP of the machine running this script, used to scope firewall rules
# to the operator by default instead of to the whole internet.
detect_caller_ip() {
  local ip
  ip=$(curl -fsS --max-time 10 https://checkip.amazonaws.com 2>/dev/null | tr -d '[:space:]') || ip=""
  if [[ -z "$ip" ]]; then
    ip=$(curl -fsS --max-time 10 https://api.ipify.org 2>/dev/null | tr -d '[:space:]') || ip=""
  fi
  printf '%s' "$ip"
}

# Decide, once, what CIDR(s) the firewall rules will allow. Explicit
# --source-ranges always wins; --i-understand-public opens to the internet;
# otherwise the caller's detected IP is used and the create fails loudly if it
# cannot be determined (rather than silently falling back to 0.0.0.0/0).
resolve_source_ranges() {
  if [[ -n "$SOURCE_RANGES_EXPLICIT" ]]; then
    SOURCE_RANGES="$SOURCE_RANGES_EXPLICIT"
    info "Firewall scoped to --source-ranges: ${CYAN}${SOURCE_RANGES}${RESET}"
    return 0
  fi
  if [[ "$I_UNDERSTAND_PUBLIC" == "true" ]]; then
    SOURCE_RANGES="0.0.0.0/0"
    warn "Firewall will allow 0.0.0.0/0 — the whole internet — because --i-understand-public was passed."
    return 0
  fi
  local ip
  ip=$(detect_caller_ip)
  if [[ -z "$ip" ]]; then
    fail "Could not detect your public IP to scope the firewall rules.\n     Pass --source-ranges=<CIDR> (e.g. your office range) or --i-understand-public\n     to open the VM to the whole internet on purpose."
  fi
  SOURCE_RANGES="${ip}/32"
  info "Firewall scoped to your IP: ${CYAN}${SOURCE_RANGES}${RESET}  ${DIM}(override with --source-ranges=, widen with --i-understand-public)${RESET}"
}

# An open-access (no-auth) VM must be an explicit choice, never the default: the
# whole point of the guard is that `create` with no flags no longer stands up an
# unauthenticated EDDI reachable off-box.
require_auth_or_public_ack() {
  if [[ "$WITH_AUTH" != "true" && "$I_UNDERSTAND_PUBLIC" != "true" ]]; then
    fail "Refusing to create an open-access (no authentication) EDDI VM.\n\n     Every API endpoint would be reachable without a token. Choose one:\n       • add --with-auth            → Keycloak OIDC login (recommended)\n       • add --i-understand-public  → create it unauthenticated anyway\n\n     By default the firewall is scoped to your own IP; --i-understand-public also\n     opens it to 0.0.0.0/0 unless you pass --source-ranges=<CIDR> as well."
  fi
}

# ── Firewall rules ────────────────────────────────────────────────────────────

# Sorted, comma-joined form of a source-range list, so "a,b" and "b,a" compare
# equal. gcloud prints sourceRanges with ';' under value(...list()) on some
# versions and ',' on others; both are normalised.
normalize_ranges() {
  printf '%s' "$1" | tr ';, ' '\n\n\n' | grep -v '^$' | sort -u | paste -s -d , -
}

# $4 (optional) overrides SOURCE_RANGES for this one rule — used only for the
# ACME port-80 rule, which Let's Encrypt must reach from its own servers.
ensure_firewall_rule() {
  local rule_name="$1"
  local ports="$2"
  local description="$3"
  local ranges="${4:-$SOURCE_RANGES}"

  # An existing rule is reused only if it already has the ranges this run
  # resolved. Rules are global to the project and a previous run (or an older
  # version of this script, which omitted --source-ranges) may have left one open
  # to 0.0.0.0/0 — skipping it would tag a new VM into a world-open rule while
  # the summary claims the firewall is scoped. Reconcile instead.
  local existing
  if existing=$(gcloud compute firewall-rules describe "$rule_name" \
      --project="$GCP_PROJECT" --format='value(sourceRanges.list())' 2>/dev/null); then
    if [[ "$(normalize_ranges "$existing")" == "$(normalize_ranges "$ranges")" ]]; then
      dim "Firewall rule '${rule_name}' already exists with source ${ranges} — reusing."
      return 0
    fi
    warn "Firewall rule '${rule_name}' exists with source '${existing:-<none>}'; setting it to '${ranges}'. It applies to every VM tagged '${NETWORK_TAG}' in this project."
    echo -ne "  Updating firewall rule '${rule_name}' (source: ${ranges})... "
    local upd_err
    upd_err=$(mktemp /tmp/eddi-fw-err-XXXXXX)
    if gcloud compute firewall-rules update "$rule_name" \
      --project="$GCP_PROJECT" \
      --source-ranges="$ranges" \
      --quiet >/dev/null 2>"$upd_err"; then
      echo -e "${GREEN}✅${RESET}"
      rm -f "$upd_err"
      return 0
    fi
    echo ""
    echo -e "  ${RED}❌  Failed to update firewall rule '${rule_name}':${RESET}"
    sed 's/^/    /' "$upd_err" >&2
    rm -f "$upd_err"
    exit 1
  fi

  echo -ne "  Creating firewall rule '${rule_name}' (source: ${ranges})... "
  local fw_err
  fw_err=$(mktemp /tmp/eddi-fw-err-XXXXXX)
  # --source-ranges is REQUIRED here: gcloud defaults an omitted value to
  # 0.0.0.0/0, which is how these rules used to publish EDDI (and the admin/admin
  # Keycloak) to the entire internet. SOURCE_RANGES is resolved before any rule is
  # created (resolve_source_ranges), so it is always a concrete, non-empty value.
  if gcloud compute firewall-rules create "$rule_name" \
    --project="$GCP_PROJECT" \
    --direction=INGRESS \
    --priority=1000 \
    --network=default \
    --action=ALLOW \
    --rules="tcp:${ports}" \
    --source-ranges="$ranges" \
    --target-tags="$NETWORK_TAG" \
    --description="$description" \
    --quiet >/dev/null 2>"$fw_err"; then
    echo -e "${GREEN}✅${RESET}"
  else
    echo ""
    echo -e "  ${RED}❌  Failed to create firewall rule '${rule_name}':${RESET}"
    sed 's/^/    /' "$fw_err" >&2
    rm -f "$fw_err"
    exit 1
  fi
  rm -f "$fw_err"
}

setup_firewall_rules() {
  step "Firewall Rules"

  # Direct EDDI ports. Without --https they are how EDDI is reached. With
  # --https they are NOT opened at all: EDDI is then bound to the VM's loopback
  # (see the startup script) and nginx on 443 is the only way in, so a direct rule
  # would lead to a closed port while advertising plain http for a login system
  # whose tokens must not travel over it. (A VM created earlier with --https keeps
  # its old allow-eddi-http / allow-eddi-https rules: delete them with
  # `gcloud compute firewall-rules delete`.)
  if [[ "$SETUP_HTTPS" != "true" ]]; then
    ensure_firewall_rule "$FIREWALL_RULE_HTTP" \
      "$EDDI_PORT" "EDDI HTTP API and dashboard (direct)"
    ensure_firewall_rule "$FIREWALL_RULE_HTTPS" \
      "$EDDI_HTTPS_PORT" "EDDI HTTPS (direct)"
  fi

  # No rule for Keycloak's :8180. docker-compose.auth.yml publishes it on the
  # VM's loopback only (KEYCLOAK_BIND defaults to 127.0.0.1): on the HTTPS path
  # nginx proxies https://auth.<ip>.sslip.io to it, and without HTTPS a browser
  # login only works through an SSH tunnel anyway (see print_success). A firewall
  # hole would lead nowhere.

  # Grafana (3000) and Prometheus (9090) are deliberately NOT opened: the
  # monitoring compose publishes them on the VM's loopback only (Prometheus has
  # no auth worth exposing), so they are reached over an SSH
  # tunnel, not a firewall hole. See the SSH-tunnel note in print_success.

  # nginx ports — needed for Let's Encrypt HTTP-01 challenge and HTTPS traffic.
  #
  # Port 80 is the ONE rule that is not caller-scoped: Let's Encrypt validates
  # HTTP-01 by fetching /.well-known/acme-challenge/ from its own (unpublished,
  # changing) addresses, so a /32 rule would make issuance fail on every scoped
  # create. Nothing on :80 can be abused — during issuance nginx serves only the
  # ACME webroot and a static "being configured" text, and afterwards only a 301
  # to https — while 443, which carries EDDI and Keycloak, stays scoped.
  if [[ "$SETUP_HTTPS" == "true" ]]; then
    ensure_firewall_rule "$FIREWALL_RULE_NGINX_HTTP" \
      "80" "nginx HTTP (Let's Encrypt ACME challenge + HTTP→HTTPS redirect only)" \
      "0.0.0.0/0"
    ensure_firewall_rule "$FIREWALL_RULE_NGINX_HTTPS" \
      "443" "nginx HTTPS reverse proxy (EDDI + Keycloak)"
  fi
}

# ── Static IP ─────────────────────────────────────────────────────────────────

maybe_reserve_static_ip() {
  [[ "$STATIC_IP" != "true" ]] && return 0

  local address_name="${VM_NAME}-ip"
  local region="${ZONE%-*}"

  step "Static IP"

  if gcloud compute addresses describe "$address_name" \
      --region="$region" --project="$GCP_PROJECT" &>/dev/null 2>&1; then
    dim "Static IP '${address_name}' already exists — reusing."
    RESERVED_IP=$(gcloud compute addresses describe "$address_name" \
      --region="$region" --project="$GCP_PROJECT" \
      --format='value(address)' 2>/dev/null)
    info "Reserved IP: ${CYAN}${RESERVED_IP}${RESET}"
    return 0
  fi

  echo -ne "  Reserving static IP '${address_name}'... "
  gcloud compute addresses create "$address_name" \
    --region="$region" --project="$GCP_PROJECT" --quiet >/dev/null 2>&1
  echo -e "${GREEN}✅${RESET}"

  RESERVED_IP=$(gcloud compute addresses describe "$address_name" \
    --region="$region" --project="$GCP_PROJECT" \
    --format='value(address)' 2>/dev/null)
  info "Reserved IP: ${CYAN}${RESERVED_IP}${RESET}"
}

# ── Startup script ────────────────────────────────────────────────────────────
#
# All variables from this script that should be evaluated at provision time
# (e.g. ${EDDI_BRANCH}) are written unescaped.
# Variables that should be evaluated at runtime on the VM (e.g. ${EXTERNAL_IP})
# are written as \${VAR} so they survive into the startup script file.
#
# For the nginx config template we use placeholder tokens (e.g. __EDDI_DOMAIN__)
# and substitute them at runtime with sed — this avoids conflicts between bash
# ${VAR} syntax and nginx $var syntax inside heredocs.

build_startup_script() {
  local install_flags="--defaults"
  if [[ "$WITH_AUTH" == "true" ]];       then install_flags+=" --with-auth"; fi
  if [[ "$WITH_MONITORING" == "true" ]]; then install_flags+=" --with-monitoring"; fi
  if [[ "$WITH_POSTGRES" == "true" ]];   then install_flags+=" --db=postgres"; fi
  # No --vault-key here: the startup script is instance metadata and is echoed into
  # /var/log/eddi-install.log, so the VM generates its own master key (install.sh).

  # Capture provision-time values into locals so the heredoc picks them up cleanly
  local p_branch="${EDDI_BRANCH}"
  local p_version="${EDDI_VERSION}"
  local p_port="${EDDI_PORT}"
  local p_https_port="${EDDI_HTTPS_PORT}"
  local p_flags="${install_flags}"
  local p_setup_https="${SETUP_HTTPS}"
  local p_le_email="${LETSENCRYPT_EMAIL:-admin@example.com}"
  local p_with_auth="${WITH_AUTH}"
  local p_i_understand_public="${I_UNDERSTAND_PUBLIC}"
  local p_kc_admin_file="${KC_ADMIN_FILE}"
  # Opt-in for a release whose SHA256SUMS does not list install.sh (or cannot be
  # downloaded): without it the VM refuses to run an unverified install.sh.
  local p_allow_unverified="false"
  if [[ "${EDDI_ALLOW_UNVERIFIED_INSTALLER:-}" == "true" ]]; then p_allow_unverified="true"; fi

  cat <<STARTUP_SCRIPT
#!/usr/bin/env bash
# EDDI VM startup script — auto-executed by GCP on first boot
set -euo pipefail

LOGFILE="/var/log/eddi-install.log"
exec > >(tee -a "\$LOGFILE") 2>&1

echo "=== EDDI startup script starting at \$(date) ==="

export DEBIAN_FRONTEND=noninteractive
export HOME=/root
export USER=root

# ── [1/6] System packages ──────────────────────────────────────────────────────
echo "[1/6] Updating system packages..."
apt-get update -qq
apt-get upgrade -y -qq
apt-get install -y -qq \\
  curl jq ca-certificates gnupg lsb-release \\
  nginx certbot python3-certbot-nginx

# ── [2/6] Docker ───────────────────────────────────────────────────────────────
echo "[2/6] Installing Docker..."
if ! command -v docker &>/dev/null; then
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://download.docker.com/linux/ubuntu/gpg \\
    -o /etc/apt/keyrings/docker.asc
  chmod a+r /etc/apt/keyrings/docker.asc
  echo "deb [arch=\$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] \\
    https://download.docker.com/linux/ubuntu \\
    \$(. /etc/os-release && echo "\$VERSION_CODENAME") stable" \\
    > /etc/apt/sources.list.d/docker.list
  apt-get update -qq
  apt-get install -y -qq \\
    docker-ce docker-ce-cli containerd.io \\
    docker-buildx-plugin docker-compose-plugin
  systemctl enable docker
  systemctl start docker
  echo "Docker installed: \$(docker --version)"
else
  echo "Docker already installed: \$(docker --version)"
fi
# Remove stale Docker config that may cause "permission denied" on pull
systemctl start docker 2>/dev/null || true
rm -rf /root/.docker

# ── [3/6] External IP + sslip.io domains ───────────────────────────────────────
echo "[3/6] Detecting external IP..."
EXTERNAL_IP=\$(curl -sf \\
  "http://metadata.google.internal/computeMetadata/v1/instance/network-interfaces/0/access-configs/0/external-ip" \\
  -H "Metadata-Flavor: Google" || echo "")
echo "External IP: \${EXTERNAL_IP}"

HTTPS_ENABLED=false
EDDI_DOMAIN=""
KC_DOMAIN=""
# True on a re-run (every boot) that finds the public site an earlier run enabled.
PUBLIC_SITE_WAS_LIVE=false

if [[ "${p_setup_https}" == "true" && -n "\${EXTERNAL_IP}" ]]; then
  IP_DASHES="\${EXTERNAL_IP//./-}"
  EDDI_DOMAIN="\${IP_DASHES}.sslip.io"
  KC_DOMAIN="auth.\${IP_DASHES}.sslip.io"
  echo "EDDI domain:     \${EDDI_DOMAIN}"
  echo "Keycloak domain: \${KC_DOMAIN}"
fi

# ── [4/6] Let's Encrypt certificate ────────────────────────────────────────────
if [[ "${p_setup_https}" == "true" && -n "\${EDDI_DOMAIN}" ]]; then
  echo "[4/6] Requesting Let's Encrypt certificate..."

  mkdir -p /var/www/certbot
  rm -f /etc/nginx/sites-enabled/default

  # Minimal nginx config just to serve the ACME HTTP-01 challenge
  cat > /etc/nginx/sites-available/eddi-acme <<'ACME_NGINX'
server {
    listen 80 default_server;
    server_name _;
    location /.well-known/acme-challenge/ {
        root /var/www/certbot;
    }
    location / {
        return 200 "EDDI is being configured, please wait...";
        add_header Content-Type text/plain;
    }
}
ACME_NGINX

  ln -sf /etc/nginx/sites-available/eddi-acme /etc/nginx/sites-enabled/eddi-acme
  # This script runs again on every boot. A public site an earlier run enabled (only
  # after it had restricted the Keycloak client) stays up through the installer
  # download and the Keycloak recheck below, so a transient failure there (GitHub,
  # SHA256SUMS, the admin API) leaves a configured VM serving HTTPS as before. It is
  # taken down only when the recheck CONFIRMS the client is not restricted, or when
  # HTTPS cannot be set up at all (step 6). A first run has no such site: nginx
  # serves only the ACME / "being configured" site until the client was restricted.
  if [[ -L /etc/nginx/sites-enabled/eddi && -s "/etc/letsencrypt/live/\${EDDI_DOMAIN}/fullchain.pem" ]]; then
    PUBLIC_SITE_WAS_LIVE=true
    echo "Keeping the public HTTPS site an earlier run enabled while this run rechecks it."
  else
    rm -f /etc/nginx/sites-enabled/eddi
  fi
  systemctl enable nginx
  nginx -t && systemctl restart nginx

  if certbot certonly \\
      --webroot \\
      --webroot-path /var/www/certbot \\
      --non-interactive \\
      --agree-tos \\
      -m "${p_le_email}" \\
      -d "\${EDDI_DOMAIN}" \\
      -d "\${KC_DOMAIN}" 2>&1; then
    HTTPS_ENABLED=true
    echo "Certificate obtained for \${EDDI_DOMAIN} and \${KC_DOMAIN}"
  elif [[ "\${PUBLIC_SITE_WAS_LIVE}" == "true" ]] && openssl x509 -checkend 86400 -noout \\
      -in "/etc/letsencrypt/live/\${EDDI_DOMAIN}/fullchain.pem" >/dev/null 2>&1; then
    # A failed renewal of a certificate that is still valid is not a reason to take
    # the site down; the daily certbot renew retries.
    HTTPS_ENABLED=true
    echo "WARNING: renewing the certificate failed; the current one is still valid for at least a day,"
    echo "         so the public site stays. The daily certbot renew retries. Check: certbot certificates"
  else
    echo "WARNING: Let's Encrypt cert request failed — will continue without HTTPS."
    echo "         EDDI is bound to the VM's loopback only and no direct port is open:"
    echo "         reach it over an SSH tunnel until the certificate is obtained."
    echo "         Check: certbot certificates"
  fi
else
  echo "[4/6] Skipping Let's Encrypt (HTTPS not requested)."
fi

# ── [5/6] EDDI install ─────────────────────────────────────────────────────────
echo "[5/6] Installing EDDI (branch: ${p_branch}, version: ${p_version}, flags: ${p_flags})..."
export EDDI_BRANCH="${p_branch}"
export EDDI_VERSION="${p_version}"
export EDDI_PORT="${p_port}"
export EDDI_HTTPS_PORT="${p_https_port}"
# Where EDDI is published INSIDE the VM. The compose files default to 127.0.0.1 so
# a laptop install is not exposed by accident.
#   --https     keep that loopback default: nginx (443, TLS) proxies to it on this
#               VM, and no firewall rule opens the direct port, so there is no
#               plain-http path to EDDI from outside. If the certificate cannot be
#               obtained EDDI stays loopback-only (reach it over an SSH tunnel)
#               rather than being exposed over http.
#   otherwise   0.0.0.0: the whole point is to reach it at the VM's external IP.
#               Off-box exposure is controlled by the IP-scoped firewall and the
#               require_auth_or_public_ack gate, not by the bind address.
if [[ "${p_setup_https}" == "true" ]]; then
  export EDDI_BIND="127.0.0.1"
else
  export EDDI_BIND="0.0.0.0"
fi
# docker-compose.yml refuses that bind address while authentication is off
# (its bind-guard service), and install.sh checks the same thing before pulling
# images. The require_auth_or_public_ack gate above already made the operator
# choose --with-auth or --i-understand-public, so this carries that choice to
# the VM: "true" only when --i-understand-public was passed.
export EDDI_I_UNDERSTAND_PUBLIC="${p_i_understand_public}"
# Keycloak master-realm admin password (--with-auth only). Generated HERE, on the
# VM, and kept in a root-only file — never on the provisioning machine and never
# in this script: the startup script is instance metadata, which every process
# on the VM (containers included) can read from the metadata server. Created
# once; later boots re-read the same file, so it keeps matching the admin
# Keycloak bootstrapped into its volume on first start. Exported so
# docker-compose.auth.yml's \${KC_BOOTSTRAP_ADMIN_PASSWORD:-admin} and
# install.sh use it instead of admin/admin; install.sh records it in .env.
if [[ "${p_with_auth}" == "true" ]]; then
  if [[ ! -s "${p_kc_admin_file}" ]]; then
    KC_PW=\$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | cut -c1-24)
    if [[ \${#KC_PW} -lt 16 ]]; then
      echo "ERROR: could not generate a Keycloak admin password." >&2
      exit 1
    fi
    ( umask 077
      printf 'KC_BOOTSTRAP_ADMIN_USERNAME=%s\nKC_BOOTSTRAP_ADMIN_PASSWORD=%s\n' \\
        "${KC_ADMIN_USERNAME}" "\${KC_PW}" > "${p_kc_admin_file}" )
    unset KC_PW
  fi
  chmod 600 "${p_kc_admin_file}"
  set -a
  # shellcheck disable=SC1090
  . "${p_kc_admin_file}"
  set +a
fi

# install.sh runs as root and installs everything else, so it is downloaded to a
# file and, when the ref is a release tag, compared with that release's SHA256SUMS
# before it runs (the release job lists install.sh there). The list itself must
# carry the signature of the EDDI release workflow at that tag, checked with a
# pinned cosign, which stays installed so that install.sh and "eddi update" check
# it too. A moved tag or a
# replaced file is refused, and so is a release whose SHA256SUMS cannot be fetched
# or does not list install.sh, unless EDDI_ALLOW_UNVERIFIED_INSTALLER=true was set
# when the VM was provisioned. That setting is for what a release never had: from
# 6.6.0 on every release has a signed list, so a missing list or signature stops the
# script regardless. A branch is verified by TLS only, with a warning.
ALLOW_UNVERIFIED_INSTALLER="${p_allow_unverified}"
INSTALL_DIR=\$(mktemp -d /root/eddi-install.XXXXXX)
trap 'rm -rf "\${INSTALL_DIR}"' EXIT
INSTALL_SH="\${INSTALL_DIR}/install.sh"
curl -fsSL "https://raw.githubusercontent.com/labsai/EDDI/\${EDDI_BRANCH}/install.sh" -o "\${INSTALL_SH}"
_signed_release() {
  [[ "\$(printf '%s\n' 6.6.0 "\${EDDI_BRANCH%%-*}" | sort -V | head -n 1)" == "6.6.0" ]]
}
_cannot_check_signature() {
  echo "ERROR: \$1, so install.sh cannot be verified. Not running it. Reboot the VM to retry." >&2
  exit 1
}
_unverified_installer() {
  if [[ "\${ALLOW_UNVERIFIED_INSTALLER}" == "true" ]]; then
    echo "WARNING: \$1; install.sh is verified by TLS only (EDDI_ALLOW_UNVERIFIED_INSTALLER=true)." >&2
  else
    echo "ERROR: \$1, so install.sh cannot be verified. Not running it. Reboot the VM to retry; for an" >&2
    echo "       old release that never listed install.sh, re-provision with EDDI_ALLOW_UNVERIFIED_INSTALLER=true." >&2
    exit 1
  fi
}
# From https://github.com/sigstore/cosign/releases; move version and both hashes together.
COSIGN_VERSION="3.1.7"
_install_cosign() {
  local arch sha
  command -v cosign &>/dev/null && return 0
  case "\$(uname -m)" in
    x86_64) arch=amd64 sha=51c91de4d1a42872db0067b48518175e8cb08f6c1d53c21bdc8cb1c552f53afe ;;
    aarch64) arch=arm64 sha=c84ae4e7cf6e53144927a255cc74f160d737d916332d2e78eec681ec33b90977 ;;
    *) return 1 ;;
  esac
  curl -fsSL --max-time 300 "https://github.com/sigstore/cosign/releases/download/v\${COSIGN_VERSION}/cosign-linux-\${arch}" \\
    -o "\${INSTALL_DIR}/cosign" || return 1
  echo "\${sha}  \${INSTALL_DIR}/cosign" | sha256sum -c --status - || return 1
  install -m 0755 "\${INSTALL_DIR}/cosign" /usr/local/bin/cosign
}
# Stops unless the list is signed; only a release from before 6.6.0 has no signature.
_check_sums_signature() {
  local bundle="\${INSTALL_DIR}/SHA256SUMS.sigstore.json"
  if ! curl -fsSL --max-time 30 "https://github.com/labsai/EDDI/releases/download/\${EDDI_BRANCH}/SHA256SUMS.sigstore.json" -o "\${bundle}" || [[ ! -s "\${bundle}" ]]; then
    if _signed_release; then
      _cannot_check_signature "the signature of the SHA256SUMS of release \${EDDI_BRANCH} could not be downloaded"
    else
      echo "WARNING: release \${EDDI_BRANCH} predates signed checksums; its SHA256SUMS is used unsigned." >&2
    fi
  elif ! _install_cosign; then
    _cannot_check_signature "cosign \${COSIGN_VERSION}, which checks the signature of the SHA256SUMS, could not be installed"
  elif cosign verify-blob --bundle "\${bundle}" \\
      --certificate-identity "https://github.com/labsai/EDDI/.github/workflows/ci.yml@refs/tags/\${EDDI_BRANCH}" \\
      --certificate-oidc-issuer "https://token.actions.githubusercontent.com" "\${SUMS_FILE}" >/dev/null; then
    echo "The SHA256SUMS signature of release \${EDDI_BRANCH} is valid."
  else
    echo "ERROR: the SHA256SUMS of release \${EDDI_BRANCH} is not signed by the EDDI release workflow at that tag. Not running install.sh." >&2
    exit 1
  fi
}
if [[ "\${EDDI_BRANCH}" =~ ^[0-9]+[.][0-9]+[.][0-9]+(-[0-9A-Za-z.-]+)?\$ ]]; then
  SUMS_FILE="\${INSTALL_DIR}/SHA256SUMS"
  if curl -fsSL --max-time 30 "https://github.com/labsai/EDDI/releases/download/\${EDDI_BRANCH}/SHA256SUMS" -o "\${SUMS_FILE}" && [[ -s "\${SUMS_FILE}" ]]; then
    _check_sums_signature
    EXPECTED_SHA=\$(awk '\$2 == "install.sh" || \$2 == "*install.sh" { print \$1; exit }' "\${SUMS_FILE}")
    if [[ -z "\${EXPECTED_SHA}" ]]; then
      _unverified_installer "install.sh is not listed in the SHA256SUMS of release \${EDDI_BRANCH}"
    else
      ACTUAL_SHA=\$(sha256sum "\${INSTALL_SH}" | cut -d' ' -f1)
      if [[ "\${ACTUAL_SHA}" != "\${EXPECTED_SHA}" ]]; then
        echo "ERROR: install.sh at \${EDDI_BRANCH} does not match the release's SHA256SUMS (expected \${EXPECTED_SHA}, got \${ACTUAL_SHA}). Not running it." >&2
        exit 1
      fi
      echo "install.sh matches the SHA256SUMS of release \${EDDI_BRANCH}."
    fi
  elif _signed_release; then
    _cannot_check_signature "the SHA256SUMS of release \${EDDI_BRANCH} could not be downloaded"
  else
    _unverified_installer "release \${EDDI_BRANCH} has no downloadable SHA256SUMS"
  fi
else
  echo "WARNING: '\${EDDI_BRANCH}' is not a release; install.sh is verified by TLS only." >&2
fi
# Also after a branch or an old release, which need no cosign themselves: a later
# "eddi update" to a signed release checks the signature only when cosign is there.
_install_cosign || echo "WARNING: cosign could not be installed; 'eddi update' will not check release signatures until it is. Every boot tries again." >&2
bash "\${INSTALL_SH}" ${p_flags}
rm -rf "\${INSTALL_DIR}"
trap - EXIT

# ── [6/6] HTTPS reverse proxy + Keycloak HTTPS config ─────────────────────────
if [[ "\${HTTPS_ENABLED}" == "true" ]]; then
  echo "[6/6] Configuring nginx HTTPS reverse proxy..."

  CERT_DIR="/etc/letsencrypt/live/\${EDDI_DOMAIN}"
  # Set here, before the .env lookups below (it used to be assigned further down, so
  # the Keycloak port lookup read "/.env" and always fell back to 8180).
  EDDI_DIR="/root/.eddi"

  # Keycloak's published port as install.sh recorded it (it leaves 8180 when that is
  # taken); nginx and the admin calls below must use the same one.
  KC_PORT=\$(grep -m1 '^KEYCLOAK_PORT=' "\${EDDI_DIR}/.env" | cut -d= -f2- | tr -d "'\"") || KC_PORT=""
  [[ "\${KC_PORT}" =~ ^[0-9]+\$ ]] || KC_PORT=8180
  KC_BASE="http://127.0.0.1:\${KC_PORT}"

  # nginx config template — uses placeholder tokens to avoid clashing with
  # nginx's own \$variable syntax which must be preserved literally.
  cat > /tmp/nginx-eddi.tmpl <<'NGINX_TMPL'
server {
    listen 80;
    server_name __EDDI_DOMAIN__ __KC_DOMAIN__;
    # Renewals (certbot renew, and this script on every boot) answer the HTTP-01
    # challenge here while the public site is enabled; everything else goes to 443.
    location /.well-known/acme-challenge/ {
        root /var/www/certbot;
    }
    location / {
        return 301 https://\$host\$request_uri;
    }
}

server {
    listen 443 ssl http2;
    server_name __EDDI_DOMAIN__;

    ssl_certificate     __CERT_DIR__/fullchain.pem;
    ssl_certificate_key __CERT_DIR__/privkey.pem;
    ssl_protocols       TLSv1.2 TLSv1.3;
    # Hybrid post-quantum key exchange (docs/cryptography.md, TLS key exchange).
    # Off because it needs OpenSSL 3.5 or later: the default ubuntu-2204-lts image
    # installs OpenSSL 3.0.2, where nginx -t rejects the group and HTTPS stays
    # down. On a VM image with OpenSSL 3.5+, uncomment it here and in the
    # Keycloak block below. For TLS 1.3 only (hybrid groups exist only in 1.3),
    # also change ssl_protocols to TLSv1.3.
    # ssl_ecdh_curve      X25519MLKEM768:X25519:secp384r1;
    ssl_prefer_server_ciphers off;
    ssl_session_cache   shared:SSL:10m;
    ssl_session_timeout 1d;

    client_max_body_size 50m;

    # Browsers that have seen this origin once refuse plain http to it for a
    # year. No includeSubDomains: sslip.io names are not ours to bind.
    add_header Strict-Transport-Security "max-age=31536000" always;

    location / {
        proxy_pass         http://127.0.0.1:__EDDI_PORT__;
        proxy_http_version 1.1;
        proxy_set_header   Upgrade \$http_upgrade;
        proxy_set_header   Connection "upgrade";
        proxy_set_header   Host \$host;
        proxy_set_header   X-Real-IP \$remote_addr;
        proxy_set_header   X-Forwarded-For \$proxy_add_x_forwarded_for;
        proxy_set_header   X-Forwarded-Proto https;
        proxy_read_timeout 300;
        proxy_send_timeout 300;
        proxy_buffer_size  128k;
        proxy_buffers      4 256k;
    }
}

server {
    listen 443 ssl http2;
    server_name __KC_DOMAIN__;

    ssl_certificate     __CERT_DIR__/fullchain.pem;
    ssl_certificate_key __CERT_DIR__/privkey.pem;
    ssl_protocols       TLSv1.2 TLSv1.3;
    # See the EDDI block above: needs OpenSSL 3.5+, which ubuntu-2204-lts lacks.
    # ssl_ecdh_curve      X25519MLKEM768:X25519:secp384r1;
    ssl_prefer_server_ciphers off;
    ssl_session_cache   shared:SSL:10m;
    ssl_session_timeout 1d;

    # The realm's OIDC endpoints (/realms/eddi/...) must be public so the Manager
    # SPA can log users in, but the master-realm admin console must NOT be: it is
    # the superuser surface for the whole identity provider. Block it here; reach
    # it over an SSH tunnel to the VM's loopback-bound :8180. 404, not 403,
    # so the console's existence is not even confirmed to a scanner.
    location /admin/ {
        return 404;
    }
    location = /admin {
        return 404;
    }
    # The master realm's endpoints too — its token endpoint is where the bootstrap
    # admin password is tried. Nothing public needs it; this provisioner talks to
    # it over localhost:8180, not through nginx.
    location ^~ /realms/master/ {
        return 404;
    }
    location = /realms/master {
        return 404;
    }

    # Browsers that have seen this origin once refuse plain http to it for a
    # year. No includeSubDomains: sslip.io names are not ours to bind.
    add_header Strict-Transport-Security "max-age=31536000" always;

    # Keycloak trusts the X-Forwarded-* headers (KC_PROXY_HEADERS=xforwarded in
    # the override below), so every one of them is SET here, never passed on:
    # a client-supplied X-Forwarded-Host or -Port would otherwise choose the
    # host and port of the URLs in Keycloak's discovery response, and an
    # appended X-Forwarded-For would let the caller pick the address Keycloak
    # records for it in login events.
    location / {
        proxy_pass         http://127.0.0.1:__KC_PORT__;
        proxy_http_version 1.1;
        proxy_set_header   Host \$host;
        proxy_set_header   X-Real-IP \$remote_addr;
        proxy_set_header   X-Forwarded-For \$remote_addr;
        proxy_set_header   X-Forwarded-Proto https;
        proxy_set_header   X-Forwarded-Host \$host;
        proxy_set_header   X-Forwarded-Port 443;
        # No path prefix here; an empty value makes nginx drop the client's.
        proxy_set_header   X-Forwarded-Prefix "";
        proxy_buffer_size  128k;
        proxy_buffers      4 256k;
    }
}
NGINX_TMPL

  # Substitute placeholders with runtime values
  # A re-run rewrites the site an earlier run enabled: keep the working copy, so a
  # rejected rewrite puts it back instead of taking HTTPS down (below). The new site
  # is rendered BESIDE the enabled file and moved over it only when it goes live, so
  # a run that stops before that (the Keycloak client cannot be rechecked) leaves the
  # enabled file exactly as the earlier run left it, for a reload or a reboot too.
  rm -f /etc/nginx/sites-available/eddi.eddi-prev
  if [[ "\${PUBLIC_SITE_WAS_LIVE}" == "true" && -s /etc/nginx/sites-available/eddi ]]; then
    cp -f /etc/nginx/sites-available/eddi /etc/nginx/sites-available/eddi.eddi-prev
  fi
  sed \\
    -e "s|__EDDI_DOMAIN__|\${EDDI_DOMAIN}|g" \\
    -e "s|__KC_DOMAIN__|\${KC_DOMAIN}|g" \\
    -e "s|__CERT_DIR__|\${CERT_DIR}|g" \\
    -e "s|__EDDI_PORT__|${p_port}|g" \\
    -e "s|__KC_PORT__|\${KC_PORT}|g" \\
    /tmp/nginx-eddi.tmpl > /etc/nginx/sites-available/eddi.eddi-next

  # On a first run the public site (443) is NOT enabled here. It goes live only after the
  # eddi-frontend Keycloak client has lost its loopback redirects and "+" web origin
  # (below): until then nginx keeps serving only the ACME/"being configured" site on
  # :80, so a failure in between never leaves a public login that still accepts
  # http(s)://localhost:* redirects.
  echo "nginx HTTPS site rendered (not yet enabled)."

  EDDI_CONFIG="\${EDDI_DIR}/.eddi-config"
  # The stack install.sh started (with the override of an earlier successful run,
  # if there was one); the Keycloak checks below use the same files.
  mapfile -t COMPOSE_ARGS < <(grep "^COMPOSE_FILES=" "\${EDDI_CONFIG}" | cut -d= -f2- | tr ' ' '\n' | grep -v '^$' | sed 's/^/-f /' )

  # ── Update Keycloak client with HTTPS redirect URIs ───────────────────────────
  # KC_CLIENT_RESTRICTED turns true only when the PUT answered 204; the public nginx
  # site is enabled on that alone.
  KC_CLIENT_RESTRICTED=false
  # Turns true only when the client was READ from Keycloak and still carries a
  # loopback redirect URI or web origin (or "+"): if the update then fails, the
  # client is confirmed unrestricted. An unreachable admin API or an unreadable
  # client confirms nothing.
  KC_CLIENT_SEEN_UNRESTRICTED=false
  echo "Updating Keycloak eddi-frontend client..."
  KC_TOKEN=""
  # install.sh recorded this in .env (adopted from the file above). The
  # password travels on stdin.
  KC_ADMIN_USER=\$(grep -m1 '^KC_BOOTSTRAP_ADMIN_USERNAME=' "\${EDDI_DIR}/.env" | cut -d= -f2- | tr -d "'\"") || KC_ADMIN_USER=""
  KC_ADMIN_PW=\$(grep -m1 '^KC_BOOTSTRAP_ADMIN_PASSWORD=' "\${EDDI_DIR}/.env" | cut -d= -f2- | tr -d "'\"") || KC_ADMIN_PW=""
  # KC_PORT is the port install.sh actually published Keycloak on (it moves off an
  # occupied 8180 and records the choice in .env). The admin password and token go
  # only to a port Docker reports as a running keycloak container's, so a process
  # that grabbed 8180 first is not handed them.
  # Checked on every attempt below: right after compose up the container may not be
  # running yet, and a single early check would skip the update for good.
  # The bearer token travels in a curl config on stdin, not a -H argument: argv is
  # readable by every local user through the process table.
  kc_curl() {
    [[ "\${KC_TOKEN}" =~ ^[A-Za-z0-9._~+/=-]+\$ ]] || return 1
    printf 'header = "Authorization: Bearer %s"\n' "\${KC_TOKEN}" | curl --noproxy 127.0.0.1 -K - "\$@"
  }
  for attempt in \$(seq 1 18); do
    # The password goes only to a port Docker reports as a running keycloak container's,
    # and only this project's: the id comes from the same compose arguments that
    # started the stack, so another project's keycloak on the port does not qualify.
    # shellcheck disable=SC2086
    KC_CID=\$(docker compose --env-file "\${EDDI_DIR}/.env" \${COMPOSE_ARGS[*]} ps -q keycloak 2>/dev/null | head -n1) || KC_CID=""
    KC_OWNED=""
    if [[ "\${KC_CID}" =~ ^[0-9a-f]+\$ ]]; then
      KC_OWNED=\$(docker ps -q --filter "id=\${KC_CID}" --filter "label=com.docker.compose.service=keycloak" \\
        --filter "status=running" 2>/dev/null) || KC_OWNED=""
      # The port is checked on the container's actual binding, which must be KC_PORT on
      # 127.0.0.1 or 0.0.0.0, where the password goes. A publish= filter is not used:
      # what it matches (host or container port) has differed between Docker versions.
      if [[ -n "\${KC_OWNED}" ]]; then
        KC_BINDINGS=\$(docker port "\${KC_CID}" 2>/dev/null) || KC_BINDINGS=""
        grep -Eqx "[0-9]+/tcp -> (127[.]0[.]0[.]1|0[.]0[.]0[.]0):\${KC_PORT}" <<<"\${KC_BINDINGS}" || KC_OWNED=""
      fi
    fi
    if [[ -n "\${KC_OWNED}" ]]; then
      KC_TOKEN=\$(printf '%s' "\${KC_ADMIN_PW}" | curl --noproxy 127.0.0.1 -sf -X POST \\
        "\${KC_BASE}/realms/master/protocol/openid-connect/token" \\
        --data-urlencode "client_id=admin-cli" --data-urlencode "grant_type=password" \\
        --data-urlencode "username=\${KC_ADMIN_USER:-admin}" --data-urlencode "password@-" \\
        2>/dev/null | jq -r '.access_token // empty' 2>/dev/null) || KC_TOKEN=""
    fi
    [[ -n "\${KC_TOKEN:-}" ]] && break
    echo "  Waiting for Keycloak admin API... (\${attempt}/18)"
    sleep 10
  done

  if [[ -n "\${KC_TOKEN:-}" ]]; then
    KC_CLIENT_UUID=\$(kc_curl -sf \\
      "\${KC_BASE}/admin/realms/eddi/clients?clientId=eddi-frontend" \\
      2>/dev/null | jq -r '.[0].id // empty') || KC_CLIENT_UUID=""

    if [[ -n "\${KC_CLIENT_UUID:-}" ]]; then
      # The public origin REPLACES the loopback entries instead of joining them, as
      # the Helm chart does when keycloak.publicOrigin is set: left in, the
      # http(s)://localhost:* redirects and the "+" web origin let any listener on
      # a user's own machine receive an authorization code issued for this
      # internet-facing realm. The eddi-mcp client keeps its loopback redirects
      # (RFC 8252 native clients).
      EXISTING_CLIENT=\$(kc_curl -sf \\
        "\${KC_BASE}/admin/realms/eddi/clients/\${KC_CLIENT_UUID}" 2>/dev/null) || EXISTING_CLIENT=""
      if [[ -n "\${EXISTING_CLIENT}" ]] && echo "\${EXISTING_CLIENT}" | jq -e \\
          '([.redirectUris[]? | select(test("^https?://localhost(:|/|\$)"))]
            + [.webOrigins[]? | select(. == "+" or test("^https?://localhost(:|/|\$)"))]) | length > 0' \\
          >/dev/null 2>&1; then
        KC_CLIENT_SEEN_UNRESTRICTED=true
      fi
      UPDATED_CLIENT=\$(echo "\${EXISTING_CLIENT}" | jq \\
        --arg d "https://\${EDDI_DOMAIN}" \\
        '.redirectUris = ([.redirectUris[] | select(test("^https?://localhost(:|/|\$)") | not)] + [\$d + "/*"] | unique)
         | .webOrigins = ([.webOrigins[] | select(. != "+" and (test("^https?://localhost(:|/|\$)") | not))] + [\$d] | unique)' 2>/dev/null) || UPDATED_CLIENT=""

      if [[ -n "\${UPDATED_CLIENT:-}" ]]; then
        STATUS=\$(kc_curl -sf -o /dev/null -w "%{http_code}" -X PUT \\
          -H "Content-Type: application/json" \\
          "\${KC_BASE}/admin/realms/eddi/clients/\${KC_CLIENT_UUID}" \\
          -d "\${UPDATED_CLIENT}" 2>/dev/null) || true
        # -f makes curl fail on a 4xx/5xx but -w still prints the status; anything that is
        # not a status code (no answer at all) is 000.
        [[ "\${STATUS}" =~ ^[0-9][0-9][0-9]\$ ]] || STATUS="000"
        if [[ "\${STATUS}" == "204" ]]; then
          KC_CLIENT_RESTRICTED=true
          echo "Keycloak client updated with HTTPS origins."
        else
          echo "WARNING: Keycloak client update returned HTTP \${STATUS}"
          # The update may have been applied with its answer lost: read the client back.
          if kc_curl -sf "\${KC_BASE}/admin/realms/eddi/clients/\${KC_CLIENT_UUID}" 2>/dev/null | jq -e \\
              --arg d "https://\${EDDI_DOMAIN}/*" \\
              'any(.redirectUris[]?; . == \$d)
               and ([.redirectUris[]? | select(test("^https?://localhost(:|/|\$)"))]
                    + [.webOrigins[]? | select(. == "+" or test("^https?://localhost(:|/|\$)"))] | length == 0)' \\
              >/dev/null 2>&1; then
            KC_CLIENT_RESTRICTED=true
            echo "Read back the eddi-frontend client: the update was applied."
          fi
        fi
      fi
    fi
  else
    echo "WARNING: Could not reach Keycloak admin API. CORS may need manual update."
  fi

  # Set up certbot auto-renewal
  echo "0 12 * * * root certbot renew --quiet --deploy-hook 'systemctl reload nginx'" \\
    > /etc/cron.d/certbot-renew

  if [[ "\${KC_CLIENT_RESTRICTED}" != "true" ]]; then
    if [[ "\${PUBLIC_SITE_WAS_LIVE}" == "true" && "\${KC_CLIENT_SEEN_UNRESTRICTED}" != "true" ]]; then
      # Not confirmed: the site an earlier run enabled after restricting the client
      # stays exactly as it was, with its issuer, hostname and running stack.
      echo "" >&2
      echo "ERROR: could not recheck the eddi-frontend Keycloak client (admin API unreachable, client" >&2
      echo "       unreadable, or the update failed on a client without loopback entries). The public" >&2
      echo "       HTTPS site an earlier run enabled, after that run had restricted the client, was left" >&2
      echo "       serving as before; nothing else was changed." >&2
      echo "       To retry, fix the cause and re-run the startup script" >&2
      echo "       (sudo google_metadata_script_runner startup)." >&2
      exit 1
    fi
    # First run, or a client read with loopback entries that could not be removed:
    # no public site.
    if [[ -L /etc/nginx/sites-enabled/eddi || -e /etc/nginx/sites-enabled/eddi ]]; then
      rm -f /etc/nginx/sites-enabled/eddi
      # Removing the link does not change the running workers: if nginx cannot load
      # the configuration without the site, it is stopped instead.
      if ! nginx -t || ! systemctl reload nginx; then
        systemctl stop nginx || true
        if systemctl is-active --quiet nginx; then
          echo "ERROR: nginx could not drop the public site and could NOT be stopped: it may still" >&2
          echo "       serve it. Stop it by hand (systemctl stop nginx), then fix it with: nginx -t" >&2
        else
          echo "ERROR: nginx could not load its configuration without the public site, so it was" >&2
          echo "       stopped. Fix it with: nginx -t, then systemctl start nginx" >&2
        fi
      fi
    fi
    echo "" >&2
    echo "ERROR: the eddi-frontend Keycloak client could NOT be restricted to the public origin" >&2
    echo "       (admin API unreachable, or the update was not accepted), so the public HTTPS site" >&2
    echo "       is NOT enabled. The VM is left with: EDDI and Keycloak running on the loopback," >&2
    echo "       nginx serving only the ACME/'being configured' page on :80, nothing on 443." >&2
    echo "       The public issuer and Keycloak hostname were NOT applied either. Reach EDDI over" >&2
    echo "       an SSH tunnel. To retry, fix the cause and re-run the startup script" >&2
    echo "       (sudo google_metadata_script_runner startup)." >&2
    exit 1
  fi

  # Puts the client back as it was before this run (localhost redirects and "+" web
  # origin included) when the public site cannot go live after all.
  kc_restore_client() {
    local st
    st=\$(kc_curl -sf -o /dev/null -w "%{http_code}" -X PUT \\
      -H "Content-Type: application/json" \\
      "\${KC_BASE}/admin/realms/eddi/clients/\${KC_CLIENT_UUID}" \\
      -d "\${EXISTING_CLIENT}" 2>/dev/null) || st="000"
    if [[ "\${st}" == "204" ]]; then
      echo "Restored the eddi-frontend client's previous redirect URIs and web origins." >&2
    else
      echo "ERROR: could not restore the eddi-frontend client (HTTP \${st}); put its previous" >&2
      echo "       http(s)://localhost:* redirect URIs and '+' web origin back by hand." >&2
    fi
  }

  # A reload nginx accepted is not proof that 443 is bound: ask nginx itself for the
  # site over TLS (any HTTP status will do; no answer at all is a failure).
  public_site_answers() {
    local n code
    for n in 1 2 3 4 5; do
      code=\$(curl -s -o /dev/null -w "%{http_code}" --connect-timeout 3 --max-time 5 \\
        --resolve "\${EDDI_DOMAIN}:443:127.0.0.1" "https://\${EDDI_DOMAIN}/" 2>/dev/null) || code="000"
      if [[ "\${code}" =~ ^[1-5][0-9][0-9]\$ ]]; then return 0; fi
      sleep 2
    done
    return 1
  }

  # The reverse: a reload returns before the old workers exit, so a withdrawn site can
  # still answer on 443 for a while. Wait (about 30s at most) until it no longer does.
  public_site_withdrawn() {
    local n code
    for n in \$(seq 1 15); do
      code=\$(curl -s -o /dev/null -w "%{http_code}" --connect-timeout 1 --max-time 2 \
        --resolve "\${EDDI_DOMAIN}:443:127.0.0.1" "https://\${EDDI_DOMAIN}/" 2>/dev/null) || code="000"
      if [[ ! "\${code}" =~ ^[1-5][0-9][0-9]\$ ]]; then return 0; fi
      sleep 2
    done
    return 1
  }

  rm -f /etc/nginx/sites-enabled/eddi-acme
  mv -f /etc/nginx/sites-available/eddi.eddi-next /etc/nginx/sites-available/eddi
  ln -sf /etc/nginx/sites-available/eddi /etc/nginx/sites-enabled/eddi
  if ! { nginx -t && systemctl reload nginx && public_site_answers; }; then
    if [[ -s /etc/nginx/sites-available/eddi.eddi-prev ]]; then
      # Re-run: put the site that served before this run back and keep HTTPS up. The
      # client stays restricted, which is what that site was enabled with.
      cp -f /etc/nginx/sites-available/eddi.eddi-prev /etc/nginx/sites-available/eddi
      if nginx -t && systemctl reload nginx && public_site_answers; then
        echo "ERROR: nginx rejected the re-rendered HTTPS site (or did not serve it); the previous site" >&2
        echo "       was restored and still serves. Fix it with: nginx -t" >&2
        exit 1
      fi
      echo "ERROR: restoring the previous HTTPS site failed too; withdrawing the public site." >&2
    fi
    # Withdraw the public site FIRST: the link goes, so a later nginx restart cannot
    # load the site this run reports as not enabled, and the ACME/"being configured"
    # site returns. Only once nginx no longer serves it does the client get its
    # localhost redirects back (first run only).
    rm -f /etc/nginx/sites-enabled/eddi
    ln -sf /etc/nginx/sites-available/eddi-acme /etc/nginx/sites-enabled/eddi-acme
    if ! { nginx -t && systemctl reload nginx; }; then
      systemctl stop nginx || true
      if systemctl is-active --quiet nginx; then
        echo "ERROR: nginx rejected the HTTPS site, reloading the ACME-only site afterwards FAILED" >&2
        echo "       too, and nginx could NOT be stopped: it may still serve the rejected configuration." >&2
        echo "       The eddi-frontend client was left restricted. Stop nginx by hand, then: nginx -t" >&2
        exit 1
      fi
      echo "ERROR: nginx rejected the HTTPS site, and reloading the ACME-only site afterwards FAILED" >&2
      echo "       too, so nginx was stopped. Fix it with: nginx -t, then systemctl start nginx" >&2
    fi
    if [[ "\${PUBLIC_SITE_WAS_LIVE}" != "true" ]] && ! public_site_withdrawn; then
      echo "ERROR: nginx rejected the HTTPS site, and https://\${EDDI_DOMAIN}/ still answers after it was" >&2
      echo "       withdrawn. The eddi-frontend client was left restricted. Check nginx, then: nginx -t" >&2
      exit 1
    fi
    if [[ "\${PUBLIC_SITE_WAS_LIVE}" != "true" ]]; then
      kc_restore_client
    fi
    echo "ERROR: nginx rejected the HTTPS site; it was NOT enabled. Fix it with: nginx -t" >&2
    exit 1
  fi

  # ── docker-compose override: point Keycloak URLs to HTTPS domains ─────────────
  # Written and applied only now, after the client was restricted and the public
  # site went live: a run that stops earlier leaves the issuer, the Keycloak
  # hostname and the client's localhost redirects as they were.
  cat > "\${EDDI_DIR}/docker-compose.override.yml" <<OVERRIDE_EOF
services:
  eddi:
    environment:
      EDDI_KEYCLOAK_PUBLIC_URL: "https://\${KC_DOMAIN}"
      QUARKUS_OIDC_TOKEN_ISSUER: "https://\${KC_DOMAIN}/realms/eddi"
      QUARKUS_HTTP_CORS_ORIGINS: "https://\${EDDI_DOMAIN},http://localhost:${p_port}"
      # nginx terminates TLS on this VM and proxies to EDDI over plain http, so
      # the request EDDI sees is http and so would be the OAuth resource
      # identifier it advertises for /mcp (the scheme follows the request since
      # 6.6.1; MCP clients bind their token to that identifier). Name the public
      # endpoint outright, which also pins the host - what docs/mcp-server.md
      # asks of every production deployment.
      QUARKUS_OIDC_RESOURCE_METADATA_RESOURCE: "https://\${EDDI_DOMAIN}/mcp"
  keycloak:
    environment:
      KC_HOSTNAME: "https://\${KC_DOMAIN}"
      # docker-compose.auth.yml sets KC_HOSTNAME_BACKCHANNEL_DYNAMIC, which builds
      # the token, jwks and userinfo URLs in Keycloak's discovery document from
      # the request - plain http behind this nginx. Trusting the X-Forwarded-*
      # headers nginx sets makes them https; without it MCP clients (Claude Code)
      # refuse to send credentials to the http token endpoint. Keycloak listens
      # on localhost only, so nothing can reach it without passing nginx.
      KC_PROXY_HEADERS: "xforwarded"
OVERRIDE_EOF

  # Register the override in the eddi CLI config so "eddi restart" uses it too
  if ! grep -q "docker-compose.override.yml" "\${EDDI_CONFIG}" 2>/dev/null; then
    COMPOSE_FILES_CURRENT=\$(grep "^COMPOSE_FILES=" "\${EDDI_CONFIG}" | cut -d= -f2-)
    sed -i "s|^COMPOSE_FILES=.*|COMPOSE_FILES=\${COMPOSE_FILES_CURRENT} \${EDDI_DIR}/docker-compose.override.yml|" "\${EDDI_CONFIG}"
  fi

  # Restart containers to apply the HTTPS override
  echo "Restarting containers with HTTPS config..."
  mapfile -t COMPOSE_ARGS < <(grep "^COMPOSE_FILES=" "\${EDDI_CONFIG}" | cut -d= -f2- | tr ' ' '\n' | grep -v '^$' | sed 's/^/-f /' )
  # shellcheck disable=SC2086
  docker compose --env-file "\${EDDI_DIR}/.env" \${COMPOSE_ARGS[*]} down
  docker compose --env-file "\${EDDI_DIR}/.env" \${COMPOSE_ARGS[*]} up -d

  # Wait for EDDI to be healthy after restart
  echo "Waiting for EDDI to restart..."
  EDDI_READY=false
  for i in \$(seq 1 60); do
    # Through nginx on 443, as a browser reaches it: EDDI ready AND the public site live.
    if curl -sf --connect-timeout 3 --max-time 5 --resolve "\${EDDI_DOMAIN}:443:127.0.0.1" \\
        "https://\${EDDI_DOMAIN}/q/health/ready" &>/dev/null; then
      echo "EDDI is healthy after restart, through the public HTTPS site."
      EDDI_READY=true
      break
    fi
    sleep 5
  done
  if [[ "\${EDDI_READY}" != "true" ]]; then
    # Not a success: no banner. nginx already serves the public site and the client is
    # restricted to it; the stack restarted with the HTTPS override but never got ready.
    echo "" >&2
    echo "ERROR: EDDI did not report ready through the public HTTPS site within 5 minutes of the" >&2
    echo "       restart with the HTTPS config. The public site is enabled and the Keycloak client is" >&2
    echo "       restricted to it. Check: systemctl status nginx, docker compose ps, docker logs of the eddi container," >&2
    echo "       then re-run the startup script (sudo google_metadata_script_runner startup)." >&2
    exit 1
  fi

  echo "nginx configured for HTTPS."
  echo ""
  echo "=== HTTPS Setup Complete ==="
  echo "  EDDI:      https://\${EDDI_DOMAIN}/manage"
  echo "  Keycloak:  https://\${KC_DOMAIN}"
  echo "  API Docs:  https://\${EDDI_DOMAIN}/q/swagger-ui"
  echo "  MCP:       https://\${EDDI_DOMAIN}/mcp"
else
  echo "[6/6] Skipping HTTPS config (not requested or cert failed)."
  # A public site an earlier boot enabled must not stay up while this run reports
  # HTTPS as not enabled - except when HTTPS was requested and only the external IP
  # lookup failed (no domain, so step 4 could not even check the site): a transient
  # metadata failure leaves a configured VM as it was.
  if [[ "${p_setup_https}" == "true" && -z "\${EDDI_DOMAIN}" && -L /etc/nginx/sites-enabled/eddi ]]; then
    echo "WARNING: the external IP lookup failed; the public HTTPS site an earlier run enabled was" >&2
    echo "         left as it was. Re-run the startup script (sudo google_metadata_script_runner startup)." >&2
  elif [[ -L /etc/nginx/sites-enabled/eddi || -e /etc/nginx/sites-enabled/eddi ]]; then
    rm -f /etc/nginx/sites-enabled/eddi
    # Removing the link changes nothing until nginx reloads: if it cannot, stop it
    # rather than report a site disabled that its running workers still serve.
    if nginx -t && systemctl reload nginx; then
      echo "Disabled the public nginx site an earlier run had enabled."
    else
      systemctl stop nginx || true
      if systemctl is-active --quiet nginx; then
        echo "ERROR: the public nginx site an earlier run had enabled could not be dropped and nginx" >&2
        echo "       could NOT be stopped: it may still serve it. Stop it by hand (systemctl stop nginx)." >&2
      else
        echo "WARNING: nginx could not reload without the public site an earlier run had enabled," >&2
        echo "         so it was stopped. Fix it with: nginx -t, then systemctl start nginx" >&2
      fi
    fi
    # Withdrawing the site does not undo what the HTTPS run set up around it.
    echo "NOTE: the eddi-frontend Keycloak client still accepts only the public origin, and the" >&2
    echo "      token issuer and Keycloak hostname (docker-compose.override.yml) still name the public" >&2
    echo "      domain. Browser sign-in over an SSH tunnel will not work until HTTPS is set up again" >&2
    echo "      (re-run with --https) or the client and the override are changed by hand." >&2
  fi
fi

echo "=== Install complete at \$(date) ==="
STARTUP_SCRIPT
}

# ── Create VM ─────────────────────────────────────────────────────────────────

create_vm() {
  step "Creating VM: ${VM_NAME}"

  if gcloud compute instances describe "$VM_NAME" \
      --zone="$ZONE" --project="$GCP_PROJECT" &>/dev/null 2>&1; then
    warn "VM '${VM_NAME}' already exists in zone '${ZONE}'."
    EXTERNAL_IP=$(gcloud compute instances describe "$VM_NAME" \
      --zone="$ZONE" --project="$GCP_PROJECT" \
      --format='value(networkInterfaces[0].accessConfigs[0].natIP)' 2>/dev/null)
    info "Existing VM external IP: ${CYAN}${EXTERNAL_IP}${RESET}"
    return 0
  fi

  local startup_script_file
  startup_script_file=$(mktemp /tmp/eddi-startup-XXXXXX)
  build_startup_script > "$startup_script_file"
  # Owner-only: gcloud reads it as this user, nobody else needs to. It carries no
  # Keycloak credential any more (that is generated on the VM), but it does carry
  # the install flags.
  chmod 600 "$startup_script_file"

  local create_args=(
    compute instances create "$VM_NAME"
    --project="$GCP_PROJECT"
    --zone="$ZONE"
    --machine-type="$MACHINE_TYPE"
    --image-family="$IMAGE_FAMILY"
    --image-project="$IMAGE_PROJECT"
    --boot-disk-size="${DISK_SIZE}GB"
    --boot-disk-type="pd-ssd"
    --tags="$NETWORK_TAG"
    --metadata-from-file="startup-script=${startup_script_file}"
    --no-service-account
    --no-scopes
  )

  if [[ -n "${RESERVED_IP:-}" ]]; then
    create_args+=(--address="$RESERVED_IP")
  fi

  echo -ne "  Provisioning VM (this takes ~30 seconds)... "
  local gcloud_err
  gcloud_err=$(mktemp /tmp/eddi-gcloud-err-XXXXXX)

  if gcloud "${create_args[@]}" >/dev/null 2>"$gcloud_err"; then
    echo -e "${GREEN}✅${RESET}"
  else
    echo ""
    echo -e "  ${RED}❌  gcloud returned an error:${RESET}"
    echo ""
    sed 's/^/    /' "$gcloud_err" >&2
    rm -f "$gcloud_err" "$startup_script_file"
    exit 1
  fi

  rm -f "$gcloud_err" "$startup_script_file"

  EXTERNAL_IP=$(gcloud compute instances describe "$VM_NAME" \
    --zone="$ZONE" --project="$GCP_PROJECT" \
    --format='value(networkInterfaces[0].accessConfigs[0].natIP)' 2>/dev/null)

  info "VM created: ${CYAN}${VM_NAME}${RESET}"
  info "External IP: ${CYAN}${EXTERNAL_IP}${RESET}"
  info "Zone: ${CYAN}${ZONE}${RESET}"
}

# ── Wait for EDDI health ──────────────────────────────────────────────────────

wait_for_eddi() {
  SETUP_STATE="ready"
  if [[ "$NO_WAIT" == "true" ]]; then SETUP_STATE="started"; return 0; fi

  step "Waiting for EDDI to become healthy"

  # With Keycloak, startup takes longer: image pull + KC init + EDDI boot.
  # With HTTPS, EDDI is bound to the VM's loopback and no direct port is open, so
  # readiness is polled through nginx on 443, which only answers once the
  # certificate is issued and nginx is configured: an extra certbot + nginx +
  # restart cycle after EDDI itself is up. Without HTTPS the direct port is polled.
  local max_wait=720
  local elapsed=0
  # Wall-clock, not a sum of sleeps: a probe that takes its full --max-time must
  # not stretch the budget.
  local started=$SECONDS
  local health_url="http://${EXTERNAL_IP}:${EDDI_PORT}/q/health/ready"
  local note="~3-5 min"
  [[ "$WITH_AUTH" == "true" ]] && note="~5-8 min (Keycloak adds startup time)"
  if [[ "$SETUP_HTTPS" == "true" ]]; then
    health_url="https://${EXTERNAL_IP//./-}.sslip.io/q/health/ready"
    max_wait=900
    note="~6-10 min (Keycloak, certificate and nginx setup)"
  fi

  echo "  Polling: ${DIM}${health_url}${RESET}"
  echo "  (VM is booting, installing Docker + pulling images — ${note})"
  if [[ "$SETUP_HTTPS" == "true" ]]; then
    echo "  (EDDI is reachable only over HTTPS here, so this answers after the certificate is issued)"
  fi
  echo ""
  echo -ne "  "

  while [[ $elapsed -lt $max_wait ]]; do
    # Never past the budget: the probe and the sleep are capped to what is left.
    local left=$((max_wait - elapsed))
    local probe=$(( left < 10 ? left : 10 ))
    if curl -sf --connect-timeout 5 --max-time "$probe" "$health_url" &>/dev/null 2>&1; then
      echo ""
      echo ""
      info "EDDI is healthy! (ready in ${elapsed}s)"
      return 0
    fi
    elapsed=$((SECONDS - started))
    left=$((max_wait - elapsed))
    (( left > 0 )) && sleep $(( left < 10 ? left : 10 ))
    elapsed=$((SECONDS - started))
    echo -ne "."
    if (( elapsed % 60 < 10 )); then
      echo -ne "\n  "
    fi
  done

  echo ""
  echo ""
  warn "EDDI didn't respond within ${max_wait}s."
  SETUP_STATE="unready"
  echo ""
  echo "  The VM is still running — EDDI or Keycloak may still be starting."
  echo "  Check the install log:"
  echo ""
  echo "    $(basename "$0") logs ${VM_NAME}"
}

# ── Success banner ─────────────────────────────────────────────────────────────

print_success() {
  local ip_dashes="${EXTERNAL_IP//./-}"
  local eddi_domain="${ip_dashes}.sslip.io"
  local kc_domain="auth.${ip_dashes}.sslip.io"

  echo ""
  case "${SETUP_STATE:-ready}" in
    ready)   echo -e "${GREEN}${BOLD}─── Setup Complete! ──────────────────────────────────────────────${RESET}" ;;
    started) echo -e "${BOLD}─── VM created; it is still installing EDDI ──────────────────────${RESET}" ;;
    *)       echo -e "${YELLOW}${BOLD}─── VM created, but EDDI does not answer yet ─────────────────────${RESET}" ;;
  esac
  echo ""
  echo -e "  ${BOLD}VM Name${RESET}      ${VM_NAME}"
  echo -e "  ${BOLD}External IP${RESET}  ${CYAN}${EXTERNAL_IP}${RESET}"
  echo -e "  ${BOLD}Zone${RESET}         ${ZONE}"
  echo ""

  local ssh_cmd_https="gcloud compute ssh ${VM_NAME} --zone=${ZONE} --project=${GCP_PROJECT}"
  if [[ "$SETUP_HTTPS" == "true" ]]; then
    echo -e "  ${BOLD}${GREEN}HTTPS URLs${RESET} (available once cert setup completes ~2-3 min):"
    echo -e "  ${BOLD}Dashboard${RESET}    ${CYAN}https://${eddi_domain}/manage${RESET}"
    echo -e "  ${BOLD}API Docs${RESET}     ${CYAN}https://${eddi_domain}/q/swagger-ui${RESET}"
    echo -e "  ${BOLD}MCP${RESET}          ${CYAN}https://${eddi_domain}/mcp${RESET}"
    echo -e "  ${BOLD}Keycloak${RESET}     ${CYAN}https://${kc_domain}${RESET}"
    echo ""
    echo -e "  ${DIM}EDDI listens on the VM's loopback only and no direct port is open: nginx on 443${RESET}"
    echo -e "  ${DIM}is the one way in. There is deliberately no plain-http URL.${RESET}"
    echo ""
    echo -e "  ${YELLOW}If the HTTPS URLs do not answer${RESET} (certificate not issued, or the Keycloak client"
    echo -e "  ${DIM}could not be restricted, in which case the VM deliberately keeps 443 closed):${RESET}"
    echo -e "  ${DIM}1. Read the install log:  $(basename "$0") logs ${VM_NAME}   (/var/log/eddi-install.log on the VM)${RESET}"
    echo -e "  ${DIM}2. Certificate:  ${ssh_cmd_https} --command='sudo certbot certificates'${RESET}"
    echo -e "  ${DIM}   (sslip.io must resolve and port 80 must be reachable for the Let's Encrypt challenge)${RESET}"
    echo -e "  ${DIM}3. Re-run the whole setup on the VM once the cause is fixed; the install step${RESET}"
    echo -e "  ${DIM}   detects the running stack and the certificate and Keycloak client steps repeat:${RESET}"
    echo -e "    ${CYAN}${ssh_cmd_https} --command='sudo google_metadata_script_runner startup'${RESET}"
    echo -e "  ${DIM}A browser sign-in through an SSH tunnel does NOT work here: once the HTTPS override${RESET}"
    echo -e "  ${DIM}is applied the Manager redirects to https://${kc_domain} and tokens carry that public${RESET}"
    echo -e "  ${DIM}issuer, which a tunnelled backend rejects. Only unauthenticated endpoints are usable${RESET}"
    echo -e "  ${DIM}over a tunnel, e.g. the health check:${RESET}"
    echo -e "    ${CYAN}${ssh_cmd_https} --command='curl -s http://localhost:${EDDI_PORT}/q/health/ready'${RESET}"
  else
    echo -e "  ${BOLD}Dashboard${RESET}    ${CYAN}http://${EXTERNAL_IP}:${EDDI_PORT}/manage${RESET}"
    echo -e "  ${BOLD}API Docs${RESET}     ${CYAN}http://${EXTERNAL_IP}:${EDDI_PORT}/q/swagger-ui${RESET}"
    echo -e "  ${BOLD}MCP${RESET}          ${CYAN}http://${EXTERNAL_IP}:${EDDI_PORT}/mcp${RESET}"
  fi

  local ssh_cmd="gcloud compute ssh ${VM_NAME} --zone=${ZONE} --project=${GCP_PROJECT}"

  if [[ "$WITH_AUTH" == "true" && "$SETUP_HTTPS" != "true" ]]; then
    # Without HTTPS a browser at another machine cannot log in over the VM's IP,
    # and no hostname override changes that: the realm is sslRequired=external,
    # so Keycloak refuses a plain-http login from a public address, and the
    # Manager's PKCE S256 needs crypto.subtle, which browsers only expose in a
    # secure context (https, or localhost). An SSH tunnel is exactly localhost on
    # both ends, which is what docker-compose.auth.yml's URLs already say.
    echo ""
    echo -e "  ${YELLOW}Browser login needs HTTPS or an SSH tunnel.${RESET} Without --https the"
    echo -e "  ${DIM}Keycloak login is only reachable as localhost. Tunnel both ports, then open${RESET}"
    echo -e "  ${DIM}http://localhost:${EDDI_PORT}/manage on your machine:${RESET}"
    echo -e "    ${CYAN}${ssh_cmd} -- -L ${EDDI_PORT}:localhost:${EDDI_PORT} -L 8180:localhost:8180${RESET}"
    echo -e "  ${DIM}Or re-create with --https for public sslip.io URLs.${RESET}"
  fi

  if [[ "$WITH_AUTH" == "true" ]]; then
    echo ""
    echo -e "  ${BOLD}Keycloak admin console${RESET}  user ${KC_ADMIN_USERNAME}; the password is generated ON the VM"
    echo -e "  ${DIM}(never in instance metadata) once the install runs. Read it with:${RESET}"
    echo -e "    ${CYAN}${ssh_cmd} --command='sudo cat ${KC_ADMIN_FILE}'${RESET}"
    echo -e "  ${DIM}The console is not exposed on the public HTTPS host and Keycloak's port is${RESET}"
    echo -e "  ${DIM}bound to the VM's loopback; reach it over an SSH tunnel (-L 8180:localhost:8180).${RESET}"
    echo ""
    # Not in the startup log: that goes to the serial console and Cloud
    # Logging, readable by anyone with logging.viewer on the project. The
    # installer writes the one-time password to a root-only file instead.
    echo -e "  ${DIM}Login: the one-time password for \`eddi\` is in /root/.eddi/first-login.txt on the VM${RESET}"
    echo -e "  ${DIM}  (sudo cat it over gcloud compute ssh; delete it after the first login). No realm${RESET}"
    echo -e "  ${DIM}  account ships a default password any more.${RESET}"
  fi

  if [[ "$WITH_MONITORING" == "true" ]]; then
    echo ""
    echo -e "  ${BOLD}Monitoring${RESET} (Grafana 3000 / Prometheus 9090) is published on the VM's"
    echo -e "  ${DIM}loopback only — Prometheus has no authentication worth exposing. Reach${RESET}"
    echo -e "  ${DIM}them over an SSH tunnel:${RESET}"
    echo -e "    ${CYAN}${ssh_cmd} -- -L 3000:localhost:3000 -L 9090:localhost:9090${RESET}"
    echo -e "  ${DIM}then open http://localhost:3000 (Grafana: admin / GRAFANA_ADMIN_PASSWORD in${RESET}"
    echo -e "  ${DIM}/root/.eddi/.env on the VM) and http://localhost:9090.${RESET}"
  fi

  echo ""
  echo -e "  ${BOLD}Manage this VM:${RESET}"
  echo "    $(basename "$0") status ${VM_NAME}   — health + agent count"
  echo "    $(basename "$0") logs   ${VM_NAME}   — stream install/EDDI logs"
  echo "    $(basename "$0") ssh    ${VM_NAME}   — interactive SSH session"
  echo "    $(basename "$0") delete ${VM_NAME}   — destroy VM"
  echo ""

  local mcp_url="http://${EXTERNAL_IP}:${EDDI_PORT}/mcp"
  [[ "$SETUP_HTTPS" == "true" ]] && mcp_url="https://${eddi_domain}/mcp"
  echo -e "  ${DIM}MCP config for Claude Desktop / Cursor:${RESET}"
  echo -e "  ${DIM}  \"eddi\": { \"url\": \"${mcp_url}\" }${RESET}"
  echo ""
}

# ── Config summary ─────────────────────────────────────────────────────────────

print_config_summary() {
  local db_label="MongoDB"
  [[ "$WITH_POSTGRES" == "true" ]] && db_label="PostgreSQL"

  local auth_label="Open access (no login)"
  [[ "$WITH_AUTH" == "true" ]] && auth_label="Keycloak OIDC"

  local mon_label="None"
  [[ "$WITH_MONITORING" == "true" ]] && mon_label="Grafana + Prometheus"

  local https_label="No"
  if [[ "$SETUP_HTTPS" == "true" ]]; then
    local ip_dashes="${EXTERNAL_IP//./-}"
    https_label="Yes — sslip.io (cert requested on boot)"
  fi

  step "Configuration"
  echo -e "  VM name:        ${BOLD}${VM_NAME}${RESET}"
  echo -e "  Zone:           ${BOLD}${ZONE}${RESET}"
  echo -e "  Machine type:   ${BOLD}${MACHINE_TYPE}${RESET}"
  echo -e "  Disk:           ${BOLD}${DISK_SIZE} GB SSD${RESET}"
  echo -e "  Image:          ${BOLD}${IMAGE_FAMILY} / ${IMAGE_PROJECT}${RESET}"
  echo -e "  EDDI branch:    ${BOLD}${EDDI_BRANCH}${RESET}"
  echo -e "  EDDI version:   ${BOLD}labsai/eddi:${EDDI_VERSION}${RESET}"
  echo -e "  Database:       ${BOLD}${db_label}${RESET}"
  echo -e "  Auth:           ${BOLD}${auth_label}${RESET}"
  echo -e "  Firewall src:   ${BOLD}${SOURCE_RANGES}${RESET}"
  echo -e "  HTTPS:          ${BOLD}${https_label}${RESET}"
  echo -e "  Monitoring:     ${BOLD}${mon_label}${RESET}"
  echo -e "  Static IP:      ${BOLD}${STATIC_IP}${RESET}"
  echo -e "  Project:        ${BOLD}${GCP_PROJECT}${RESET}"
  echo ""
}

# ── Command: create ───────────────────────────────────────────────────────────

# The git ref install.sh and the compose files are fetched from: --eddi-branch when
# given, else the tag of a pinned --eddi-version, else the newest stable release,
# else main (with a warning). Release tags are immutable in practice and match the
# image `latest` points at; `main` is whatever was merged last.
# The VM's startup script downloads install.sh from EDDI_BRANCH on first boot,
# so a ref that does not exist would surface only as a failed install minutes
# after `create` reported success. Check it here, while the operator is still
# watching: an image tag that was never pushed as a git tag fails fast.
require_eddi_ref_exists() {
  local ref="$1"
  curl -fsSL --max-time 15 -o /dev/null "https://raw.githubusercontent.com/labsai/EDDI/${ref}/install.sh"     || fail "No git ref '${ref}' in labsai/EDDI (install.sh could not be fetched from it). Pass --eddi-branch=<existing tag or branch>, or --eddi-version=latest."
}

resolve_eddi_branch() {
  if [[ -n "$EDDI_BRANCH" ]]; then
    require_eddi_ref_exists "$EDDI_BRANCH"
    return 0
  fi
  if [[ "$EDDI_VERSION" != "latest" ]]; then
    EDDI_BRANCH="$EDDI_VERSION"
    require_eddi_ref_exists "$EDDI_BRANCH"
    return 0
  fi
  local body tag
  body=$(curl -fsSL --max-time 10 -H "Accept: application/vnd.github+json" \
    "https://api.github.com/repos/labsai/EDDI/releases/latest" 2>/dev/null) || body=""
  tag=$(printf '%s\n' "$body" | grep -o '"tag_name"[[:space:]]*:[[:space:]]*"[^"]*"' | head -1 \
    | sed 's/.*"\([^"]*\)"$/\1/') || tag=""
  if [[ "$tag" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    EDDI_BRANCH="$tag"
  else
    # Fail closed, as `eddi update` does: falling back to main would run main's
    # install.sh as root with TLS as the only check, which nobody asked for.
    fail "Could not look up the newest EDDI release (GitHub API unreachable or rate-limited). Nothing was created. Retry, pin a release with --eddi-version=<tag>, or pass --eddi-branch=main to install the unreleased main branch (verified by TLS only)."
  fi
}

cmd_create() {
  resolve_eddi_branch
  require_auth_or_public_ack
  check_prerequisites
  resolve_project
  resolve_source_ranges
  print_config_summary
  maybe_reserve_static_ip
  setup_firewall_rules
  create_vm
  wait_for_eddi
  print_success
  if [[ "$SETUP_STATE" == "unready" ]]; then
    fail "EDDI did not answer from here in time. The VM exists: follow the install with '$(basename "$0") logs ${VM_NAME}' and check it with '$(basename "$0") status ${VM_NAME}'. Do not run create again for it."
  fi
}

# ── Command: delete ───────────────────────────────────────────────────────────

cmd_delete() {
  local name="${1:-$VM_NAME}"
  check_prerequisites
  resolve_project

  step "Deleting VM: ${name}"

  if ! gcloud compute instances describe "$name" \
      --zone="$ZONE" --project="$GCP_PROJECT" &>/dev/null 2>&1; then
    warn "VM '${name}' not found in zone '${ZONE}'. Nothing to delete."
    return 0
  fi

  echo -ne "  Deleting VM '${name}'... "
  gcloud compute instances delete "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT" --quiet >/dev/null 2>&1
  echo -e "${GREEN}✅${RESET}"

  if [[ "$STATIC_IP" == "true" ]]; then
    local address_name="${name}-ip"
    local region="${ZONE%-*}"
    if gcloud compute addresses describe "$address_name" \
        --region="$region" --project="$GCP_PROJECT" &>/dev/null 2>&1; then
      echo -ne "  Releasing static IP '${address_name}'... "
      gcloud compute addresses delete "$address_name" \
        --region="$region" --project="$GCP_PROJECT" --quiet >/dev/null 2>&1
      echo -e "${GREEN}✅${RESET}"
    fi
  fi

  info "VM '${name}' deleted."
  echo ""
  echo -e "  ${DIM}Firewall rules were not deleted (shared across VMs).${RESET}"
  echo -e "  ${DIM}To remove them: gcloud compute firewall-rules delete allow-eddi-* --project=${GCP_PROJECT}${RESET}"
  echo ""
}

# ── Command: update ───────────────────────────────────────────────────────────
#
# SSHes into an existing VM and hot-swaps the EDDI image tag by:
#   1. Pointing the VM's startup script at <tag> (see refresh_startup_script)
#   2. Writing EDDI_VERSION=<tag> into ~/.eddi/.env on the VM
#   3. docker compose pull eddi   (only the EDDI container — DB/KC untouched)
#   4. docker compose up -d --no-deps eddi

# refresh_startup_script <vm> <version>: the startup script runs on EVERY boot and
# reinstalls EDDI with the install.sh, compose files and image tag of the ref it names,
# which used to stay the one the VM was created with. So a reboot undid an update, and an
# install.sh from before MongoDB's root password was generated deletes that password from
# .env, which locks EDDI out of its database. This changes only the two lines that name the
# ref and the tag, in the script the VM has now. Stops before anything was changed when
# the script cannot be read or stored.
refresh_startup_script() {
  local name="$1" version="$2" ref="${EDDI_BRANCH:-$2}" installer dir
  # Every boot runs the install.sh of this ref as root, so it is never guessed, as in
  # resolve_eddi_branch. `6.9` names no release, and a build of main has no ref of its own.
  if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]]; then
    fail "'${version}' is not a full release. Nothing was changed. Name one, for example --eddi-version=6.8.0."
  fi
  if [[ "$version" =~ -b[0-9]+$ && -z "${EDDI_BRANCH:-}" ]]; then
    fail "${version} is a build of main. Nothing was changed. With it, every boot of this VM would install the files of main as root,\n     verified by TLS only. If you want that, add --eddi-branch=main."
  fi
  installer=$(curl -fsSL --max-time 30 "https://raw.githubusercontent.com/labsai/EDDI/${ref}/install.sh") \
    || fail "Could not fetch install.sh of '${ref}' from GitHub. Nothing was changed."
  if [[ "$installer" != *MONGO_INITDB_ROOT_PASSWORD* ]] \
      && gcloud compute ssh "$name" --zone="$ZONE" --project="$GCP_PROJECT" \
        -- "sudo grep -Eq '^[[:space:]]*(export[[:space:]]+)?MONGO_INITDB_ROOT_PASSWORD[[:space:]]*[=:][[:space:]]*[^[:space:]]' /root/.eddi/.env" </dev/null; then
    fail "The installer of ${version} deletes MongoDB's root password from .env, and this VM has one: EDDI could not open its\n     database after the next reboot. Nothing was changed. Choose a newer release."
  fi
  dir=$(mktemp -d /tmp/eddi-startup-XXXXXX)
  if ! gcloud compute ssh "$name" --zone="$ZONE" --project="$GCP_PROJECT" \
      -- "curl -fsS -H 'Metadata-Flavor: Google' http://metadata.google.internal/computeMetadata/v1/instance/attributes/startup-script" \
      </dev/null > "$dir/current" || ! grep -q '^export EDDI_BRANCH="' "$dir/current"; then
    rm -rf "$dir"
    fail "Could not read the startup script of '${name}', or it is not the one this tool wrote. Nothing was changed.\n     It runs on every boot. Check which install.sh it runs before you update EDDI on this VM."
  fi
  sed -e "s|^export EDDI_BRANCH=\".*\"\$|export EDDI_BRANCH=\"${ref}\"|" \
      -e "s|^export EDDI_VERSION=\".*\"\$|export EDDI_VERSION=\"${version}\"|" "$dir/current" > "$dir/new"
  if ! cmp -s "$dir/current" "$dir/new"; then
    if ! gcloud compute instances add-metadata "$name" --zone="$ZONE" --project="$GCP_PROJECT" \
        --metadata-from-file="startup-script=$dir/new" >/dev/null; then
      rm -rf "$dir"
      fail "Could not store the new startup script of '${name}'. Nothing was changed on the VM."
    fi
    info "Startup script: every boot now installs ${version} (files from ${ref})"
  fi
  rm -rf "$dir"
}

cmd_update() {
  local name="${1:-$VM_NAME}"
  check_prerequisites
  resolve_project

  if [[ "$EDDI_VERSION" == "$DEFAULT_EDDI_VERSION" ]]; then
    fail "No version specified.\n     Usage: $(basename "$0") update ${name} --eddi-version=<tag>\n     Example: $(basename "$0") update ${name} --eddi-version=6.0.0-RC2\n     Use 'latest' to switch back to the rolling latest image."
  fi

  step "Updating EDDI on: ${name}"

  local vm_status
  vm_status=$(gcloud compute instances describe "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT" \
    --format='value(status)' 2>/dev/null) || {
    fail "VM '${name}' not found in zone '${ZONE}'."
  }
  if [[ "$vm_status" != "RUNNING" ]]; then
    fail "VM '${name}' is not running (status: ${vm_status}).\n     Start it: gcloud compute instances start ${name} --zone=${ZONE}"
  fi

  local external_ip
  external_ip=$(gcloud compute instances describe "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT" \
    --format='value(networkInterfaces[0].accessConfigs[0].natIP)' 2>/dev/null)

  info "Target image: ${CYAN}labsai/eddi:${EDDI_VERSION}${RESET}"
  info "VM:           ${CYAN}${name}${RESET} (${external_ip})"
  echo ""

  local version="${EDDI_VERSION}"

  refresh_startup_script "$name" "$version"

  # Run update script remotely via SSH.
  # Variables prefixed \$ are evaluated on the VM; ${version} is expanded locally.
  gcloud compute ssh "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT" \
    -- "sudo bash -s" << REMOTE_SCRIPT
set -euo pipefail
EDDI_DIR=/root/.eddi
ENV_FILE="\${EDDI_DIR}/.env"
CONFIG_FILE="\${EDDI_DIR}/.eddi-config"

if [[ ! -f "\${ENV_FILE}" ]]; then
  echo "ERROR: \${ENV_FILE} not found — is EDDI installed on this VM?"
  exit 1
fi

echo "Setting EDDI_VERSION=${version} in \${ENV_FILE} ..."
if grep -q '^EDDI_VERSION=' "\${ENV_FILE}" 2>/dev/null; then
  sed -i "s|^EDDI_VERSION=.*|EDDI_VERSION=${version}|" "\${ENV_FILE}"
else
  echo "EDDI_VERSION=${version}" >> "\${ENV_FILE}"
fi

COMPOSE_FILES_STR=\$(grep '^COMPOSE_FILES=' "\${CONFIG_FILE}" 2>/dev/null | cut -d= -f2-) \
  || COMPOSE_FILES_STR="\${EDDI_DIR}/docker-compose.yml"
read -ra CF_ARRAY <<< "\${COMPOSE_FILES_STR}"

COMPOSE_ARGS=(--env-file "\${ENV_FILE}")
for f in "\${CF_ARRAY[@]}"; do
  [[ -n "\${f}" ]] && COMPOSE_ARGS+=(-f "\${f}")
done

echo "Pulling labsai/eddi:${version} ..."
docker compose "\${COMPOSE_ARGS[@]}" pull eddi

echo "Restarting EDDI container ..."
docker compose "\${COMPOSE_ARGS[@]}" up -d --no-deps eddi

echo "Remote update complete."
REMOTE_SCRIPT

  echo ""
  info "Image pulled and EDDI restarted."
  echo "  The compose files and the 'eddi' command on the VM follow at its next reboot:"
  echo "    gcloud compute ssh ${name} --zone=${ZONE} --project=${GCP_PROJECT} -- sudo reboot"

  if [[ "$NO_WAIT" == "true" ]]; then
    return 0
  fi

  echo ""
  echo "  Waiting for EDDI to become healthy..."
  # A VM created with --https has no direct port open, so try the HTTPS front
  # door as well as the direct one.
  local health_url="http://${external_ip}:${EDDI_PORT}/q/health/ready"
  local https_base="https://${external_ip//./-}.sslip.io"
  local elapsed=0
  local started=$SECONDS
  echo -ne "  "
  while [[ $elapsed -lt 120 ]]; do
    local base=""
    # Each probe and the sleep are capped to the time left of the 120 s budget.
    local probe=$(( 120 - elapsed < 10 ? 120 - elapsed : 10 ))
    if curl -sf --connect-timeout 5 --max-time "$probe" "$health_url" &>/dev/null 2>&1; then
      base="http://${external_ip}:${EDDI_PORT}"
    elif probe=$(( 120 - (SECONDS - started) )); (( probe > 0 )) \
        && curl -sf --connect-timeout 5 --max-time "$(( probe < 10 ? probe : 10 ))" "${https_base}/q/health/ready" &>/dev/null 2>&1; then
      base="$https_base"
    fi
    if [[ -n "$base" ]]; then
      echo ""
      echo ""
      info "EDDI is healthy! (${elapsed}s)"
      echo ""
      echo -e "  ${BOLD}Dashboard${RESET}  →  ${CYAN}${base}/manage${RESET}"
      echo ""
      return 0
    fi
    elapsed=$((SECONDS - started))
    (( elapsed < 120 )) && sleep $(( 120 - elapsed < 5 ? 120 - elapsed : 5 ))
    elapsed=$((SECONDS - started))
    echo -ne "."
  done
  echo ""
  warn "EDDI didn't respond within 120s."
  echo "  Check logs: $(basename "$0") logs ${name}"
}

# ── Command: list ─────────────────────────────────────────────────────────────

cmd_list() {
  check_prerequisites
  resolve_project

  step "EDDI VMs in project: ${GCP_PROJECT}"

  gcloud compute instances list \
    --project="$GCP_PROJECT" \
    --filter="tags.items=${NETWORK_TAG}" \
    --format="table(name,zone.basename(),machineType.basename(),status,networkInterfaces[0].accessConfigs[0].natIP:label=EXTERNAL_IP)"

  echo ""
}

# ── Command: ssh ──────────────────────────────────────────────────────────────

cmd_ssh() {
  local name="${1:-$VM_NAME}"
  check_prerequisites
  resolve_project

  echo -e "\n  ${BOLD}Connecting to ${name}...${RESET}\n"
  exec gcloud compute ssh "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT"
}

# ── Command: status ───────────────────────────────────────────────────────────

cmd_status() {
  local name="${1:-$VM_NAME}"
  check_prerequisites
  resolve_project

  step "Status: ${name}"

  local vm_status external_ip
  vm_status=$(gcloud compute instances describe "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT" \
    --format='value(status)' 2>/dev/null) || {
    fail "VM '${name}' not found in zone '${ZONE}'."
  }
  external_ip=$(gcloud compute instances describe "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT" \
    --format='value(networkInterfaces[0].accessConfigs[0].natIP)' 2>/dev/null)

  echo -e "  VM state:    ${BOLD}${vm_status}${RESET}"
  echo -e "  External IP: ${CYAN}${external_ip}${RESET}"
  echo ""

  if [[ "$vm_status" != "RUNNING" ]]; then
    warn "VM is not running. Start it with:"
    echo "    gcloud compute instances start ${name} --zone=${ZONE} --project=${GCP_PROJECT}"
    return 0
  fi

  # A VM created with --https has no direct port open (EDDI is bound to its
  # loopback), so "not ready" over http says nothing about it: check both, and
  # list only the links that answer.
  local ip_dashes="${external_ip//./-}"
  local https_health="https://${ip_dashes}.sslip.io/q/health/ready"
  local health_url="http://${external_ip}:${EDDI_PORT}/q/health/ready"
  local https_ok="false" http_ok="false"
  curl -sf --connect-timeout 5 --max-time 10 "$https_health" &>/dev/null 2>&1 && https_ok="true"
  curl -sf --connect-timeout 5 --max-time 10 "$health_url" &>/dev/null 2>&1 && http_ok="true"

  echo -ne "  EDDI health (HTTPS): "
  if [[ "$https_ok" == "true" ]]; then
    echo -e "${GREEN}✅ ready${RESET}"
  else
    echo -e "${DIM}not configured / cert pending${RESET}"
  fi
  echo -ne "  EDDI health (direct HTTP): "
  if [[ "$http_ok" == "true" ]]; then
    echo -e "${GREEN}✅ ready${RESET}"
    echo ""
    echo -ne "  Deployed agents: "
    local agent_count
    agent_count=$(curl -sf --connect-timeout 5 --max-time 10 \
      "http://${external_ip}:${EDDI_PORT}/administration/production/deploymentstatus" \
      2>/dev/null | grep -o '"agentId"' | wc -l | tr -d ' ') || agent_count="0"
    echo -e "${BOLD}${agent_count}${RESET}"
  elif [[ "$https_ok" == "true" ]]; then
    echo -e "${DIM}closed (expected with --https: EDDI is only reachable through nginx)${RESET}"
  else
    echo -e "${RED}❌ not ready${RESET}"
    echo "    $(basename "$0") logs ${name}  ← check install progress"
  fi

  echo ""
  echo -e "  ${BOLD}Links:${RESET}"
  if [[ "$http_ok" == "true" ]]; then
    echo -e "  HTTP   →  ${CYAN}http://${external_ip}:${EDDI_PORT}/manage${RESET}"
    echo -e "  MCP    →  ${CYAN}http://${external_ip}:${EDDI_PORT}/mcp${RESET}"
  fi
  if [[ "$https_ok" == "true" || "$http_ok" != "true" ]]; then
    echo -e "  HTTPS  →  ${CYAN}https://${ip_dashes}.sslip.io/manage${RESET}  ${DIM}(if cert obtained)${RESET}"
    echo -e "  KC     →  ${CYAN}https://auth.${ip_dashes}.sslip.io${RESET}  ${DIM}(if cert obtained)${RESET}"
    echo -e "  MCP    →  ${CYAN}https://${ip_dashes}.sslip.io/mcp${RESET}  ${DIM}(if cert obtained)${RESET}"
  fi
  echo ""
}

# ── Command: logs ─────────────────────────────────────────────────────────────

cmd_logs() {
  local name="${1:-$VM_NAME}"
  check_prerequisites
  resolve_project

  echo ""
  echo -e "  ${BOLD}Streaming install log from '${name}'...${RESET}"
  echo -e "  ${DIM}(Ctrl-C to stop)${RESET}"
  echo ""

  gcloud compute ssh "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT" \
    --command="sudo tail -f /var/log/eddi-install.log 2>/dev/null \
      || sudo journalctl -u google-startup-scripts -f 2>/dev/null \
      || echo 'Log not yet available — VM may still be booting'"
}

# ── Command: ip ───────────────────────────────────────────────────────────────

cmd_ip() {
  local name="${1:-$VM_NAME}"
  check_prerequisites
  resolve_project

  gcloud compute instances describe "$name" \
    --zone="$ZONE" --project="$GCP_PROJECT" \
    --format='value(networkInterfaces[0].accessConfigs[0].natIP)' 2>/dev/null \
    || fail "VM '${name}' not found."
}

# ── Argument parsing ──────────────────────────────────────────────────────────

VM_NAME="$DEFAULT_VM_NAME"
MACHINE_TYPE="$DEFAULT_MACHINE_TYPE"
ZONE="$DEFAULT_ZONE"
DISK_SIZE="$DEFAULT_DISK_SIZE"
IMAGE_FAMILY="$DEFAULT_IMAGE_FAMILY"
IMAGE_PROJECT="$DEFAULT_IMAGE_PROJECT"
EDDI_PORT="$DEFAULT_EDDI_PORT"
EDDI_HTTPS_PORT="$DEFAULT_EDDI_HTTPS_PORT"
EDDI_BRANCH="$DEFAULT_EDDI_BRANCH"
EDDI_VERSION="$DEFAULT_EDDI_VERSION"
GCP_PROJECT=""
WITH_AUTH="false"
WITH_MONITORING="false"
WITH_POSTGRES="false"
SETUP_HTTPS="false"
LETSENCRYPT_EMAIL="admin@example.com"
STATIC_IP="false"
NO_WAIT="false"
EXTERNAL_IP=""
RESERVED_IP=""
# Firewall exposure. By default every ingress rule is scoped to the IP running
# this script (detected at create time), NOT to 0.0.0.0/0 — GCP's own default
# when --source-ranges is omitted, which is how the VM used to be world-open.
# --source-ranges=<CIDR[,CIDR]> overrides the detected IP; --i-understand-public
# opens the rules to the whole internet and is also the explicit acknowledgement
# required to create an open-access (no-auth) VM at all.
SOURCE_RANGES=""
SOURCE_RANGES_EXPLICIT=""
I_UNDERSTAND_PUBLIC="false"
# Keycloak master-realm superuser, --with-auth only (was the hardcoded
# admin/admin from docker-compose.auth.yml). The password is generated on the VM
# by the startup script into this root-only file — see build_startup_script.
KC_ADMIN_USERNAME="admin"
KC_ADMIN_FILE="/root/.eddi-keycloak-admin"

COMMAND="${1:-help}"
shift || true

POSITIONAL=()

for arg in "$@"; do
  case "$arg" in
    --name=*)               VM_NAME="${arg#*=}" ;;
    --zone=*)               ZONE="${arg#*=}" ;;
    --machine-type=*)       MACHINE_TYPE="${arg#*=}" ;;
    --disk-size=*)          DISK_SIZE="${arg#*=}" ;;
    --project=*)            GCP_PROJECT="${arg#*=}" ;;
    --eddi-branch=*)        EDDI_BRANCH="${arg#*=}" ;;
    --eddi-version=*)       EDDI_VERSION="${arg#*=}" ;;
    --vault-key=*)          echo "ERROR: --vault-key is no longer supported: it would be uploaded as instance metadata and logged. The VM generates its own key (in /root/.eddi/.env on the VM)." >&2; exit 1 ;;
    --letsencrypt-email=*)  LETSENCRYPT_EMAIL="${arg#*=}" ;;
    --with-auth)            WITH_AUTH="true" ;;
    --with-monitoring)      WITH_MONITORING="true" ;;
    --with-postgres)        WITH_POSTGRES="true" ;;
    --open-access)          WITH_AUTH="false" ;;
    --source-ranges=*)      SOURCE_RANGES_EXPLICIT="${arg#*=}" ;;
    --i-understand-public)  I_UNDERSTAND_PUBLIC="true" ;;
    --https)                SETUP_HTTPS="true"; WITH_AUTH="true" ;;
    --no-https)             SETUP_HTTPS="false" ;;
    --static-ip)            STATIC_IP="true" ;;
    --no-wait)              NO_WAIT="true" ;;
    --help|-h)              usage ;;
    --*)
      fail "Unknown option: ${arg}\n     Run: $(basename "$0") --help" ;;
    *)
      POSITIONAL+=("$arg") ;;
  esac
done

# --https binds EDDI to loopback, opens no direct port and enables nginx on 443
# only after the Keycloak client is restricted, so it needs Keycloak. Flags are
# applied in order, and a later --open-access turned auth off again and left a
# VM that nothing could reach.
if [[ "$SETUP_HTTPS" == "true" && "$WITH_AUTH" != "true" ]]; then
  fail "--https cannot be combined with --open-access: HTTPS is served only once Keycloak protects EDDI.\n     Drop --open-access, or drop --https."
fi

# ── Validate what is spliced into the VM's root scripts ───────────────────────
#
# --eddi-version lands in the startup script and in the `update` script that runs
# under `sudo bash -s` (inside double quotes and a sed expression), and
# --eddi-branch in the startup script's URLs. An unchecked value is code
# execution as root on the VM, so both are held to what install.sh accepts
# (valid_git_ref, and its EDDI_VERSION pattern).
valid_git_ref() {
  local ref="$1"
  [[ "$ref" =~ ^[a-zA-Z0-9._/-]+$ ]] || return 1
  case "$ref" in
    *..*|*//*|/*|*/|.*|*/.*|-*|*.|*.lock) return 1 ;;
  esac
  return 0
}
if [[ ! "$EDDI_VERSION" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]*$ ]]; then
  fail "Invalid --eddi-version: ${EDDI_VERSION}\n     Expected an image tag such as 6.5.0 or latest."
fi
if [[ -n "$EDDI_BRANCH" ]] && ! valid_git_ref "$EDDI_BRANCH"; then
  fail "Invalid --eddi-branch: ${EDDI_BRANCH}\n     Expected a git tag or branch name of labsai/EDDI."
fi

# ── Dispatch ──────────────────────────────────────────────────────────────────

case "$COMMAND" in
  create)         cmd_create ;;
  update)         cmd_update "${POSITIONAL[0]:-}" ;;
  delete|destroy|rm) cmd_delete "${POSITIONAL[0]:-}" ;;
  list|ls)        cmd_list ;;
  ssh|connect)    cmd_ssh "${POSITIONAL[0]:-}" ;;
  status|health)  cmd_status "${POSITIONAL[0]:-}" ;;
  logs|log)       cmd_logs "${POSITIONAL[0]:-}" ;;
  ip)             cmd_ip "${POSITIONAL[0]:-}" ;;
  help|--help|-h) usage ;;
  *)
    echo -e "${RED}Unknown command: ${COMMAND}${RESET}" >&2
    usage
    ;;
esac
