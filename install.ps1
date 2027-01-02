<#
.SYNOPSIS
    E.D.D.I -- One-Command Install & Onboarding Wizard

.DESCRIPTION
    Installs and configures E.D.D.I (Enhanced Dialog Driven Interface),
    a multi-agent orchestration middleware. Downloads Docker Compose files,
    configures database, authentication, monitoring, and starts the platform.

.PARAMETER Defaults
    Accept all defaults without prompting (non-interactive mode).

.PARAMETER Database
    Database engine: 'mongodb' (default) or 'postgres'.

.PARAMETER VaultKey
    Custom vault master key for encrypting API keys (min 16 characters). A command
    line can end up in logs and the process list: the EDDI_VAULT_KEY environment
    variable does the same for a new installation without that.

.PARAMETER WithAuth
    Include Keycloak authentication (multi-user OIDC).

.PARAMETER WithMonitoring
    Include Grafana + Prometheus monitoring stack.

.PARAMETER DemoUsers
    With -WithAuth: also give the realm's unprivileged `viewer` and `user`
    accounts a one-time password. The administrator `eddi` always gets one.

.PARAMETER Full
    Enable all options: PostgreSQL, Keycloak, Monitoring.

.PARAMETER Local
    Use locally built Docker image instead of pulling from Docker Hub, with the
    compose and support files beside this script. Set EDDI_LOCAL_FILES=true to use
    those files with a published image (an offline install, for example); without
    either, the released files are downloaded and checked.

.PARAMETER EddiPort
    HTTP port for EDDI (default: 7070, or EDDI_PORT env var).

.PARAMETER EddiHttpsPort
    HTTPS port for EDDI (default: 7443, or EDDI_HTTPS_PORT env var).

.PARAMETER MongoPort
    Host port the MongoDB container publishes (default: 27017, or MONGO_PORT env
    var). Only used with -Database mongodb. Left unset, the installer moves off
    27017 automatically when another process holds it. Set explicitly, the port
    is never moved -- a busy one stops the install instead.

.NOTES
    The optional overlays publish host ports too, and each is resolved the same
    way: left at its default it is kept when free and moved to the next free
    port when something holds it. Pinned through the environment variable below
    it is never moved -- if it is busy the install stops and says so, rather
    than starting somewhere you did not ask for.

    The Keycloak bootstrap admin (KC_BOOTSTRAP_ADMIN_PASSWORD) and the Grafana admin
    (GRAFANA_ADMIN_USER / GRAFANA_ADMIN_PASSWORD) passwords are generated and kept
    in .env across re-runs; export either to choose your own. Without them the
    compose overlays fall back to a loopback-only admin/admin dev default. The
    MongoDB root password (MONGO_INITDB_ROOT_PASSWORD) is generated and kept the
    same way.

      -WithAuth        KEYCLOAK_PORT    (8180)
      -WithMonitoring  GRAFANA_PORT     (3000)
                       PROMETHEUS_PORT  (9090)
                       JAEGER_PORT      (16686)
                       OTLP_GRPC_PORT   (4317)
                       OTLP_HTTP_PORT   (4318)

.PARAMETER EddiDir
    Installation directory (default: ~/.eddi, or EDDI_DIR env var).

.PARAMETER DryRun
    Print the EDDI image tag and the git ref the compose files would be
    downloaded from, then exit without downloading, writing or starting
    anything. The image tag comes from the EDDI_VERSION env var (default:
    latest); the ref from EDDI_BRANCH when set, otherwise the EDDI_VERSION
    release tag, and for latest the newest release (falling back to main,
    with a warning, when the GitHub API cannot be reached).

.PARAMETER RepairPermissions
    Only make sure that nobody else can change the install folder (-EddiDir),
    then exit. No setting is changed, and EDDI may be stopped or running.

.EXAMPLE
    .\install.ps1
    Interactive wizard with all prompts.

.EXAMPLE
    .\install.ps1 -Defaults
    Install with all default settings, no prompts.

.EXAMPLE
    .\install.ps1 -Database postgres -WithAuth
    Install with PostgreSQL and Keycloak authentication.

.EXAMPLE
    Invoke-WebRequest -UseBasicParsing -Uri "https://raw.githubusercontent.com/labsai/EDDI/main/install.ps1" -OutFile "install.ps1"
    Unblock-File .\install.ps1
    .\install.ps1
    Remote install: download, unblock, run.

.LINK
    https://eddi.technology
#>

[CmdletBinding(SupportsShouldProcess)]
param(
    [switch]$Defaults,
    [string]$Database = "",
    [string]$VaultKey = "",
    [switch]$WithAuth,
    [switch]$WithMonitoring,
    [switch]$DemoUsers,
    [switch]$Full,
    [switch]$Local,
    [switch]$Help,
    [string]$EddiPort = $env:EDDI_PORT,
    [string]$EddiHttpsPort = $env:EDDI_HTTPS_PORT,
    [string]$MongoPort = $env:MONGO_PORT,
    [string]$EddiDir = $env:EDDI_DIR,
    [switch]$DryRun,
    [switch]$RepairPermissions
)

$ErrorActionPreference = "Stop"
$InformationPreference = "Continue"

# Show help and exit if -Help flag is passed
if ($Help) {
    Get-Help $MyInvocation.MyCommand.Path -Detailed
    exit 0
}

# Detect non-interactive host (CI runners, scheduled tasks, services) -- disable prompts
if (-not [Environment]::UserInteractive -or $Host.Name -eq 'Default Host') {
    $Defaults = $true
}

# Ensure TLS 1.2 for GitHub downloads (older PS versions default to TLS 1.0)
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
# Suppress Invoke-WebRequest progress bar (drastically speeds up downloads)
$ProgressPreference = 'SilentlyContinue'

# Validate -Database if provided (replaces [ValidateSet] which breaks iwr|iex)
if ($Database -and $Database -notin @("mongodb", "postgres")) {
    throw "Invalid -Database value '$Database'. Must be 'mongodb' or 'postgres'."
}
# -notin is not case-sensitive, and the value is written to EDDI_DATASTORE_TYPE, which
# EDDI reads as exactly "postgres" (any other spelling selected MongoDB in older releases)
$Database = $Database.ToLowerInvariant()

# Host ports for the components the overlays publish. The *Requested values are
# what the caller pinned (empty = "resolve it for me"); the plain ones carry the
# default until Step-Ports resolves them, so the summary and the closing banner
# always have something to print.
$MongoPortRequested = $MongoPort
$KeycloakPortRequested = $env:KEYCLOAK_PORT
$GrafanaPortRequested = $env:GRAFANA_PORT
$PrometheusPortRequested = $env:PROMETHEUS_PORT
$JaegerPortRequested = $env:JAEGER_PORT
$OtlpGrpcPortRequested = $env:OTLP_GRPC_PORT
$OtlpHttpPortRequested = $env:OTLP_HTTP_PORT

# Each requested value is validated by Resolve-PublishedPort when the component
# that publishes it is resolved -- not here. Validating the whole set up front
# meant a stale GRAFANA_PORT=abc in the environment aborted a plain install that
# never starts Grafana, and -Full rejected a bad -MongoPort before switching the
# database to PostgreSQL. The Bash installer has always validated lazily; this
# keeps the two symmetrical.
$KeycloakPort = if ($KeycloakPortRequested) { $KeycloakPortRequested } else { "8180" }
$GrafanaPort = if ($GrafanaPortRequested) { $GrafanaPortRequested } else { "3000" }
$PrometheusPort = if ($PrometheusPortRequested) { $PrometheusPortRequested } else { "9090" }
$JaegerPort = if ($JaegerPortRequested) { $JaegerPortRequested } else { "16686" }
$OtlpGrpcPort = if ($OtlpGrpcPortRequested) { $OtlpGrpcPortRequested } else { "4317" }
$OtlpHttpPort = if ($OtlpHttpPortRequested) { $OtlpHttpPortRequested } else { "4318" }

# -- Configuration ------------------------------------------
if (-not $EddiPort) { $EddiPort = "7070" }
if (-not $EddiHttpsPort) { $EddiHttpsPort = "7443" }
if (-not $EddiDir) { $EddiDir = Join-Path -Path $HOME -ChildPath ".eddi" }
$EddiDir = $EddiDir.TrimEnd('\', '/')
# The image tag docker-compose.yml pulls (labsai/eddi:${EDDI_VERSION:-latest}).
$EddiVersion = if ($env:EDDI_VERSION) { $env:EDDI_VERSION } else { "latest" }
if ($EddiVersion -notmatch '^[A-Za-z0-9_][A-Za-z0-9_.-]*\z') {
    throw "Invalid EDDI_VERSION: '$EddiVersion' (expected an image tag such as 6.5.0 or latest)."
}

# A git ref that is safe to splice into the raw.githubusercontent.com download URL.
# The character class alone does NOT stop path traversal: '.' and '/' are in it, so
# EDDI_BRANCH=../../someone/else/main passed, and the HTTP client resolves the dot
# segments -- the "compose files" then came from another repository. git forbids
# '..', '//', a leading or trailing '/', a component starting with '.', a trailing
# '.' and a '.lock' suffix in ref names, so refusing them costs no real ref.
function Test-GitRef([string]$Ref) {
    # \z, not $: in .NET '$' also matches before a trailing newline.
    if ($Ref -notmatch '^[a-zA-Z0-9._/-]+\z') { return $false }
    if ($Ref -match '\.\.|//|^/|/$|^\.|/\.|^-|\.$|\.lock$') { return $false }
    return $true
}

# The newest stable EDDI release tag from the GitHub releases API ('/latest' skips
# drafts and pre-releases -- what the 'latest' image tracks), or $null when the API
# is unreachable, rate-limited, or answers anything but MAJOR.MINOR.PATCH.
function Get-LatestReleaseTag {
    try {
        $release = Invoke-RestMethod -Uri "https://api.github.com/repos/labsai/EDDI/releases/latest" `
            -Headers @{ Accept = "application/vnd.github+json" } -TimeoutSec 10 -UseBasicParsing -ErrorAction Stop
        if ($release.tag_name -match '^\d+\.\d+\.\d+\z') { return [string]$release.tag_name }
    }
    catch { Write-Verbose $_.Exception.Message }
    return $null
}

# Which git ref the compose/support files come from, and why (kept in .eddi-config
# as EDDI_BRANCH_SOURCE so 'eddi update' knows whether to look again):
#   explicit        EDDI_BRANCH was set -- always wins
#   version         a pinned EDDI_VERSION -- its release tag (not v-prefixed)
#   latest-release  EDDI_VERSION=latest -- the newest release's tag, so the files
#                   match the image 'latest' points at
#   fallback-main   that lookup failed -- main, which can be newer than the image
if ($env:EDDI_BRANCH) {
    $EddiBranch = $env:EDDI_BRANCH
    $EddiBranchSource = "explicit"
}
elseif ($RepairPermissions) {
    # Downloads nothing, so there is nothing to look up.
    $EddiBranch = "main"
    $EddiBranchSource = "unused"
}
elseif ($EddiVersion -ne "latest") {
    $EddiBranch = $EddiVersion
    $EddiBranchSource = "version"
}
else {
    $EddiBranch = Get-LatestReleaseTag
    $EddiBranchSource = "latest-release"
    if (-not $EddiBranch) {
        $EddiBranch = "main"
        $EddiBranchSource = "fallback-main"
        Write-Warning ("Could not look up the newest EDDI release (GitHub API unreachable or rate-limited). " +
            "The compose files will come from 'main', which can be newer than the 'latest' image. " +
            "Set EDDI_BRANCH=<release tag> or EDDI_VERSION=<tag> to match them exactly.")
    }
}
if (-not (Test-GitRef $EddiBranch)) {
    throw "Invalid EDDI_BRANCH: '$EddiBranch'. A git ref of letters, digits, '.', '_', '-' and '/', without '..', '//' or a leading/trailing '/'."
}
$ComposeBaseUrl = "https://raw.githubusercontent.com/labsai/EDDI/$EddiBranch"

if ($DryRun) {
    Write-Output "EDDI image:     labsai/eddi:$EddiVersion"
    Write-Output "Compose files:  $EddiBranch ($EddiBranchSource)"
    Write-Output "Download from:  $ComposeBaseUrl"
    Write-Output "Install dir:    $EddiDir"
    Write-Output "Dry run: nothing was downloaded, written or started."
    exit 0
}

if ($Full) {
    $Database = "postgres"
    $WithAuth = $true
    $WithMonitoring = $true
}

if ($Defaults -and -not $Database) {
    $Database = "mongodb"
}

# -- State --------------------------------------------------
# Ports handed out during this run. Two components with adjacent defaults (Jaeger
# OTLP 4317/4318) would otherwise both be offered the same free port -- nothing
# is listening on it yet, so "free" is true for both until docker tries to bind.
$ReservedPorts = @()
$ContainersStarted = $false
$Healthy = $false
$EddiAlreadyRunning = $false
$ComposeFiles = @()
$EddiVaultMasterKey = ""
# Set instead of $EddiVaultMasterKey when the key comes from an existing .env.
$StoredVaultKeyValue = ""
# Admin credentials of the auth/monitoring overlays, under the names the compose
# files read. Compose falls back to admin/admin (loopback-only dev default); the
# installer never leaves it at that. An exported value wins; otherwise
# Resolve-StackCredential keeps the one already in .env or generates one.
$KeycloakAdminUser = $env:KC_BOOTSTRAP_ADMIN_USERNAME
$KeycloakAdminSecret = $env:KC_BOOTSTRAP_ADMIN_PASSWORD
$GrafanaAdminUser = $env:GRAFANA_ADMIN_USER
$GrafanaAdminSecret = $env:GRAFANA_ADMIN_PASSWORD
# The PostgreSQL password docker-compose.postgres-only.yml requires (no default).
$PostgresSecret = $env:POSTGRES_PASSWORD
# EDDI's MongoDB user password. An exported value wins (Compose reads the environment
# before .env), so it is also what Resolve-StackCredential persists to .env.
$MongoAppSecret = $env:MONGO_APP_PASSWORD
# MongoDB's root login; an exported value wins here too. See Resolve-MongoRootCredential.
$MongoRootUser = $env:MONGO_INITDB_ROOT_USERNAME
$MongoRootSecret = $env:MONGO_INITDB_ROOT_PASSWORD
# What .env holds for the two, character for character; see Get-StoredEnvText.
$MongoRootUserStored = ""
$MongoRootSecretStored = ""
# <tag>@<digest> of the EDDI image whose signature was verified, else empty.
$ImagePin = ""
# One entry per realm account this run looked at: Account, and Secret (empty
# when the account already had a password and was left alone).
$FirstLogins = @()
# viewer / user accounts that already HAVE a credential although -DemoUsers was
# not given: on a realm imported before the fixtures stopped shipping passwords
# that is viewer/viewer and user/user.
$LegacyFixtureLogins = @()
# Set by Set-FirstLoginPassword once it holds an admin token and has closed the
# password grant; until then Write-Success cannot say what the accounts look like.
$RealmAccountsChecked = $false
# Set when a legacy admin/admin login was moved to the generated password.
$KcAdminRotated = $false
$GrafanaRotated = $false
# True when this run generated KC_BOOTSTRAP_ADMIN_PASSWORD rather than finding one.
$KcAdminPasswordGenerated = $false
# True when this run generated GRAFANA_ADMIN_PASSWORD rather than finding one.
$GrafanaPasswordGenerated = $false

# -- Helpers ------------------------------------------------

function Write-Banner {
    Write-Information -MessageData ""
    Write-Information -MessageData "     ______   ____    ____    ____ "
    Write-Information -MessageData "    / ____/  / __ \  / __ \  /  _/ "
    Write-Information -MessageData "   / __/    / / / / / / / /  / /   "
    Write-Information -MessageData "  / /___   / /_/ / / /_/ / _/ /    "
    Write-Information -MessageData " /_____/  /_____/ /_____/ /___/    "
    Write-Information -MessageData ""
    Write-Information -MessageData "   Multi-Agent Orchestration Middleware"
    Write-Information -MessageData "   https://eddi.technology"
    Write-Information -MessageData ""
}

function Write-Ok($msg) { Write-Information -MessageData "  ✅ $msg" }
function Write-Warn($msg) { Write-Warning -Message "  ⚠️  $msg" }
function Write-Fail($msg) {
    Write-Information -MessageData "  ❌ $msg"
    throw $msg
}
function Write-Step($num, $total, $title) {
    Write-Information -MessageData ""
    Write-Information -MessageData "--- Step $num of $total`: $title -----------------------"
    Write-Information -MessageData ""
}
function Write-Section($title) {
    Write-Information -MessageData ""
    Write-Information -MessageData "--- $title -------------------------------"
    Write-Information -MessageData ""
}

function Read-Choice($default, [string[]]$valid = @()) {
    if ($Defaults) { return $default }
    while ($true) {
        $reply = Read-Host "  Choose [$default]"
        if ([string]::IsNullOrWhiteSpace($reply)) { return $default }
        if ($valid.Count -eq 0 -or $valid -contains $reply) { return $reply }
        Write-Information -MessageData "  Please enter one of: $($valid -join ', ')"
    }
}

function Test-PortInUse([int]$Port) {
    $tcp = $null
    try {
        $tcp = [System.Net.Sockets.TcpClient]::new()
        $task = $tcp.ConnectAsync("127.0.0.1", $Port)
        $task.Wait(500) | Out-Null
        return $tcp.Connected
    }
    catch {
        return $false
    }
    finally {
        if ($tcp) { $tcp.Dispose() }
    }
}

function Add-ReservedPort([int]$Port) {
    if ($script:ReservedPorts -notcontains $Port) { $script:ReservedPorts += $Port }
}

function Test-PortTaken([int]$Port) {
    if ($ReservedPorts -contains $Port) { return $true }
    return (Test-PortInUse $Port)
}

function Find-NextFreePort([int]$Start) {
    for ($p = $Start; $p -le $Start + 100; $p++) {
        if (-not (Test-PortTaken $p)) { return $p }
    }
    return 0
}

# The project name `docker compose` will actually use, derived the same way it
# derives it: COMPOSE_PROJECT_NAME wins outright; otherwise it is the basename
# of the project directory, lowercased with everything outside [a-z0-9_-]
# stripped. The project directory is the directory of the FIRST -f file, which
# under -Local is the repo checkout rather than $EddiDir -- getting that wrong
# makes our own containers look like foreign listeners, and the resolver then
# remaps a port it should have reused (or fails an explicit one outright).
function Get-ComposeProjectName {
    if ($env:COMPOSE_PROJECT_NAME) { return $env:COMPOSE_PROJECT_NAME }

    $projectDir = $EddiDir
    if ($Local) {
        # Mirrors Get-ComposeFiles, which puts the repo's
        # docker-compose.local.yml first and so makes the repo the project dir.
        $projectDir = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
    }

    $name = (Split-Path -Path $projectDir -Leaf).ToLowerInvariant() -replace '[^a-z0-9_-]', ''
    if (-not $name) { $name = "eddi" }
    return $name
}

# Is the listener on $Port a container of *our* Compose project? Then the port is
# not a conflict -- `docker compose up` reuses that container instead of binding
# the port a second time. The host port is read from each container's own bindings
# (`docker port`, any address): `docker ps --filter publish=` matches the
# container-side port on Docker versions that follow its documentation, so this
# project's Keycloak (8180 -> 8080) was reported as a conflict on a re-run.
function Test-PortOwnedByProject([int]$Port, [string]$Service = "") {
    try {
        $project = Get-ComposeProjectName
        # The name reaches cmd.exe below; Compose itself only accepts this alphabet.
        if ($project -notmatch '^[a-z0-9][a-z0-9_-]*$' -or $Port -le 0) { return $false }
        # cmd /c isolates docker's stderr from the PS error stream (see Test-Prerequisites)
        # A port held by another service of the project (Keycloak on 8180) is still a conflict
        $serviceFilter = ""
        if ($Service) {
            if ($Service -notmatch '^[a-z0-9][a-z0-9_-]*$') { return $false }
            $serviceFilter = " --filter label=com.docker.compose.service=$Service"
        }
        $ids = cmd /c "docker ps -q --filter label=com.docker.compose.project=$project$serviceFilter 2>nul"
        foreach ($id in @($ids)) {
            if ("$id" -notmatch '^[0-9a-f]+$') { continue }
            if (Test-HostPortBinding -PortLines @(cmd /c "docker port $id 2>nul") -Port $Port) { return $true }
        }
        return $false
    }
    catch {
        return $false
    }
}

# $true when one line of `docker port <id>` output ("8080/tcp -> 0.0.0.0:8180")
# binds host port $Port on any address. Unlike Test-LoopbackBinding this is about
# who holds the port, not where credentials may go.
function Test-HostPortBinding([string[]]$PortLines, [int]$Port) {
    foreach ($line in $PortLines) {
        if ("$line".Trim() -match "^\d+/(tcp|udp) -> .*:$Port$") { return $true }
    }
    return $false
}

# Every request to the local Keycloak / Grafana carries an admin password or token,
# so it never goes through a proxy: HTTP(S)_PROXY with NO_PROXY=localhost does not
# exempt the literal 127.0.0.1 these URLs use, and the proxy (or anyone watching its
# plain-http leg) would see the credentials. PowerShell 7 has -NoProxy; Windows
# PowerShell 5.1 does not, so there the default proxy is set to a direct one for the
# call and put back afterwards. Release downloads keep the normal proxy settings.
function Invoke-LocalRestMethod {
    if ((Get-Command -Name Invoke-RestMethod).Parameters.ContainsKey('NoProxy')) {
        return Invoke-RestMethod @args -NoProxy
    }
    $previousProxy = [System.Net.WebRequest]::DefaultWebProxy
    try {
        [System.Net.WebRequest]::DefaultWebProxy = New-Object System.Net.WebProxy
        return Invoke-RestMethod @args
    }
    finally {
        [System.Net.WebRequest]::DefaultWebProxy = $previousProxy
    }
}

# $true when Docker (the trusted source) reports a RUNNING container of THIS
# installation's compose project for $Service publishing $Port. The installer sends
# stored admin passwords to a local port; checking the daemon first means a different
# local process squatting on a stopped service's port is not handed them, nor is a
# same-named service of another compose project. Answers $false when the daemon
# cannot be asked: the credentials are then withheld, not guessed at. Same contract
# as compose_service_running in install.sh.
# The port is checked on the container's actual binding (`docker port`): the host
# port on 127.0.0.1 or 0.0.0.0, where the passwords go. `docker ps --filter publish=`
# is not used: what it matches (host or container port) has differed between Docker
# versions, and it ignores the address -- a container bound elsewhere leaves
# 127.0.0.1:<port> to whoever listens there.
function Test-ComposeServiceRunning([string]$Service, [int]$Port) {
    try {
        $project = Get-ComposeProjectName
        # The name reaches cmd.exe below; Compose itself only accepts this alphabet.
        if ($project -notmatch '^[a-z0-9][a-z0-9_-]*$' -or $Service -notmatch '^[a-z0-9_-]+$' -or $Port -le 0) { return $false }
        $ids = cmd /c "docker ps -q --filter label=com.docker.compose.project=$project --filter label=com.docker.compose.service=$Service --filter status=running 2>nul"
        foreach ($id in @($ids)) {
            if ("$id" -notmatch '^[0-9a-f]+$') { continue }
            if (Test-LoopbackBinding -PortLines @(cmd /c "docker port $id 2>nul") -Port $Port) { return $true }
        }
        return $false
    }
    catch {
        return $false
    }
}

# $true when one line of `docker port <id>` output ("8080/tcp -> 127.0.0.1:8180")
# binds TCP host port $Port on 127.0.0.1 or on every IPv4 address (0.0.0.0).
function Test-LoopbackBinding([string[]]$PortLines, [int]$Port) {
    foreach ($line in $PortLines) {
        if ("$line".Trim() -match "^\d+/tcp -> (127\.0\.0\.1|0\.0\.0\.0):$Port$") { return $true }
    }
    return $false
}

# Resolve one host port that the selected compose files publish. The wizard used
# to look at EDDI's own 7070/7443 and nothing else, so every other published
# port -- MongoDB 27017, Keycloak 8180, Grafana 3000, Prometheus 9090, Jaeger --
# reached `docker compose up` unchecked and failed there with a raw
# "ports are not available" bind error the installer could not explain.
# Containers reach each other on the compose network using the service name and
# the *internal* port, so moving a host port is invisible to the stack.
function Resolve-PublishedPort([string]$Label, [int]$DefaultPort, [string]$Requested, [string]$EnvKey, [string]$Service = "") {
    $explicit = [bool]$Requested
    $preferred = $DefaultPort
    if ($explicit) {
        # Validated here rather than at startup, so an unrelated or stale value
        # only aborts the install that actually publishes this port.
        # \d{1,5} keeps the [int] cast below in range for any string that passes.
        if ($Requested -notmatch '^\d{1,5}$' -or [int]$Requested -lt 1 -or [int]$Requested -gt 65535) {
            Write-Fail "Invalid $EnvKey value '$Requested'. Must be a port number (1-65535)."
        }
        $preferred = [int]$Requested
    }
    else {
        # Reuse the port a previous install settled on, so re-runs stay stable
        $envPath = Join-Path -Path $EddiDir -ChildPath ".env"
        if (Test-Path $envPath) {
            $previous = Select-String -Path $envPath -Pattern "^$EnvKey=(\d+)" -ErrorAction SilentlyContinue |
                Select-Object -First 1
            if ($previous) { $preferred = [int]$previous.Matches[0].Groups[1].Value }
        }
    }

    if ($ReservedPorts -notcontains $preferred) {
        if (-not (Test-PortInUse $preferred)) {
            Add-ReservedPort $preferred
            Write-Ok "$Label port: $preferred"
            return $preferred
        }

        # Our own container from a previous install already holds it -- compose
        # reuses that container rather than binding the port a second time
        if (Test-PortOwnedByProject $preferred $Service) {
            Add-ReservedPort $preferred
            Write-Ok "$Label port: $preferred (held by the existing EDDI container)"
            return $preferred
        }
    }

    if ($explicit) {
        Write-Fail "Port $preferred is already in use.`n     Stop the process using it, or set $EnvKey to a free port."
    }

    Write-Warn "Port $preferred is in use -- moving $Label to another port."
    $free = Find-NextFreePort ($preferred + 1)
    if ($free -eq 0) {
        Write-Fail "No free port found near $preferred for $Label.`n     Stop the process using port $preferred, or set $EnvKey to a free port."
    }
    Add-ReservedPort $free
    Write-Ok "$Label port: $free (default $preferred was taken)"
    return $free
}

function Read-Port([string]$PortName, [int]$DefaultPort) {
    $inUse = Test-PortTaken $DefaultPort

    if ($inUse) {
        Write-Warn "Port $DefaultPort is already in use!"
        $nextFree = Find-NextFreePort ($DefaultPort + 1)
        if ($nextFree -gt 0) {
            Write-Information -MessageData "  Suggested alternative: $nextFree"
        }
    }
    else {
        Write-Information -MessageData "  Port $DefaultPort is available."
    }

    Write-Information -MessageData ""
    $suggested = if ($inUse -and $nextFree -gt 0) { $nextFree } else { $DefaultPort }

    if ($Defaults) {
        Write-Ok "$PortName port: $suggested"
        return $suggested
    }

    while ($true) {
        $reply = Read-Host "  $PortName port [$suggested]"
        if ([string]::IsNullOrWhiteSpace($reply)) {
            Write-Ok "$PortName port: $suggested"
            return $suggested
        }
        if ($reply -match '^\d+$' -and [int]$reply -ge 1024 -and [int]$reply -le 65535) {
            if (Test-PortTaken ([int]$reply)) {
                Write-Warn "Port $reply is in use. Try another."
            }
            else {
                Write-Ok "$PortName port: $reply"
                return [int]$reply
            }
        }
        else {
            Write-Information -MessageData "  Please enter a valid port (1024-65535)"
        }
    }
}

# -- Pre-flight checks -------------------------------------

function Test-Prerequisites {
    # Docker
    try {
        $dockerVersion = (docker --version 2>$null) -replace '.*?(\d+\.\d+\.\d+).*', '$1'
        if (-not $dockerVersion) { throw "not found" }
        Write-Ok "Docker found ($dockerVersion)"
    }
    catch {
        Write-Information -MessageData "  ❌ Docker is not installed."
        Write-Information -MessageData ""

        # Try winget auto-install
        $canWinget = $false
        try { winget --version 2>$null | Out-Null; $canWinget = ($LASTEXITCODE -eq 0) } catch { Write-Verbose $_.Exception.Message }

        if ($canWinget -and -not $Defaults) {
            $choice = Read-Host "  Install Docker Desktop now via winget? [Y/n]"
            if (-not $choice -or $choice -match '^[Yy]$') {
                Write-Information -MessageData "  Installing Docker Desktop..."
                winget install -e --id Docker.DockerDesktop --accept-package-agreements --accept-source-agreements
                Write-Information -MessageData ""
                Write-Information -MessageData "  Docker Desktop installed!"
                Write-Information -MessageData "  ⚠️  Please start Docker Desktop, wait for it to be ready,"
                Write-Information -MessageData "     then re-run this script."
                exit 0
            }
        }

        Write-Information -MessageData "     Install Docker Desktop:"
        Write-Information -MessageData "       winget install Docker.DockerDesktop"
        Write-Information -MessageData "       -- or --"
        Write-Information -MessageData "       https://docs.docker.com/desktop/install/windows-install/"
        Write-Information -MessageData ""
        Write-Information -MessageData "     Prerequisites:"
        Write-Information -MessageData "       * Windows 10 (build 19041+) or Windows 11"
        Write-Information -MessageData "       * WSL2 enabled (wsl --install)"
        Write-Information -MessageData ""
        exit 1
    }

    # Docker daemon -- use cmd /c to isolate stderr from PS error stream.
    # docker info writes warnings to stderr (e.g. "WARNING: No blkio...").
    # With ErrorActionPreference=Stop, PS 5.1 treats native stderr as
    # terminating errors -- even 2>$null and 2>&1 don't prevent this.
    cmd /c "docker info >nul 2>&1"
    if ($LASTEXITCODE -ne 0) {
        Write-Fail "Docker is installed but not running.`n     Start Docker Desktop."
    }

    # Docker Compose
    try {
        $composeVersion = docker compose version --short 2>$null
        if (-not $composeVersion) { throw "not found" }
        Write-Ok "Docker Compose found ($composeVersion)"
    }
    catch {
        Write-Fail "Docker Compose not found.`n     Install: https://docs.docker.com/compose/install/"
    }

    # Disk space check (need ~2GB for images)
    try {
        $driveInfo = [System.IO.DriveInfo]::new($HOME.Substring(0, 1))
        $freeGB = [math]::Round($driveInfo.AvailableFreeSpace / 1GB)
        if ($freeGB -lt 3) {
            Write-Warn "Low disk space (${freeGB}GB free). EDDI images need ~2GB."
            Write-Warn "Free space: docker system prune"
        }
    }
    catch {
        Write-Verbose "Could not check disk space: $($_.Exception.Message)"
    }

    # Port check -- is EDDI already running?
    try {
        Invoke-RestMethod -Uri "http://localhost:${EddiPort}/q/health/ready" -TimeoutSec 3 -ErrorAction Stop | Out-Null
        $script:EddiAlreadyRunning = $true
        Write-Ok "EDDI already running on port $EddiPort"
    }
    catch {
        $script:EddiAlreadyRunning = $false
    }
}

# -- Wizard steps ------------------------------------------

$TotalSteps = 5

function Step-Database {
    if ($Database) { return }

    Write-Step -num 1 -total $TotalSteps -title "Database"
    Write-Information -MessageData "  EDDI needs a database to store agent configs & conversations."
    Write-Information -MessageData ""
    Write-Information -MessageData "  1) MongoDB        document store, simple setup (default)"
    Write-Information -MessageData "  2) PostgreSQL     relational, SQL-queryable, familiar"
    Write-Information -MessageData ""
    $choice = Read-Choice "1" @("1", "2")
    if ($choice -eq "2") { $script:Database = "postgres" } else { $script:Database = "mongodb" }
}

function New-VaultKey {
    $bytes = New-Object byte[] 24
    try {
        # PS 7+ / .NET 6+
        [System.Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
    } catch {
        # PS 5.1 / .NET Framework 4.x fallback
        $rng = [System.Security.Cryptography.RNGCryptoServiceProvider]::new()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    }
    return [System.Convert]::ToBase64String($bytes)
}

# A random 32-character [A-Za-z0-9] password (~190 bits). Alphanumeric on purpose:
# it survives .env quoting, a form-encoded token request and a JSON body as-is.
function Get-StackPassword {
    $alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'
    $bytes = New-Object byte[] 64
    try {
        [System.Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
    } catch {
        $rng = [System.Security.Cryptography.RNGCryptoServiceProvider]::new()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    }
    # 248 is the largest multiple of 62 below 256, so rejecting 248-255 keeps
    # every character equally likely.
    $chars = foreach ($b in $bytes) { if ($b -lt 248) { $alphabet[$b % 62] } }
    return (-join $chars[0..31])
}

# The value of $Key in an existing .env, surrounding quotes stripped.
function Get-EnvFileValue([string]$Key) {
    $envFile = Join-Path -Path $EddiDir -ChildPath ".env"
    if (-not (Test-Path $envFile)) { return "" }
    $line = Get-Content $envFile | Where-Object { $_ -match "^$([regex]::Escape($Key))=(.*)$" } | Select-Object -First 1
    if (-not $line) { return "" }
    $value = ($line -replace "^$([regex]::Escape($Key))=", "").Trim()
    # Only one matching outer quote pair is the .env delimiter; Trim('"', "'") would also eat
    # quote characters that belong to the value.
    if ($value.Length -ge 2 -and ($value[0] -eq '"' -or $value[0] -eq "'") -and $value[$value.Length - 1] -eq $value[0]) {
        $value = $value.Substring(1, $value.Length - 2)
    }
    return $value
}

# Resolves the overlay credentials BEFORE .env is written. Keeping a stored value
# matters: Keycloak and Grafana read theirs only when their volume is first
# initialised, so a fresh value on every re-run would stop matching the service.
function Resolve-StackCredential {
    # Stored values are read back WHATEVER this run's flags are, and the .env
    # write carries them forward. A re-run without -WithAuth used to rewrite
    # .env without them while the keycloak-data volume survived -- deleting the
    # only copy of the password that volume answers to. A stale password in
    # .env is harmless; a lost one is not.
    if (-not $script:KeycloakAdminUser) { $script:KeycloakAdminUser = Get-EnvFileValue "KC_BOOTSTRAP_ADMIN_USERNAME" }
    if (-not $script:KeycloakAdminSecret) { $script:KeycloakAdminSecret = Get-EnvFileValue "KC_BOOTSTRAP_ADMIN_PASSWORD" }
    if (-not $script:GrafanaAdminUser) { $script:GrafanaAdminUser = Get-EnvFileValue "GRAFANA_ADMIN_USER" }
    if (-not $script:GrafanaAdminSecret) { $script:GrafanaAdminSecret = Get-EnvFileValue "GRAFANA_ADMIN_PASSWORD" }
    if ($WithAuth) {
        if (-not $script:KeycloakAdminUser) { $script:KeycloakAdminUser = "admin" }
        if (-not $script:KeycloakAdminSecret) {
            $script:KeycloakAdminSecret = Get-StackPassword
            $script:KcAdminPasswordGenerated = $true
        }
    }
    if ($WithMonitoring -and -not $script:GrafanaAdminSecret) {
        $script:GrafanaAdminSecret = Get-StackPassword
        $script:GrafanaPasswordGenerated = $true
    }
    # The PostgreSQL password: docker-compose.postgres-only.yml requires it (no
    # eddi/eddi default any more), and the postgres image reads it at initdb
    # only, so a stored value is carried forward like the Keycloak one.
    if (-not $script:PostgresSecret) { $script:PostgresSecret = Get-EnvFileValue "POSTGRES_PASSWORD" }
    if ($Database -eq "postgres" -and -not $script:PostgresSecret) {
        $script:PostgresSecret = Get-StackPassword
    }
    # EDDI's own MongoDB user. docker-compose.yml falls back to the ROOT password when
    # MONGO_APP_PASSWORD is unset, which hands the app root's credential under another
    # name. A fresh install (no .env yet) gets its own; an existing one never does: its
    # app user already exists with the old password, so a stored value is carried
    # forward and an absent one stays absent (the compose fallback keeps it working).
    if (-not $script:MongoAppSecret) { $script:MongoAppSecret = Get-EnvFileValue "MONGO_APP_PASSWORD" }
    if ($Database -ne "postgres" -and -not $script:MongoAppSecret -and -not (Test-Path (Join-Path -Path $EddiDir -ChildPath ".env"))) {
        $script:MongoAppSecret = Get-StackPassword
    }
    # MongoDB's root user: a stored value is carried forward like the ones above (the
    # volume answers to it). Whether a new one may be generated depends on the compose
    # file, which is not downloaded yet: see Resolve-MongoRootCredential.
    # Their text in .env goes back as it is; a value exported for this run wins, except
    # the public default, which would only hide a stored password from Compose.
    $storedFile = Join-Path -Path $EddiDir -ChildPath ".env"
    $script:MongoRootUserStored = Get-StoredEnvText "MONGO_INITDB_ROOT_USERNAME" $storedFile
    $script:MongoRootSecretStored = Get-StoredEnvText "MONGO_INITDB_ROOT_PASSWORD" $storedFile
    if ($script:MongoRootSecret -ceq "changeme") {
        $script:MongoRootSecret = ""
        Remove-Item Env:\MONGO_INITDB_ROOT_PASSWORD -ErrorAction SilentlyContinue
    }
    foreach ($stored in @($script:MongoRootUserStored, $script:MongoRootSecretStored)) {
        if ($stored -match '^(["''])' -and -not $stored.Substring(1).Contains($Matches[1])) {
            Write-Fail "MONGO_INITDB_ROOT_USERNAME or MONGO_INITDB_ROOT_PASSWORD in $storedFile spans several lines, which cannot be carried over. Write it on one line, then run the installer again. Nothing was changed."
        }
        # `$PW` or `${PW}`: the rewritten .env would not have that variable. `$$` and `\$`
        # stand for the character itself.
        if (-not $stored.StartsWith("'") -and $stored.Replace('$$', '').Replace('\$', '') -match '\$[A-Za-z_{]') {
            Write-Fail "MONGO_INITDB_ROOT_USERNAME or MONGO_INITDB_ROOT_PASSWORD in $storedFile takes its value from another variable, which the installer would not carry over. Write the value itself there (a dollar sign as `$`$), then run the installer again. Nothing was changed."
        }
    }
    # Written single-quoted into .env, where compose reads the value literally.
    foreach ($value in @($script:MongoRootUser, $script:MongoRootSecret, $script:MongoAppSecret, $script:KeycloakAdminUser, $script:KeycloakAdminSecret, $script:GrafanaAdminUser, $script:GrafanaAdminSecret, $script:PostgresSecret)) {
        if ($value -and $value.Contains("'")) {
            Write-Fail "KC_BOOTSTRAP_ADMIN_USERNAME, KC_BOOTSTRAP_ADMIN_PASSWORD, GRAFANA_ADMIN_USER, GRAFANA_ADMIN_PASSWORD, MONGO_INITDB_ROOT_USERNAME, MONGO_INITDB_ROOT_PASSWORD, MONGO_APP_PASSWORD and POSTGRES_PASSWORD must not contain a single quote (')."
        }
    }
}

# The text after "KEY=" in an existing .env, character for character, from the LAST line
# that sets KEY -- the one Compose uses -- in every form Compose accepts (leading spaces,
# `export KEY=`, spaces around `=`, `KEY: value`). Empty when there is none. Not decoded,
# for the reason given at Get-StoredVaultKeyValue: writing the same text back is the only
# way to be sure the value stays the same.
function Get-StoredEnvText([string]$Key, [string]$EnvFile) {
    if (-not (Test-Path -LiteralPath $EnvFile -PathType Leaf)) { return "" }
    $stored = ""
    foreach ($line in [System.IO.File]::ReadAllLines($EnvFile)) {
        if ($line -cmatch "^\s*(?:export\s+)?$([regex]::Escape($Key))\s*[=:]\s*(.*)$") { $stored = $Matches[1] }
    }
    return $stored
}

# Whether a stored text is no password at all or the public default, quoted or followed
# by a comment.
function Test-DefaultMongoRoot([string]$Text) {
    return $Text -cmatch '^(""|''''|changeme|"changeme"|''changeme'')?\s*$' -or
        $Text -cmatch '^(""|''''|changeme|"changeme"|''changeme'')\s+#' -or $Text.StartsWith('#')
}

# Keeps the .env of an existing install, owner-only, before a run that puts a new database
# password into it: whatever that run got wrong, the old value is still there. Copying
# into an existing, already restricted file keeps its access rules.
function Backup-EnvFile([string]$EnvFile) {
    $backup = "$EnvFile.bak-$(Get-Date -Format 'yyyyMMddHHmmss')-$PID"
    Initialize-SensitiveFile $backup
    [System.IO.File]::WriteAllBytes($backup, [System.IO.File]::ReadAllBytes($EnvFile))
    Write-Information -MessageData "  The previous .env is kept as $backup"
}

# Gives MongoDB's root user a generated password when this install has none, or still
# the public default `changeme` that docker-compose.yml falls back to. Called once the
# compose file is in place and before .env is written. Never prints the value.
#
# A new database gets one: mongod creates the user with it. An existing data volume keeps
# the password it was created with, so there a new value is only safe when the compose
# file also changes it in the database, which its mongodb-app-user service does
# (rotate_root_password). The value goes into .env first and into the database on the next
# `up`; that service tries both, and also keeps the password in the volume. A compose file
# from before that service could do it keeps the default, unless there is no volume yet: a
# reinstall into an empty folder can find the old one.
function Resolve-MongoRootCredential([string]$ComposePath) {
    if ($Database -eq "postgres") { return }
    if ($script:MongoRootSecret -or -not (Test-DefaultMongoRoot $script:MongoRootSecretStored)) { return }
    $envFile = Join-Path -Path $EddiDir -ChildPath ".env"
    $existing = Test-Path -LiteralPath $envFile -PathType Leaf
    $rotates = (Test-Path -LiteralPath $ComposePath -PathType Leaf) -and (Select-String -LiteralPath $ComposePath -Pattern "rotate_root_password" -SimpleMatch -Quiet)
    if (-not $rotates) {
        $volume = & docker volume ls -q --filter "name=$(Get-ComposeProjectName)_mongodb-db"
        if ($existing -or ($volume -contains "$(Get-ComposeProjectName)_mongodb-db")) {
            Write-Warn "MongoDB keeps the public default root password (changeme): the compose files of $EddiBranch cannot change it in an existing database. Every account on this machine can use it. Update to a newer release to replace it."
            return
        }
    }
    if ($existing) { Backup-EnvFile $envFile }
    $script:MongoRootSecret = Get-StackPassword
}

# The already-running path refreshes no compose file, so it changes no password either;
# `eddi update`, which that run reinstalls, does both.
function Write-DefaultMongoRootWarning {
    $configPath = Join-Path -Path $EddiDir -ChildPath ".eddi-config"
    if (-not (Test-Path $configPath) -or -not (Test-Path (Join-Path -Path $EddiDir -ChildPath ".env"))) { return }
    if (-not (Get-Content $configPath | Where-Object { $_ -match '^COMPOSE_FILES=.*docker-compose\.yml' })) { return }
    if (-not $script:MongoRootSecret -and (Test-DefaultMongoRoot (Get-StoredEnvText "MONGO_INITDB_ROOT_PASSWORD" (Join-Path -Path $EddiDir -ChildPath ".env")))) {
        Write-Warn "MongoDB still has the public default root password (changeme), which every account on this machine can use. Replace it with a generated one: $(Join-Path -Path $EddiDir -ChildPath 'eddi.cmd') update"
    }
}

# What `eddi update` runs once the new files are in place (through eddi-fetch.ps1): the
# same as Resolve-MongoRootCredential, for an .env that is not rewritten. Returns
# whether a password was written.
function Add-MongoRootSecret([string]$EnvFile, [string]$ComposePath) {
    # Compose reads the environment before .env, so an exported value is left alone.
    if ($env:MONGO_INITDB_ROOT_PASSWORD) { return $false }
    if (-not (Test-Path -LiteralPath $ComposePath -PathType Leaf) -or
        -not (Select-String -LiteralPath $ComposePath -Pattern "rotate_root_password" -SimpleMatch -Quiet)) { return $false }
    if (-not (Test-DefaultMongoRoot (Get-StoredEnvText "MONGO_INITDB_ROOT_PASSWORD" $EnvFile))) { return $false }
    # Latin-1 maps every byte to one character and back, so the other lines of the file,
    # the vault key among them, stay exactly as they are whatever their encoding.
    $latin1 = [System.Text.Encoding]::GetEncoding(28591)
    $text = [System.IO.File]::ReadAllText($EnvFile, $latin1)
    # The previous file stays beside it, with the same access rules (Copy-Item would take
    # the folder's). Through .NET and not Get-Acl, which Windows PowerShell 5.1 cannot
    # load when `eddi` was started from PowerShell 7.
    $backup = "$EnvFile.bak-$(Get-Date -Format 'yyyyMMddHHmmss')-$PID"
    if ($IsWindows -or $null -eq $IsWindows) {
        $sections = [System.Security.AccessControl.AccessControlSections]::Access
        $original = New-Object System.Security.AccessControl.FileSecurity($EnvFile, $sections)
        $same = New-Object System.Security.AccessControl.FileSecurity
        $same.SetSecurityDescriptorSddlForm($original.GetSecurityDescriptorSddlForm($sections), $sections)
        [System.IO.File]::WriteAllBytes($backup, [byte[]]@())
        $item = Get-Item -LiteralPath $backup -Force
        if ($item.PSObject.Methods['SetAccessControl']) { $item.SetAccessControl($same) }
        else { [System.IO.FileSystemAclExtensions]::SetAccessControl($item, $same) }
    }
    else {
        & install -m 600 /dev/null $backup
        if ($LASTEXITCODE -ne 0) { throw "could not keep a copy of $EnvFile" }
    }
    [System.IO.File]::WriteAllBytes($backup, [System.IO.File]::ReadAllBytes($EnvFile))
    $text = [regex]::Replace($text, '(?m)^MONGO_INITDB_ROOT_PASSWORD=[^\r\n]*(\r\n|\n|\z)', '')
    if ($text -and -not $text.EndsWith([string][char]10)) { $text += [Environment]::NewLine }
    $text += "MONGO_INITDB_ROOT_PASSWORD='$(Get-StackPassword)'" + [Environment]::NewLine
    # Written in place, which keeps the owner-only access rules of the file.
    [System.IO.File]::WriteAllText($EnvFile, $text, $latin1)
    return $true
}

# The text after "EDDI_VAULT_MASTER_KEY=" in an existing .env, character for
# character: quotes, escapes and all. Empty when the file is absent or has no
# such line, or an empty one.
#
# It is deliberately NOT decoded. Docker Compose is what turns this text into the
# key EDDI receives, by its own rules (in double quotes it processes \" \\ \n and
# other escapes and expands $VAR), and the only way a re-run can be sure the key
# stays the same is to hand Compose the same text again. Trimming the quotes and
# escaping the result once more, as this did, added one backslash per re-run to
# a passphrase containing a double quote (and Trim ate a quote that ended the
# passphrase itself): EDDI then started with a different master key and nothing
# in the vault could be decrypted. The last matching line wins, as for Compose.
function Get-StoredVaultKeyValue([string]$EnvFile) {
    if (-not (Test-Path $EnvFile)) { return "" }
    $stored = ""
    foreach ($line in @(Get-Content $EnvFile)) {
        if ($line -match '^EDDI_VAULT_MASTER_KEY=(.*)$') { $stored = $Matches[1] }
    }
    if ($stored -eq '""' -or $stored -eq "''") { return "" }
    return $stored
}

# What goes after "EDDI_VAULT_MASTER_KEY=" in the .env this run writes: the
# stored text unchanged when the key is carried over from a previous install,
# otherwise this run's key in double quotes with each double quote escaped. That
# second form is the one every earlier installer wrote, and it must stay: an
# operator who passes the same -VaultKey again has to get the same line, and so
# the same key, as the first time.
function Get-VaultKeyEnvValue {
    if ($script:StoredVaultKeyValue) { return $script:StoredVaultKeyValue }
    return '"' + ($script:EddiVaultMasterKey -replace '"', '\"') + '"'
}

# Why a NEW passphrase cannot be used, or nothing. Docker Compose changes $ and \
# inside the double quotes the key is stored in, so the key would not be the text
# that was typed.
function Get-VaultPassphraseProblem([string]$Value) {
    if ($Value.Length -lt 16) { return 'The passphrase must have at least 16 characters.' }
    if ($Value -match '[$\\]') { return 'The passphrase must not contain $ or \ (Docker Compose changes them).' }
    return ""
}

# Whether Compose reads the text after "EDDI_VAULT_MASTER_KEY=" as something else
# than it looks like. Text in single quotes is taken as it is, and \" in double
# quotes is just how a double quote is written.
function Test-ComposeRewritesVaultValue([string]$Value) {
    if ($Value -match "^'.*'\z") { return $false }
    return ($Value.Replace('\"', '') -match '[$\\]')
}

# The key keeps working and is not touched: changing how it is written would
# change the key, and with it everything in the vault would be unreadable.
function Write-RewrittenVaultKeyWarning([string]$Value) {
    if (Test-ComposeRewritesVaultValue $Value) {
        Write-Warn ("Docker Compose changes `$ and \ in the vault key, so the key EDDI uses is not exactly the text`n" +
            "     you chose and can be weaker. EDDI keeps working with it. To move to a stronger key, see`n" +
            "     'Vault passphrase characters' in docs/secrets-vault.md.")
    }
}

function Step-Security {
    # Read once and removed from the environment, so no program started later gets it.
    $environmentKey = $env:EDDI_VAULT_KEY
    Remove-Item Env:\EDDI_VAULT_KEY -ErrorAction SilentlyContinue
    # Compose lets the environment win over .env, so a value the caller exported would
    # be the key of the first start and .env the key of every later one.
    Remove-Item Env:\EDDI_VAULT_MASTER_KEY -ErrorAction SilentlyContinue

    # If a key was provided via CLI parameter, use it
    if ($VaultKey) {
        if ($VaultKey.Length -lt 16) {
            Write-Fail "Vault key must be at least 16 characters (got $($VaultKey.Length))"
        }
        $script:EddiVaultMasterKey = $VaultKey
        Write-RewrittenVaultKeyWarning (Get-VaultKeyEnvValue)
        return
    }

    # If a key already exists from a previous install, preserve it
    $script:StoredVaultKeyValue = Get-StoredVaultKeyValue (Join-Path -Path $EddiDir -ChildPath ".env")
    if ($script:StoredVaultKeyValue) {
        Write-Ok "Vault key preserved from previous install"
        if ($environmentKey) {
            Write-Warn ("EDDI_VAULT_KEY is ignored: this installation already has a vault key, and another one could not read`n" +
                "     the secrets stored with it. To replace the key anyway, pass it with -VaultKey.")
        }
        Write-RewrittenVaultKeyWarning $script:StoredVaultKeyValue
        return
    }

    if ($environmentKey) {
        if ($environmentKey.Length -lt 16) {
            Write-Fail "EDDI_VAULT_KEY must have at least 16 characters (got $($environmentKey.Length))"
        }
        $script:EddiVaultMasterKey = $environmentKey
        Write-Ok "Vault key taken from EDDI_VAULT_KEY"
        Write-RewrittenVaultKeyWarning (Get-VaultKeyEnvValue)
        return
    }

    Write-Step -num 2 -total $TotalSteps -title "Security"
    Write-Information -MessageData "  EDDI encrypts API keys and secrets using a vault master key."
    Write-Information -MessageData "  This key is unique to your installation -- keep it safe!"
    Write-Information -MessageData ""

    if ($Defaults) {
        # Auto-generate for non-interactive installs
        $script:EddiVaultMasterKey = New-VaultKey
        Write-Ok "Vault master key auto-generated"
        return
    }

    Write-Information -MessageData "  1) Auto-generate  strong random key (recommended)"
    Write-Information -MessageData "  2) Custom         enter your own passphrase (min 16 chars)"
    Write-Information -MessageData ""
    $choice = Read-Choice "1" @("1", "2")

    if ($choice -eq "1") {
        $script:EddiVaultMasterKey = New-VaultKey
        Write-Ok "Vault master key generated"
    }
    else {
        Write-Information -MessageData '  At least 16 characters; every character is fine except $ and \ .'
        Write-Information -MessageData "  Moving an existing vault here? Stop with Ctrl+C and pass its key in EDDI_VAULT_KEY."
        while ($true) {
            $passphrase = Read-Host -Prompt "  Enter passphrase" -AsSecureString
            $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($passphrase)
            try {
                $plaintext = [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
            }
            finally {
                [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
            }
            $problem = Get-VaultPassphraseProblem $plaintext
            if ($problem) {
                Write-Information -MessageData "  $problem"
            }
            else {
                $script:EddiVaultMasterKey = $plaintext
                Write-Ok "Custom passphrase set"
                break
            }
        }
    }
}

function Step-Auth {
    if ($Defaults -or $WithAuth) { return }

    Write-Step -num 3 -total $TotalSteps -title "Authentication"
    Write-Information -MessageData "  How should EDDI handle user access?"
    Write-Information -MessageData ""
    Write-Information -MessageData "  1) Open access    no login needed (dev / personal)"
    Write-Information -MessageData "  2) Keycloak       multi-user OIDC (production)"
    Write-Information -MessageData ""
    $choice = Read-Choice "1" @("1", "2")
    if ($choice -eq "2") { $script:WithAuth = $true }
}

function Step-Monitoring {
    if ($Defaults -or $WithMonitoring) { return }

    Write-Step -num 4 -total $TotalSteps -title "Monitoring"
    Write-Information -MessageData "  1) Skip for now   add later with: eddi update"
    Write-Information -MessageData "  2) Grafana        dashboards + Prometheus metrics"
    Write-Information -MessageData ""
    $choice = Read-Choice "1" @("1", "2")
    if ($choice -eq "2") { $script:WithMonitoring = $true }
}

function Step-Ports {
    Write-Step -num 5 -total $TotalSteps -title "Ports"
    Write-Information -MessageData "  EDDI uses two ports: HTTP for the dashboard/API, HTTPS for secure access."
    Write-Information -MessageData ""

    $script:EddiPort = Read-Port "HTTP" ([int]$EddiPort)
    Add-ReservedPort ([int]$EddiPort)
    $script:EddiHttpsPort = Read-Port "HTTPS" ([int]$EddiHttpsPort)
    Add-ReservedPort ([int]$EddiHttpsPort)

    # Every other host port the selected compose files publish, resolved before
    # docker refuses the bind
    if ($Database -eq "postgres") {
        # postgres-only.yml publishes no database port
        $script:MongoPort = ""
    }
    else {
        $script:MongoPort = Resolve-PublishedPort -Label "MongoDB" -DefaultPort 27017 -Requested $MongoPortRequested -EnvKey "MONGO_PORT" -Service "mongodb"
    }

    if ($WithAuth) {
        $script:KeycloakPort = Resolve-PublishedPort -Label "Keycloak" -DefaultPort 8180 -Requested $KeycloakPortRequested -EnvKey "KEYCLOAK_PORT" -Service "keycloak"
    }

    if ($WithMonitoring) {
        $script:GrafanaPort = Resolve-PublishedPort -Label "Grafana" -DefaultPort 3000 -Requested $GrafanaPortRequested -EnvKey "GRAFANA_PORT" -Service "grafana"
        $script:PrometheusPort = Resolve-PublishedPort -Label "Prometheus" -DefaultPort 9090 -Requested $PrometheusPortRequested -EnvKey "PROMETHEUS_PORT" -Service "prometheus"
        $script:JaegerPort = Resolve-PublishedPort -Label "Jaeger UI" -DefaultPort 16686 -Requested $JaegerPortRequested -EnvKey "JAEGER_PORT" -Service "jaeger"
        $script:OtlpGrpcPort = Resolve-PublishedPort -Label "Jaeger OTLP gRPC" -DefaultPort 4317 -Requested $OtlpGrpcPortRequested -EnvKey "OTLP_GRPC_PORT" -Service "jaeger"
        $script:OtlpHttpPort = Resolve-PublishedPort -Label "Jaeger OTLP HTTP" -DefaultPort 4318 -Requested $OtlpHttpPortRequested -EnvKey "OTLP_HTTP_PORT" -Service "jaeger"
    }
}

# -- Compose file management ------------------------------

# The monitoring files a release needs are the ones ITS docker-compose.monitoring.yml
# bind-mounts as regular files, read from that file after it was fetched and verified
# (an older release does not mount a dashboard a newer one added, so a fixed list would
# make it uninstallable). Every mounted file stays required: when a bind-mount source
# is missing Docker creates a *directory* at that path, which either silently drops the
# dashboard or fails the mount outright. Paths that are absolute or contain `..` are
# skipped. eddi-fetch.ps1 embeds this function, so `eddi update` reads the same way.
function Get-MonitoringAssets([string]$ComposePath) {
    $found = [System.Collections.Generic.SortedSet[string]]::new()
    $optional = [System.Collections.Generic.SortedSet[string]]::new()
    $text = Get-Content -LiteralPath $ComposePath -Raw
    foreach ($match in [regex]::Matches($text, '\./(docs/monitoring/[A-Za-z0-9._/-]+\.(?:json|ya?ml))')) {
        $rel = $match.Groups[1].Value
        if ($rel -match '(^|/)\.\.(/|$)' -or $rel.StartsWith('/')) { continue }
        [void]$found.Add($rel)
    }
    # A DIRECTORY mount (./docs/monitoring/grafana-provisioning/dashboards:/...) holds files
    # the compose text never names, and raw.githubusercontent.com has no directory listing
    # (the GitHub API would be one more rate-limited network dependency), so the files under
    # each known provisioning directory come from this fixed table and are returned with a
    # leading "?" = OPTIONAL: a release that does not carry one is skipped with a note.
    # Without them Grafana starts with no dashboards and no datasource. A test fails when a
    # file under a mounted provisioning directory is missing from the table (install.sh has
    # the same table in monitoring_assets).
    $directoryFiles = @{
        'docs/monitoring/grafana-provisioning/dashboards'  = @('dashboards.yml')
        'docs/monitoring/grafana-provisioning/datasources' = @('datasources.yml')
    }
    foreach ($match in [regex]::Matches($text, '\./(docs/monitoring/[A-Za-z0-9_/-]+):')) {
        $dir = $match.Groups[1].Value
        if ($dir -match '(^|/)\.\.(/|$)' -or $dir.StartsWith('/')) { continue }
        if ($directoryFiles.ContainsKey($dir)) {
            foreach ($file in $directoryFiles[$dir]) { [void]$optional.Add("?$dir/$file") }
        }
    }
    return @(@($found) + @($optional))
}

# -- Release checksums ------------------------------------
#
# Same contract as install.sh: when $EddiBranch is a release tag, every downloaded
# file is checked against the SHA256SUMS asset the release job publishes, and a
# mismatch is refused. A ref without one (main, a branch, an older release) is
# installed as before, with a warning that only TLS vouches for it. The list is
# itself cosign-signed (SHA256SUMS.sigstore.json); with cosign on PATH it is
# verified against this repository's release workflow at this tag before any hash
# in it is trusted, and without cosign one warning line says it was not.
$script:ReleaseChecksums = $null
$script:ReleaseChecksumsLoaded = $false
$script:ReleaseSignerIdentityPrefix = "https://github.com/labsai/EDDI/.github/workflows/ci.yml@refs/tags/"
# The first release whose SHA256SUMS is signed; from it on a missing bundle is refused.
$script:FirstSignedRelease = [version]"6.6.0"
$script:ReleaseSignerIssuer = "https://token.actions.githubusercontent.com"

# Verifies the release's cosign bundle for the SHA256SUMS bytes when cosign is
# installed; throws (Write-Fail) when the signature does not verify, or when a
# release from FirstSignedRelease on has no bundle. An older release has none and
# is used unsigned, with a warning.
function Confirm-ReleaseChecksumsSignature {
    param([byte[]]$Bytes)
    if (-not (Get-Command cosign -ErrorAction SilentlyContinue)) {
        Write-Warn "cosign is not installed -- the SHA256SUMS of release $EddiBranch is used without checking its signature."
        return
    }
    $sumsFile = [System.IO.Path]::GetTempFileName()
    $bundleFile = [System.IO.Path]::GetTempFileName()
    try {
        [System.IO.File]::WriteAllBytes($sumsFile, $Bytes)
        try {
            Invoke-WebRequest -Uri "https://github.com/labsai/EDDI/releases/download/$EddiBranch/SHA256SUMS.sigstore.json" -OutFile $bundleFile -UseBasicParsing -TimeoutSec 20 -ErrorAction Stop
        }
        catch {
            Write-Verbose "SHA256SUMS.sigstore.json for release $EddiBranch could not be fetched: $($_.Exception.Message)"
        }
        if ((Get-Item $bundleFile).Length -eq 0) {
            # A pre-release suffix is ignored: 6.6.0-RC1 counts as 6.6.0.
            if ([version]($EddiBranch -replace '-.*$', '') -ge $script:FirstSignedRelease) {
                Write-Fail "Release $EddiBranch should carry SHA256SUMS.sigstore.json (every release from $($script:FirstSignedRelease) on is signed), but it could not be fetched. Nothing was downloaded. Retry later; if it persists, report it."
            }
            Write-Warn "Release $EddiBranch predates signed checksums -- its SHA256SUMS is used unsigned."
            return
        }
        # cosign reports success on stderr too, which Windows PowerShell 5.1 (it runs
        # eddi-fetch.ps1) turns into a terminating error under 'Stop' once redirected:
        # every `eddi update` was refused there. Only for the rest of this function.
        $ErrorActionPreference = 'Continue'
        & cosign verify-blob --bundle $bundleFile `
            --certificate-identity "$($script:ReleaseSignerIdentityPrefix)$EddiBranch" `
            --certificate-oidc-issuer $script:ReleaseSignerIssuer `
            $sumsFile *> $null
        if ($LASTEXITCODE -ne 0) {
            Write-Fail "The SHA256SUMS of release $EddiBranch is not signed by the EDDI release workflow at that tag (cosign verify-blob failed). Nothing was downloaded. Retry later; if it persists, report it."
        }
        Write-Information -MessageData "  SHA256SUMS signature verified: signed by the EDDI release workflow at $EddiBranch"
    }
    finally {
        Remove-Item -Path $sumsFile, $bundleFile -Force -ErrorAction SilentlyContinue
    }
}

function Initialize-ReleaseChecksums {
    if ($script:ReleaseChecksumsLoaded) { return }
    $script:ReleaseChecksumsLoaded = $true
    if ($EddiBranch -notmatch '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$') {
        Write-Warn "Files from '$EddiBranch' are not a release: no checksums to verify them against (TLS only)."
        return
    }
    # A missing asset (404) and a network error end the same way: no checksums,
    # TLS only. Windows PowerShell 5.1 raises an HTTP error status as a terminating
    # error that -ErrorAction SilentlyContinue does not swallow, so the fetch is
    # caught, its reason kept for the warning below, and the install continues.
    $fetchErrors = @()
    $response = $null
    try {
        $response = Invoke-WebRequest -Uri "https://github.com/labsai/EDDI/releases/download/$EddiBranch/SHA256SUMS" -UseBasicParsing -TimeoutSec 20 -ErrorAction Stop
    }
    catch {
        $fetchErrors = @($_)
        Write-Verbose "SHA256SUMS for release $EddiBranch could not be fetched: $($_.Exception.Message)"
    }
    if ($response -and $response.Content) {
        $bytes = if ($response.Content -is [byte[]]) { [byte[]]$response.Content } else { [System.Text.Encoding]::UTF8.GetBytes([string]$response.Content) }
        Confirm-ReleaseChecksumsSignature -Bytes $bytes
        $content = [System.Text.Encoding]::UTF8.GetString($bytes)
        $table = @{}
        foreach ($line in ($content -split "`n")) {
            if ($line -match '^([0-9a-fA-F]{64})\s+\*?(\S+)\s*$') { $table[$Matches[2]] = $Matches[1].ToLowerInvariant() }
        }
        if ($table.Count -gt 0) {
            $script:ReleaseChecksums = $table
            Write-Information -MessageData "  Verifying downloads against the SHA256SUMS of release $EddiBranch"
            return
        }
    }
    # Every release from FirstSignedRelease on publishes the list; without it the
    # downloads would go unchecked, so a missing one is refused, not skipped.
    if ([version]($EddiBranch -replace '-.*$', '') -ge $script:FirstSignedRelease) {
        Write-Fail "Release $EddiBranch should publish SHA256SUMS (every release from $($script:FirstSignedRelease) on does), but it could not be fetched. Nothing was downloaded. Retry later; if it persists, report it."
    }
    if ($fetchErrors.Count -gt 0) {
        $reason = $fetchErrors[0].Exception.Message
        Write-Warn "Release $EddiBranch publishes no SHA256SUMS ($reason) -- downloaded files are verified by TLS only."
    } else {
        Write-Warn "Release $EddiBranch publishes no SHA256SUMS -- downloaded files are verified by TLS only."
    }
}

# The release job also signs the image, by digest. The checksums say nothing about it:
# `labsai/eddi:<tag>` is a mutable tag, and the image is what gets the vault key. With
# cosign on PATH this resolves the tag to a digest, demands the signature of this
# repository's release workflow on that digest and returns <tag>@<digest>, which is
# what then gets pulled. It returns "" when there is nothing to verify against (no
# cosign, a tag that is not a release, a release from before FirstSignedRelease) and
# throws (Write-Fail) otherwise. A release tag must be signed at exactly that tag, and
# `latest` at the release the compose files come from ($RefSource latest-release); with
# files from another ref, at any release tag. `eddi update` runs the same function.
function Get-VerifiedImagePin {
    param([string]$Tag, [string]$RefSource)
    if (-not (Get-Command cosign -ErrorAction SilentlyContinue)) { return "" }
    # cosign and docker report on stderr, which Windows PowerShell 5.1 turns into a
    # terminating error under 'Stop' as soon as it is redirected. Only for this function.
    $ErrorActionPreference = 'Continue'
    $release = ""
    if ($Tag -match '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?\z' -and $Tag -notmatch '-b[0-9]+\z') { $release = $Tag }
    elseif ($Tag -notmatch '^(latest|[0-9]+(\.[0-9]+)?)\z') {
        Write-Warn "The image tag '$Tag' is not a release -- its signature is not checked."
        return ""
    }
    elseif ($RefSource -eq "latest-release") { $release = $EddiBranch }
    if ($release -and [version]($release -replace '-.*$', '') -lt $script:FirstSignedRelease) {
        Write-Warn "Release $release is older than $($script:FirstSignedRelease) -- the signature of its image is not checked."
        return ""
    }
    # `latest` is looked up as the release the files come from: while the next release is
    # being published, Docker Hub's `latest` is already newer than those files.
    $lookup = if ($release) { $release } else { $Tag }
    # Asked over HTTP so that no Docker plugin is needed. It is only a claim: the
    # signature check below decides.
    $digest = ""
    try {
        $token = (Invoke-RestMethod -Uri "https://auth.docker.io/token?service=registry.docker.io&scope=repository:labsai/eddi:pull" -TimeoutSec 20 -ErrorAction Stop).token
        $accept = "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json"
        $response = Invoke-WebRequest -Method Head -Uri "https://registry-1.docker.io/v2/labsai/eddi/manifests/$lookup" -Headers @{ Authorization = "Bearer $token"; Accept = $accept } -UseBasicParsing -TimeoutSec 20 -ErrorAction Stop
        $digest = [string]($response.Headers['Docker-Content-Digest'] | Select-Object -First 1)
    }
    catch { Write-Verbose "labsai/eddi:$lookup could not be looked up: $($_.Exception.Message)" }
    if ($digest -notmatch '^sha256:[0-9a-f]{64}\z') {
        if ($env:EDDI_LOCAL_FILES -eq "true") {
            Write-Warn "Could not look up the image labsai/eddi:$lookup -- its signature is not checked."
            return ""
        }
        Write-Fail "Could not look up the image labsai/eddi:$lookup on Docker Hub to check its signature. Nothing was changed. Check the connection to auth.docker.io and registry-1.docker.io, then retry."
    }
    $identity = if ($release) { @("--certificate-identity", "$($script:ReleaseSignerIdentityPrefix)$release") }
    else { @("--certificate-identity-regexp", '^https://github\.com/labsai/EDDI/\.github/workflows/ci\.yml@refs/tags/[0-9]+\.[0-9]+\.[0-9]+$') }
    & cosign verify @identity --certificate-oidc-issuer $script:ReleaseSignerIssuer "labsai/eddi@$digest" *> $null
    if ($LASTEXITCODE -ne 0) {
        Write-Fail "The image labsai/eddi:$lookup ($digest) is not signed by the EDDI release workflow$(if ($release) { " at $release" }) (cosign verify failed; it needs cosign 3 or later). Nothing was changed. A release being published right now is signed within minutes: retry later; if it persists, report it."
    }
    return "$Tag@$digest"
}

# Downloads a release file to a temporary path beside its target, verifies it
# against the release checksums, and only then moves it into place: a mismatch
# never replaces a file that is already installed. Call Initialize-ReleaseChecksums
# first, outside any try block that lets the install go on: a refused list must end it.
function Save-VerifiedDownload {
    param([string]$Uri, [string]$RelativePath, [string]$Target)
    $temporary = "$Target.download"
    try {
        Invoke-WebRequest -Uri $Uri -OutFile $temporary -UseBasicParsing -ErrorAction Stop
        Confirm-DownloadChecksum -RelativePath $RelativePath -Path $temporary
        # Docker leaves a DIRECTORY at a bind-mount path whose source was missing, and
        # Move-Item would put the file INTO it. Only an EMPTY one is removed; one with
        # files in it is refused and left as it is.
        if (Test-Path -LiteralPath $Target -PathType Container) {
            if (Get-ChildItem -LiteralPath $Target -Force | Select-Object -First 1) {
                Write-Fail "$Target is a directory with files in it where $RelativePath belongs. Nothing was replaced; move its contents away and re-run."
            }
            Remove-Item -LiteralPath $Target -Force
        }
        Move-Item -Path $temporary -Destination $Target -Force
    }
    finally {
        if (Test-Path $temporary) { Remove-Item -Path $temporary -Force -ErrorAction SilentlyContinue }
    }
}

# Refuses a downloaded file whose hash is not the one the release lists.
function Confirm-DownloadChecksum {
    param([string]$RelativePath, [string]$Path)
    if (-not $script:ReleaseChecksums) { return }
    $expected = $script:ReleaseChecksums[$RelativePath]
    if (-not $expected) {
        Write-Warn "$RelativePath is not listed in the SHA256SUMS of release $EddiBranch -- not verified."
        return
    }
    $actual = (Get-FileHash -Path $Path -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -ne $expected) {
        Remove-Item -Path $Path -Force -ErrorAction SilentlyContinue
        Write-Fail "Checksum mismatch for $RelativePath from release $EddiBranch.`n     Expected: $expected`n     Got:      $actual`n     The file was not installed. Retry later; if it persists, report it."
    }
}

# The file beside this script when the caller asked for such files (-Local, or
# EDDI_LOCAL_FILES=true for an offline install or a modified checkout), nothing
# otherwise. A file that merely lies there, in a downloads folder or an old
# checkout, would skip the checksum every download is compared with.
function Get-LocalFileSource([string]$ScriptDir, [string]$RelativePath) {
    if (-not $ScriptDir) { return "" }
    $file = Join-Path -Path $ScriptDir -ChildPath $RelativePath
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { return "" }
    if ($Local -or $env:EDDI_LOCAL_FILES -eq "true") { return $file }
    if (-not $script:LocalFilesNoted) {
        $script:LocalFilesNoted = $true
        Write-Information -MessageData "  Not using $RelativePath from ${ScriptDir}: the installer downloads the released files."
        Write-Information -MessageData "  To install from your own copies instead, set EDDI_LOCAL_FILES=true."
    }
    return ""
}

function Get-ComposeFiles {
    New-Item -ItemType Directory -Force -Path $EddiDir | Out-Null

    # Detect script directory (empty when piped via iwr | iex)
    $ScriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { "" }

    $neededFiles = @()

    if ($Database -eq "postgres") {
        $neededFiles += "docker-compose.postgres-only.yml"
    }
    else {
        $neededFiles += "docker-compose.yml"
    }

    # Local build overlay (overrides image with local build context)
    if ($Local) {
        $repoRoot = if ($ScriptDir) { $ScriptDir } else { Get-Location }
        $localCompose = Join-Path -Path $repoRoot -ChildPath "docker-compose.local.yml"
        $dockerfile = Join-Path -Path $repoRoot -ChildPath "src\main\docker\Dockerfile"
        if (-not (Test-Path $localCompose)) {
            Write-Fail "-Local requires running from the EDDI repo root.`n     Run: cd C:\path\to\EDDI; .\install.ps1 -Local"
        }
        if (-not (Test-Path $dockerfile)) {
            Write-Fail "Dockerfile not found. Run: .\mvnw.cmd package -DskipTests first."
        }
        $script:ComposeFiles += $localCompose
    }

    if ($WithAuth) {
        $neededFiles += "docker-compose.auth.yml"
    }

    if ($WithMonitoring) {
        $neededFiles += "docker-compose.monitoring.yml"
    }

    # Resolve each file: download it, or copy it when local files were asked for. The
    # checksum list is fetched right before the first download, so an install that takes
    # every file from beside the script needs no list and no network for one.
    foreach ($f in $neededFiles) {
        $target = Join-Path -Path $EddiDir -ChildPath $f
        $localFile = Get-LocalFileSource $ScriptDir $f

        if ($localFile) {
            Copy-Item -Path $localFile -Destination $target -Force
            Write-Information -MessageData "  Using local $f ✅"
        }
        else {
            $downloadUrl = "$ComposeBaseUrl/$f"
            Write-Information -MessageData "  Downloading $f... "
            Initialize-ReleaseChecksums
            try {
                Save-VerifiedDownload -Uri $downloadUrl -RelativePath $f -Target $target
                Write-Information -MessageData "✅"
            }
            catch {
                Write-Fail "Failed to download $f.`n     URL: $downloadUrl`n     Error: $($_.Exception.Message)`n     Check your internet connection and that the branch '$EddiBranch' exists.";
            }
        }

        $script:ComposeFiles += $target
    }

    # Download monitoring support files if needed
    if ($WithMonitoring) {
        Write-Information -MessageData ""
        Write-Information -MessageData "  Downloading monitoring configuration..."
        $monitoringComposePath = Join-Path -Path $EddiDir -ChildPath "docker-compose.monitoring.yml"
        $monitoringAssets = Get-MonitoringAssets $monitoringComposePath
        if ($monitoringAssets.Count -eq 0) {
            Write-Fail "docker-compose.monitoring.yml from '$EddiBranch' mounts no monitoring files, which cannot be right. Not continuing with a half-configured monitoring stack."
        }
        foreach ($mf in $monitoringAssets) {
            $mfOptional = $mf.StartsWith('?')
            if ($mfOptional) { $mf = $mf.Substring(1) }
            $mfTarget = Join-Path -Path $EddiDir -ChildPath $mf
            $mfLocalFile = Get-LocalFileSource $ScriptDir $mf
            $mfDir = Split-Path -Path $mfTarget -Parent
            if (-not (Test-Path $mfDir)) { New-Item -ItemType Directory -Force -Path $mfDir | Out-Null }

            if ($mfLocalFile) {
                Copy-Item -Path $mfLocalFile -Destination $mfTarget -Force
            }
            else {
                $mfUrl = "$ComposeBaseUrl/$mf"
                Write-Information -MessageData "  Downloading $mf... "
                Initialize-ReleaseChecksums
                try {
                    Save-VerifiedDownload -Uri $mfUrl -RelativePath $mf -Target $mfTarget
                    Write-Information -MessageData "✅"
                }
                catch {
                    # A provisioning file of a directory mount that this ref does not carry
                    # is skipped with a note; a checksum mismatch is never skipped.
                    # Only a confirmed HTTP 404 counts as "not in this ref": the status comes from
                    # the response of the failed request (PowerShell 7 and Windows PowerShell 5.1
                    # both expose it there); a network error, a timeout or a 5xx has none or
                    # another code and fails like a required file. An existing file is never
                    # removed.
                    $mfStatus = $null
                    if ($_.Exception.Response) { $mfStatus = [int]$_.Exception.Response.StatusCode }
                    if ($mfOptional -and $mfStatus -eq 404) {
                        Write-Information -MessageData "  not in $EddiBranch (HTTP 404), skipped"
                        continue
                    }
                    # Bind-mounted as a FILE by docker-compose.monitoring.yml, so a
                    # missing one is worse than it sounds: Docker creates a
                    # *directory* at the mount path and the Grafana container then
                    # cannot start at all — the mount fails with "Are you trying to
                    # mount a directory onto a file", leaving the container in state
                    # Created and the whole monitoring stack down, not merely
                    # missing one dashboard. Same reasoning as the Keycloak realm
                    # below.
                    #
                    # The list is read from the selected ref's docker-compose.monitoring.yml,
                    # so it is by construction every FILE bind mount of that release; the
                    # files inside its DIRECTORY mounts come from the fixed table in
                    # Get-MonitoringAssets and are optional (handled above).
                    # Only the EMPTY directory Docker leaves behind after a failed
                    # bind mount is removed, and only non-recursively: the installer
                    # does not own a directory with contents, and an existing FILE is
                    # a valid dashboard from an earlier install that
                    # Save-VerifiedDownload never touched. Deleting either would turn
                    # a failed download into a stack that cannot restart.
                    if ((Test-Path $mfTarget -PathType Container) -and -not (Get-ChildItem -Path $mfTarget -Force | Select-Object -First 1)) {
                        Remove-Item -Path $mfTarget -Force -ErrorAction SilentlyContinue
                    }
                    Write-Fail "Failed to download $mf (required for -WithMonitoring).`n     URL: $mfUrl"
                }
            }
        }
    }

    # Download Keycloak realm if auth enabled
    if ($WithAuth) {
        $kcFiles = @("keycloak/eddi-realm.json")
        foreach ($kf in $kcFiles) {
            $kfTarget = Join-Path -Path $EddiDir -ChildPath $kf
            $kfLocalFile = Get-LocalFileSource $ScriptDir $kf
            $kfDir = Split-Path -Path $kfTarget -Parent
            if (-not (Test-Path $kfDir)) { New-Item -ItemType Directory -Force -Path $kfDir | Out-Null }

            if ($kfLocalFile) {
                Copy-Item -Path $kfLocalFile -Destination $kfTarget -Force
                Write-Information -MessageData "  Using local $kf ✅"
            }
            else {
                $kfUrl = "$ComposeBaseUrl/$kf"
                Write-Information -MessageData "  Downloading $kf... "
                Initialize-ReleaseChecksums
                try {
                    Save-VerifiedDownload -Uri $kfUrl -RelativePath $kf -Target $kfTarget
                    Write-Information -MessageData "✅"
                }
                catch {
                    Write-Fail "Failed to download $kf (required for Keycloak).`n     URL: $kfUrl"
                }
            }
        }
    }

    Resolve-MongoRootCredential (Join-Path -Path $EddiDir -ChildPath "docker-compose.yml")

    # Save config for CLI wrapper (vault key NOT stored here -- it's in .env only)
    $configPath = Join-Path -Path $EddiDir -ChildPath ".eddi-config"
    # Both sensitive files exist owner-only BEFORE a byte is written (as install.sh
    # does with `install -m 600`): written under the default umask and chmod-ed
    # afterwards, the vault master key sat world/group-readable on a multi-user
    # Linux or macOS host for the length of the run.
    Initialize-SensitiveFile $configPath
    @"
COMPOSE_FILES=$($ComposeFiles -join " ")
EDDI_PORT=$EddiPort
EDDI_HTTPS_PORT=$EddiHttpsPort
EDDI_BRANCH=$EddiBranch
EDDI_BRANCH_SOURCE=$EddiBranchSource
"@ | Set-Content -Path $configPath

    # Write .env file for docker compose variable substitution
    $vaultKeyValue = Get-VaultKeyEnvValue
    $envContent = @"
# EDDI environment - generated by installer
# WARNING: The vault master key encrypts all stored API keys.
#          If you lose this key, encrypted secrets are UNRECOVERABLE.
EDDI_VAULT_MASTER_KEY=$vaultKeyValue
EDDI_DATASTORE_TYPE=$Database
EDDI_PORT=$EddiPort
EDDI_HTTPS_PORT=$EddiHttpsPort
EDDI_VERSION=$EddiVersion
"@
    $envPath = Join-Path -Path $EddiDir -ChildPath ".env"
    Initialize-SensitiveFile $envPath
    $envContent | Set-Content -Path $envPath

    # Host ports for the containers the selected compose files publish. Only the
    # components that are part of this install get a line -- a stale
    # KEYCLOAK_PORT would otherwise outlive the overlay that used it.
    $publishedPorts = [ordered]@{}
    if ($MongoPort) { $publishedPorts["MONGO_PORT"] = $MongoPort }
    if ($WithAuth) { $publishedPorts["KEYCLOAK_PORT"] = $KeycloakPort }
    # The admin passwords are written whenever one is known, not only when this
    # run selected the overlay -- see Resolve-StackCredential. Without them the
    # overlays fall back to their loopback-only admin/admin dev default.
    # Single-quoted: compose reads the value literally.
    if ($KeycloakAdminSecret) {
        $publishedPorts["KC_BOOTSTRAP_ADMIN_USERNAME"] = "'$(if ($KeycloakAdminUser) { $KeycloakAdminUser } else { 'admin' })'"
        $publishedPorts["KC_BOOTSTRAP_ADMIN_PASSWORD"] = "'$KeycloakAdminSecret'"
    }
    if ($GrafanaAdminSecret) {
        $publishedPorts["GRAFANA_ADMIN_USER"] = "'$(if ($GrafanaAdminUser) { $GrafanaAdminUser } else { 'admin' })'"
        $publishedPorts["GRAFANA_ADMIN_PASSWORD"] = "'$GrafanaAdminSecret'"
    }
    # Required by docker-compose.postgres-only.yml; written whenever one is known
    # so a later switch back to PostgreSQL finds the volume's password.
    if ($script:PostgresSecret) {
        $publishedPorts["POSTGRES_PASSWORD"] = "'$($script:PostgresSecret)'"
    }
    # MongoDB's root login (see Resolve-MongoRootCredential); kept across a switch to
    # PostgreSQL and back, like the password above.
    if ($script:MongoRootUser) { $publishedPorts["MONGO_INITDB_ROOT_USERNAME"] = "'$($script:MongoRootUser)'" }
    elseif ($script:MongoRootUserStored) { $publishedPorts["MONGO_INITDB_ROOT_USERNAME"] = $script:MongoRootUserStored }
    if ($script:MongoRootSecret) { $publishedPorts["MONGO_INITDB_ROOT_PASSWORD"] = "'$($script:MongoRootSecret)'" }
    elseif ($script:MongoRootSecretStored) { $publishedPorts["MONGO_INITDB_ROOT_PASSWORD"] = $script:MongoRootSecretStored }
    # EDDI's MongoDB user password (see Resolve-StackCredential): written only when
    # one is known, so an existing install without one keeps its root-password fallback.
    if ($script:MongoAppSecret) {
        $publishedPorts["MONGO_APP_PASSWORD"] = "'$($script:MongoAppSecret)'"
    }
    if ($WithMonitoring) {
        $publishedPorts["GRAFANA_PORT"] = $GrafanaPort
        $publishedPorts["PROMETHEUS_PORT"] = $PrometheusPort
        $publishedPorts["JAEGER_PORT"] = $JaegerPort
        $publishedPorts["OTLP_GRPC_PORT"] = $OtlpGrpcPort
        $publishedPorts["OTLP_HTTP_PORT"] = $OtlpHttpPort
    }
    foreach ($key in $publishedPorts.Keys) {
        Add-Content -Path $envPath -Value "$key=$($publishedPorts[$key])"
    }

    # Restrict sensitive file permissions -- remove broad read access but keep SYSTEM/Admins
    foreach ($securePath in @($envPath, $configPath)) {
        Protect-SensitiveFile $securePath
    }
}

# -- Install folder permissions ---------------------------
#
# The install folder holds eddi.cmd, eddi-fetch.ps1 and the compose files, which
# the installing user runs later, and it goes on that user's PATH. Whoever can
# write there can run programs as that user. Inside the profile it is private
# anyway; a folder such as C:\eddi inherits change rights for every account.
#
# Accounts are compared by SID, never by name: Windows translates group names.

# The accounts that may hold rights in the install folder: the current user,
# SYSTEM and Administrators.
function Get-TrustedSid {
    return @([System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value, 'S-1-5-18', 'S-1-5-32-544')
}

# Accounts that administer the machine anyway: the trusted ones, TrustedInstaller,
# the built-in Administrator and Domain Admins.
function Test-AdministrativeSid([string]$Sid) {
    return ((Get-TrustedSid) -contains $Sid) -or
        $Sid -eq 'S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464' -or
        $Sid -match '^S-1-5-21-[\d-]+-(500|512)\z'
}

# Owner and access rules of a file or folder.
function Get-PathSecurity([string]$Path) {
    $sections = [System.Security.AccessControl.AccessControlSections]'Access, Owner'
    if (Test-Path -LiteralPath $Path -PathType Container) {
        return New-Object System.Security.AccessControl.DirectorySecurity($Path, $sections)
    }
    return New-Object System.Security.AccessControl.FileSecurity($Path, $sections)
}

# The rules that let anybody else in. Not counted: CREATOR OWNER and OWNER RIGHTS
# (they mean the owner, who is checked separately) and S-1-15 application
# containers (they never add rights the running user does not have).
function Get-UntrustedRule($Security) {
    $trusted = Get-TrustedSid
    return @($Security.GetAccessRules($true, $true, [System.Security.Principal.SecurityIdentifier]) | Where-Object {
            $_.AccessControlType -eq 'Allow' -and $trusted -notcontains $_.IdentityReference.Value -and
            $_.IdentityReference.Value -notmatch '^S-1-(3-0|3-4|15-.*)\z'
        })
}

# Where a junction or symbolic link points to; empty for anything else, cloud
# storage placeholders (OneDrive) included.
function Get-LinkTarget([string]$Path) {
    $item = Get-Item -LiteralPath $Path -Force
    if ($item.LinkType -notin @('Junction', 'SymbolicLink')) { return "" }
    $target = [string](@($item.Target)[0])
    if (-not [System.IO.Path]::IsPathRooted($target)) {
        $target = Join-Path -Path (Split-Path -Path $Path -Parent) -ChildPath $target
    }
    return [System.IO.Path]::GetFullPath($target)
}

# Why a folder above the install folder makes it unsafe, or nothing. Whoever can
# delete or take over a parent can replace the whole install folder, whatever its
# own permissions are.
function Get-ParentFolderProblem([string]$Folder) {
    $me = (Get-TrustedSid)[0]
    $queue = New-Object System.Collections.Queue
    $queue.Enqueue((Split-Path -Path $Folder -Parent))
    $steps = 0
    while ($queue.Count -gt 0 -and $steps -lt 100) {
        $steps++
        $path = [string]$queue.Dequeue()
        if (-not $path) { continue }
        $parent = Split-Path -Path $path -Parent
        if ($parent) { $queue.Enqueue($parent) }
        # A folder that does not exist yet is created private further down.
        if (-not (Test-Path -LiteralPath $path)) { continue }
        $linkTarget = Get-LinkTarget $path
        if ($linkTarget) { $queue.Enqueue($linkTarget) }

        $security = Get-PathSecurity $path
        $owner = $security.GetOwner([System.Security.Principal.SecurityIdentifier]).Value
        if (-not (Test-AdministrativeSid $owner)) {
            return ("The folder $path belongs to another account ($(Get-AccountName $owner)), which could replace the install folder inside it.`n" +
                "     An administrator can take it over, in PowerShell opened with 'Run as administrator':`n" +
                "       icacls `"$path`" /setowner `"*S-1-5-32-544`"")
        }
        # ChangePermissions, TakeOwnership, DeleteSubdirectoriesAndFiles, generic all.
        # Delete counts too, except on a drive or share, which nobody can delete or rename.
        $dangerous = 0x40000 -bor 0x80000 -bor 0x40 -bor 0x10000000
        if ($parent) { $dangerous = $dangerous -bor 0x10000 }
        $sids = @(Get-UntrustedRule $security | Where-Object {
                # Inherit-only rules apply to what is below, not to this folder.
                -not ($_.PropagationFlags -band [System.Security.AccessControl.PropagationFlags]::InheritOnly) -and
                ([int]$_.FileSystemRights -band $dangerous) -and -not (Test-AdministrativeSid $_.IdentityReference.Value)
            } | ForEach-Object { $_.IdentityReference.Value } | Select-Object -Unique)
        if ($sids.Count -gt 0) {
            $names = ($sids | ForEach-Object { Get-AccountName $_ }) -join ", "
            $remove = ($sids | ForEach-Object { "`"*$_`"" }) -join " "
            return ("Other accounts on this machine ($names) can rename or delete the folder $path, and with it the install folder inside it.`n" +
                "     To keep this location, take that right away from them (this affects everything in $path):`n" +
                "       icacls `"$path`" /inheritance:d`n" +
                "       icacls `"$path`" /grant `"*${me}:(OI)(CI)F`"`n" +
                "       icacls `"$path`" /remove:g $remove")
        }
    }
    return ""
}

# A readable name for a message; the SID itself when it has none.
function Get-AccountName([string]$Sid) {
    try { return (New-Object System.Security.Principal.SecurityIdentifier($Sid)).Translate([System.Security.Principal.NTAccount]).Value }
    catch { return $Sid }
}

# What the folder and the installer's content in it look like (what lies directly in
# it, and everything in docs and keycloak), without changing anything and without
# following links. Anything deeper is not EDDI's: -EddiDir may be a home folder.
function Get-InstallFolderState([string]$Folder) {
    $state = @{ Items = @(); Links = @(); Foreign = @(); Exposed = $false; Writable = $false }
    # WriteData, AppendData, Delete, DeleteSubdirectoriesAndFiles, ChangePermissions,
    # TakeOwnership and the generic write rights.
    $write = 0x2 -bor 0x4 -bor 0x10000 -bor 0x40 -bor 0x40000 -bor 0x80000 -bor 0x10000000 -bor 0x40000000
    $queue = New-Object System.Collections.Queue
    $queue.Enqueue($Folder)
    while ($queue.Count -gt 0) {
        $path = [string]$queue.Dequeue()
        if ($path -ne $Folder) { $state.Items += $path }
        if (Get-LinkTarget $path) { $state.Links += $path; continue }
        $security = Get-PathSecurity $path
        $owner = $security.GetOwner([System.Security.Principal.SecurityIdentifier]).Value
        if (-not (Test-AdministrativeSid $owner)) { $state.Foreign += $path; $state.ForeignOwner = $owner }
        foreach ($rule in (Get-UntrustedRule $security)) {
            $state.Exposed = $true
            if ([int]$rule.FileSystemRights -band $write) { $state.Writable = $true }
        }
        $relative = $path.Substring($Folder.Length)
        if ((-not $relative -or $relative -match '^\\(docs|keycloak)(\\|\z)') -and (Test-Path -LiteralPath $path -PathType Container)) {
            Get-ChildItem -LiteralPath $path -Force | ForEach-Object { $queue.Enqueue($_.FullName) }
        }
    }
    return $state
}

# A security descriptor that lets the trusted accounts in and nobody else, and
# takes nothing from the parent folder. Built from scratch, so it writes only the
# access rules: that needs no more than the owner of the file has.
function Get-OwnerOnlySecurity([bool]$Folder) {
    if ($Folder) {
        $security = New-Object System.Security.AccessControl.DirectorySecurity
        $inherit = [System.Security.AccessControl.InheritanceFlags]'ContainerInherit, ObjectInherit'
    }
    else {
        $security = New-Object System.Security.AccessControl.FileSecurity
        $inherit = [System.Security.AccessControl.InheritanceFlags]::None
    }
    $security.SetAccessRuleProtection($true, $false)
    foreach ($sid in (Get-TrustedSid | Select-Object -Unique)) {
        $security.AddAccessRule((New-Object System.Security.AccessControl.FileSystemAccessRule(
                    (New-Object System.Security.Principal.SecurityIdentifier($sid)), 'FullControl', $inherit, 'None', 'Allow')))
    }
    return $security
}

# Writes access rules to a file or folder; Windows PowerShell 5.1 and PowerShell 7
# offer the call in different places.
function Set-PathSecurity {
    [CmdletBinding(SupportsShouldProcess)]
    param([string]$Path, $Security)
    if (-not $PSCmdlet.ShouldProcess($Path, "Set who can open and change it")) { return }
    $item = Get-Item -LiteralPath $Path -Force
    if ($item.PSObject.Methods['SetAccessControl']) { $item.SetAccessControl($Security) }
    else { [System.IO.FileSystemAclExtensions]::SetAccessControl($item, $Security) }
}

# Creates a folder, and any missing folder above it, private from the start.
function New-PrivateFolder {
    [CmdletBinding(SupportsShouldProcess)]
    param([string]$Folder)
    if (-not $PSCmdlet.ShouldProcess($Folder, "Create the folder, private from the start")) { return }
    $parent = Split-Path -Path $Folder -Parent
    if ($parent -and -not (Test-Path -LiteralPath $parent)) { New-PrivateFolder $parent }
    $security = Get-OwnerOnlySecurity $true
    $directory = New-Object System.IO.DirectoryInfo($Folder)
    if ($directory.PSObject.Methods['SetAccessControl']) { [System.IO.Directory]::CreateDirectory($Folder, $security) | Out-Null }
    else { [System.IO.FileSystemAclExtensions]::Create($directory, $security) }
}

# The part of Protect-InstallDirectory for pwsh on Linux and macOS. As install.sh: the
# folder and EDDI's own files in it lose write access for others, and a folder above
# it that another account controls is reported.
function Protect-UnixInstallDirectory {
    $own = @($EddiDir) + @(Get-ChildItem -LiteralPath $EddiDir -Force | Where-Object {
                -not $_.LinkType -and $_.Name -match '^(\.env|\.eddi-config|eddi.*|first-login\.txt|docker-compose.*\.yml|docs)\z'
            } | ForEach-Object { $_.FullName })
    foreach ($name in @("docs/monitoring", "keycloak")) {
        $path = Join-Path -Path $EddiDir -ChildPath $name
        if ((Test-Path -LiteralPath $path) -and -not (Get-Item -LiteralPath $path -Force).LinkType) {
            $own += @(& find $path ! -type l)
        }
    }
    $foreign = @(& find -H @own -maxdepth 0 ! -user (& id -u) ! -user 0) | Select-Object -First 3
    if ($foreign) {
        Write-Fail "These files in the install folder belong to another account, so EDDI cannot rely on them: $($foreign -join ', '). Nothing was changed. If they are yours, take them over (sudo chown -R `"`$(id -un)`" `"$EddiDir`"), or choose another folder with -EddiDir."
    }
    $open = @(& find -H @own -maxdepth 0 -perm -0002)
    & chmod go-w @own 2>$null
    $left = @(& find -H @own -maxdepth 0 "(" -perm -0002 -o -perm -0020 ")") | Select-Object -First 3
    if ($left) {
        Write-Warn "Other accounts can still change these: $($left -join ', '). On a shared machine use a folder in your home (-EddiDir), or run:  sudo chmod -R go-w `"$EddiDir`""
        return
    }
    if ($open.Count -gt 0) {
        Write-Warn "Until now every account could change files in $EddiDir; now only yours can. Please look through .env, every docker-compose file, the eddi script, docs and keycloak there for anything you did not put in."
    }
    # The path as given, and the place its links lead to.
    foreach ($start in @((Resolve-Path -LiteralPath $EddiDir).ProviderPath, (& sh -c 'cd -P "$1" && pwd -P' sh $EddiDir))) {
        $path = $start
        while ($path) {
            if (& find $path -maxdepth 0 "(" ! -user (& id -u) ! -user 0 -o ! -type l -perm -0002 ! -perm -1000 ")") {
                Write-Warn "Another account can change $path, and so put another folder in place of the install folder. On a shared machine use a folder in your home (-EddiDir)."
                return
            }
            $path = Split-Path -Path $path -Parent
        }
    }
    $script:InstallDirProtected = $true
}

# Makes sure only this user and the machine's administrators can change the
# install folder. It creates a missing folder private and repairs an existing one
# that is open to others; it stops, before changing anything, where it cannot be
# sure that repairing is right. A private folder is left exactly as it is.
function Protect-InstallDirectory {
    [CmdletBinding(SupportsShouldProcess)]
    param()
    if (-not $IsWindows -and $null -ne $IsWindows) {
        # pwsh on Linux and macOS: as install.sh does.
        if (-not $PSCmdlet.ShouldProcess($EddiDir, "Create the folder and allow only its owner to change it")) { return }
        $script:InstallDirProtected = $false
        New-Item -ItemType Directory -Force -Path $EddiDir | Out-Null
        & test -O $EddiDir
        if ($LASTEXITCODE -ne 0) {
            Write-Fail "The install folder $EddiDir belongs to another account. Take it over (sudo chown -R `"`$(id -un)`" `"$EddiDir`"), or choose another folder with -EddiDir."
        }
        Protect-UnixInstallDirectory
        return
    }

    # "C:" alone would mean the current folder on that drive.
    $wanted = if ($EddiDir -match '^[A-Za-z]:\z') { "$EddiDir\" } else { $EddiDir }
    $folder = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($wanted).TrimEnd('\')
    $elsewhere = "     Or install somewhere else, for example:  .\install.ps1 -EddiDir `"`$HOME\.eddi`""
    if ($folder -eq [System.IO.Path]::GetPathRoot("$folder\").TrimEnd('\')) {
        Write-Fail "The install folder cannot be a whole drive ($folder). Choose a folder on it, for example:  .\install.ps1 -EddiDir `"$folder\eddi`""
    }
    $me = (Get-TrustedSid)[0]
    # /reset first: /grant:r replaces only the rules of the accounts it names.
    $private = "icacls `"$folder`" /reset`n" +
        "       icacls `"$folder`" /inheritance:r /grant:r `"*${me}:(OI)(CI)F`" `"*S-1-5-18:(OI)(CI)F`" `"*S-1-5-32-544:(OI)(CI)F`"`n" +
        "       icacls `"$folder\*`" /reset /T"

    # Every check comes first; nothing is changed until all of them passed.
    $exists = Test-Path -LiteralPath $folder
    $state = $null
    if ($exists) {
        if (-not (Test-Path -LiteralPath $folder -PathType Container)) {
            Write-Fail "$folder is a file, not a folder. Choose another install folder with -EddiDir."
        }
        $target = Get-LinkTarget $folder
        if ($target) {
            Write-Fail "The install folder $folder is a link. Nothing was changed. Name the folder it points to:  .\install.ps1 -EddiDir `"$target`""
        }
        $state = Get-InstallFolderState $folder
        # In a private folder a link is the user's own.
        if ($state.Exposed -and $state.Links.Count -gt 0) {
            Write-Fail ("The install folder is open to other accounts and contains links to other places ($(($state.Links | Select-Object -First 3) -join ', ')). Nothing was changed.`n" +
                "     Remove the link (this keeps what it points to) and re-run the installer:`n" +
                "       cmd /c rmdir `"$($state.Links[0])`"`n$elsewhere")
        }
        if ($state.Foreign.Count -gt 0) {
            Write-Fail ("Another account ($(Get-AccountName $state.ForeignOwner)) owns $(($state.Foreign | Select-Object -First 3) -join ', '), so EDDI cannot rely on what is in the install folder. Nothing was changed.`n" +
                "     If the content is yours, take it over in PowerShell opened with 'Run as administrator', then re-run the installer:`n" +
                "       icacls `"$folder`" /setowner `"*S-1-5-32-544`" /T /C`n$elsewhere")
        }
        # Only a folder that is EDDI's own is changed: somebody's tools folder may be shared on purpose.
        $installed = (Test-Path -LiteralPath (Join-Path $folder ".eddi-config")) -or (Test-Path -LiteralPath (Join-Path $folder "eddi.cmd"))
        if ($state.Exposed -and $state.Items.Count -gt 0 -and -not $installed) {
            Write-Fail ("The folder $folder is open to other accounts on this machine and holds files that are not from EDDI. Nothing was changed.`n" +
                "     Install into a folder of its own, for example:  .\install.ps1 -EddiDir `"`$HOME\.eddi`"`n" +
                "     Or make this folder private (this affects everything in it) and re-run the installer:`n" +
                "       $private")
        }
    }
    $problem = Get-ParentFolderProblem $folder
    if ($problem) { Write-Fail "$problem`n     Then re-run the installer. Nothing was changed.`n$elsewhere" }
    if ($exists -and -not $state.Exposed) { return }
    if (-not $PSCmdlet.ShouldProcess($folder, "Allow only this user, SYSTEM and Administrators")) { return }

    try {
        if ($exists) {
            Set-PathSecurity $folder (Get-OwnerOnlySecurity $true)
            foreach ($item in $state.Items) {
                # Empty and unprotected: the item takes the folder's rules, and only those.
                $inherited = if (Test-Path -LiteralPath $item -PathType Container) { New-Object System.Security.AccessControl.DirectorySecurity }
                else { New-Object System.Security.AccessControl.FileSecurity }
                $inherited.SetAccessRuleProtection($false, $false)
                Set-PathSecurity $item $inherited
            }
        }
        else { New-PrivateFolder $folder }
        # Looked at again: something may have been added before the folder was closed.
        $after = Get-InstallFolderState $folder
        if ($after.Exposed -or $after.Links.Count -gt 0 -or $after.Foreign.Count -gt 0) {
            throw "the folder changed while it was being protected"
        }
    }
    catch {
        Write-Fail ("Could not make the install folder $folder private ($($_.Exception.Message)).`n" +
            "     Run this in PowerShell opened with 'Run as administrator', then re-run the installer:`n" +
            "       $private`n$elsewhere")
    }
    foreach ($name in @(".env", ".eddi-config", "first-login.txt")) {
        $file = Join-Path -Path $folder -ChildPath $name
        if (Test-Path -LiteralPath $file -PathType Leaf) { Protect-SensitiveFile $file }
    }
    if ($exists) { Write-Ok "Install folder made private: only you and the administrators of this machine can open $folder" }
    if ($exists -and $state.Writable) {
        # An install writes its own scripts again; the repair mode does not.
        $names = if ($RepairPermissions) { '^(eddi.*\.(cmd|ps1)|\.env|docker-compose\..*|docs|keycloak)$' } else { '^(\.env|docker-compose\..*|docs|keycloak)$' }
        $review = @(Get-ChildItem -LiteralPath $folder -Force | Where-Object { $_.Name -match $names } | ForEach-Object { $_.Name })
        if ($review.Count -gt 0) {
            $scripts = if ($RepairPermissions) { "" } else { " The installer writes its own scripts again;" }
            Write-Warn ("Until now other accounts could change files in $folder.$scripts`n" +
                "     please look through these yourself for anything you did not put there: $($review -join ', ')")
        }
    }
}

# Creates (or empties) a file that is owner-only from the start, so a secret
# written to it afterwards is never readable by anyone else, not even briefly.
# pwsh on Linux/macOS: `install -m 600`, falling back to create + chmod 600 while
# the file is still empty. Windows: the file is created empty, then its ACL is
# restricted exactly as Protect-SensitiveFile does.
function Initialize-SensitiveFile([string]$SecurePath) {
    # -WhatIf: the Set-Content / Add-Content calls that would fill the file skip their
    # writes, so creating or emptying it here would erase the saved vault key and
    # admin passwords and put nothing back. Same decision as those writes: none.
    if ($WhatIfPreference) {
        Write-Information -MessageData "What if: would create or empty $SecurePath (owner-only) before writing it"
        return
    }
    if (Test-Path -LiteralPath $SecurePath -PathType Leaf) {
        # A re-run: restrict the EXISTING file first and empty it only once that worked. On
        # Windows, write access and the right to change the ACL are separate; emptying first
        # and failing to protect would leave an empty .env and lose the vault master key.
        Protect-SensitiveFile $SecurePath
        [System.IO.File]::WriteAllBytes($SecurePath, [byte[]]@())
        return
    }
    if (-not $IsWindows -and $null -ne $IsWindows) {
        & install -m 600 /dev/null $SecurePath 2>$null
        if ($LASTEXITCODE -ne 0) {
            [System.IO.File]::WriteAllBytes($SecurePath, [byte[]]@())
            & chmod 600 $SecurePath 2>$null
            if ($LASTEXITCODE -ne 0) {
                Write-Fail "Could not restrict $SecurePath to its owner (chmod 600 failed). It will hold the vault master key and admin passwords, so the install stops here. Use an install directory on a filesystem that supports POSIX permissions."
            }
        }
        return
    }
    [System.IO.File]::WriteAllBytes($SecurePath, [byte[]]@())
    Protect-SensitiveFile $SecurePath
}

# Owner-only access to a file holding secrets. On Windows: full control for the
# current user, SYSTEM and Administrators, and nothing for anybody else. Elsewhere (pwsh on Linux/macOS): chmod 600.
function Protect-SensitiveFile([string]$SecurePath) {
    # -WhatIf writes no secret (see Initialize-SensitiveFile), and on a fresh install
    # the file does not even exist yet: nothing to restrict.
    if ($WhatIfPreference) { return }
    if (-not $IsWindows -and $null -ne $IsWindows) {
        & chmod 600 $SecurePath 2>$null
        # A mount without POSIX modes (some network and Windows-backed shares) accepts
        # the call and changes nothing, or refuses it: either way the file would stay
        # readable by others, and it holds the vault key and the admin passwords.
        if ($LASTEXITCODE -ne 0) {
            Write-Fail "Could not restrict $SecurePath to its owner (chmod 600 failed). It holds the vault master key and admin passwords, so the install stops here. Use an install directory on a filesystem that supports POSIX permissions."
        }
        return
    }
    try {
        # Fresh rules rather than edited ones: whatever the file allowed before, by any
        # name or language, is gone, and nothing is inherited.
        Set-PathSecurity $SecurePath (Get-OwnerOnlySecurity $false)
        if ((Get-UntrustedRule (Get-PathSecurity $SecurePath)).Count -gt 0) { throw "other accounts still have access" }
    }
    catch {
        # A hard stop, not a warning. The file holds the vault master key and the
        # admin passwords; a warning scrolled past and the installer went on to
        # start the stack with those readable by every account on the machine.
        $leaf = Split-Path $SecurePath -Leaf
        Write-Fail ("Could not restrict permissions on $leaf ($($_.Exception.Message)).`n" +
            "     This file holds the vault master key and admin passwords, so the installer`n" +
            "     will not continue while other accounts on this machine can read it.`n" +
            "     Fix it, then re-run the installer:`n" +
            "       icacls `"$SecurePath`" /reset`n" +
            "       icacls `"$SecurePath`" /inheritance:r /grant:r `"*$((Get-TrustedSid)[0]):F`" `"*S-1-5-18:F`" `"*S-1-5-32-544:F`"`n" +
            "     (or, in Explorer: Properties > Security > Advanced > Disable inheritance,`n" +
            "     then remove every entry but yours, SYSTEM and Administrators). If the file`n" +
            "     lives on a filesystem without ACLs (FAT, exFAT, some network shares), move`n" +
            "     the install directory to an NTFS volume (-EddiDir).")
    }
}

# -- Start containers -------------------------------------

function Start-Eddi {
    [CmdletBinding(SupportsShouldProcess)]
    param()
    if (-not $PSCmdlet.ShouldProcess("EDDI", "Start Containers")) { return }
    Write-Section "Starting EDDI"

    # Export port env vars so docker-compose variable substitution picks them up
    # Note: vault key is NOT exported -- it's read from --env-file only
    $env:EDDI_PORT = $EddiPort
    $env:EDDI_HTTPS_PORT = $EddiHttpsPort

    if ($Local) {
        Write-Information -MessageData "  Building local Docker image..."
        Write-Information -MessageData ""
        $envFile = Join-Path -Path $EddiDir -ChildPath ".env"
        $buildArgs = @("compose", "--env-file", $envFile) + ($ComposeFiles | ForEach-Object { @("-f", $_) }) + @("build")
        & docker @buildArgs
        if ($LASTEXITCODE -eq 0) {
            Write-Information -MessageData ""
            Write-Ok "Local image built"
        }
        else {
            Write-Fail "Failed to build local image.`n     Make sure you ran: .\mvnw.cmd package -DskipTests"
        }
    }
    else {
        Write-Information -MessageData "  Pulling images (this may take a minute)..."
        Write-Information -MessageData ""
        $envFile = Join-Path -Path $EddiDir -ChildPath ".env"
        $pullArgs = @("compose", "--env-file", $envFile) + ($ComposeFiles | ForEach-Object { @("-f", $_) }) + @("pull")
        if ($script:ImagePin) {
            # EDDI's image by the digest Get-VerifiedImagePin checked; it then gets the tag
            # the compose files name, so this and every later start runs that image.
            $pinnedTag, $pinnedDigest = $script:ImagePin -split '@', 2
            $previousVersion = $env:EDDI_VERSION
            try {
                $env:EDDI_VERSION = $script:ImagePin
                & docker @pullArgs
            }
            finally { $env:EDDI_VERSION = $previousVersion }
            if ($LASTEXITCODE -eq 0) { & docker tag "labsai/eddi@$pinnedDigest" "labsai/eddi:$pinnedTag" }
        }
        else {
            & docker @pullArgs
        }
        if ($LASTEXITCODE -eq 0) {
            Write-Information -MessageData ""
            Write-Ok "Images pulled"
        }
        elseif ($env:EDDI_LOCAL_FILES -eq "true" -and -not $script:ImagePin) {
            Write-Warn "Could not pull the images; starting with the ones already on this machine."
        }
        else {
            Write-Fail "Failed to pull images. Check internet and disk space."
        }
    }

    Write-Information -MessageData "  Starting containers...   "
    $envFile = Join-Path -Path $EddiDir -ChildPath ".env"
    $upArgs = @("compose", "--env-file", $envFile) + ($ComposeFiles | ForEach-Object { @("-f", $_) }) + @("up", "-d")
    & docker @upArgs
    if ($LASTEXITCODE -eq 0) {
        Write-Information -MessageData "✅"
        $script:ContainersStarted = $true
    }
    else {
        Write-Fail "Failed to start containers.`n     If the error above says 'ports are not available', another process holds`n     one of EDDI's ports -- re-run with e.g. -EddiPort 7071 -MongoPort 27018.`n     If it mentions orphan containers, a previous install left some behind:`n       docker compose -p $(Get-ComposeProjectName) down --remove-orphans`n     If it names mongodb-app-user or bind-guard, that container's log says why:`n       docker compose -p $(Get-ComposeProjectName) logs mongodb-app-user bind-guard"
    }
}

# -- Health check -----------------------------------------

function Wait-ForReady {
    # Keycloak can take 60-90s to start; EDDI won't start until it's healthy
    $maxWait = 120
    $elapsed = 0
    Write-Information -MessageData "  Health check             "

    while ($elapsed -lt $maxWait) {
        try {
            Invoke-RestMethod -Uri "http://localhost:${EddiPort}/q/health/ready" -TimeoutSec 2 -ErrorAction Stop | Out-Null
            Write-Information -MessageData "✅ ready in ${elapsed}s"
            $script:Healthy = $true
            return
        }
        catch {
            Start-Sleep -Seconds 2
            $elapsed += 2
            Write-Information -MessageData "."
        }
    }

    Write-Information -MessageData "timeout"
    Write-Information -MessageData ""
    Write-Information -MessageData "  EDDI didn't become ready in ${maxWait}s."
    Write-Information -MessageData "  Check logs:"
    Write-Information -MessageData "    eddi logs eddi"
    Write-Information -MessageData "    eddi logs"
    Write-Information -MessageData ""
    Write-Information -MessageData "  Containers left running for inspection."
    # Mark healthy to prevent catch block from tearing down containers
    # (we explicitly told the user containers are left running)
    $script:Healthy = $true
    exit 1
}

# -- Post-start credentials -------------------------------

# Returns a master-realm admin token, or $null. Tries KC_BOOTSTRAP_ADMIN_PASSWORD
# first. A keycloak-data volume from before the compose file stopped hard-coding
# admin/admin still answers to that — Keycloak reads the bootstrap password only
# when it first creates the master realm — so it is tried next and, when it
# works, rotated to KC_BOOTSTRAP_ADMIN_PASSWORD so .env tells the truth.
function Connect-KeycloakAdmin([string]$KcBase) {
    if (-not (Test-ComposeServiceRunning "keycloak" ([uri]$KcBase).Port)) {
        Write-Warn "No running keycloak container found -- not sending Keycloak admin credentials to $KcBase."
        return $null
    }
    $tokenUri = "$KcBase/realms/master/protocol/openid-connect/token"
    $user = if ($KeycloakAdminUser) { $KeycloakAdminUser } else { "admin" }
    try {
        $body = @{ client_id = "admin-cli"; grant_type = "password"; username = $user; password = $KeycloakAdminSecret }
        return (Invoke-LocalRestMethod -Method Post -Uri $tokenUri -Body $body -TimeoutSec 10 -ErrorAction Stop).access_token
    } catch {
        Write-Verbose "Keycloak admin login with KC_BOOTSTRAP_ADMIN_PASSWORD failed: $($_.Exception.Message)"
    }
    if ($user -ne "admin" -or $KeycloakAdminSecret -eq "admin") { return $null }

    try {
        $legacy = @{ client_id = "admin-cli"; grant_type = "password"; username = "admin"; password = "admin" }
        $token = (Invoke-LocalRestMethod -Method Post -Uri $tokenUri -Body $legacy -TimeoutSec 10 -ErrorAction Stop).access_token
    } catch {
        return $null
    }
    try {
        $headers = @{ Authorization = "Bearer $token" }
        $admin = @(Invoke-LocalRestMethod -Uri "$KcBase/admin/realms/master/users?username=admin&exact=true" -Headers $headers -ErrorAction Stop | Write-Output)[0]
        $reset = @{ type = "password"; value = $KeycloakAdminSecret; temporary = $false } | ConvertTo-Json
        Invoke-LocalRestMethod -Method Put -Uri "$KcBase/admin/realms/master/users/$($admin.id)/reset-password" -Headers $headers -Body $reset -ContentType "application/json" -ErrorAction Stop | Out-Null
        $script:KcAdminRotated = $true
        Write-Warn "Keycloak still had the old admin/admin console login -- changed it to KC_BOOTSTRAP_ADMIN_PASSWORD in $EddiDir\.env"
    } catch {
        Write-Warn "Keycloak still accepts admin/admin and it could not be changed ($($_.Exception.Message)). Change it in the admin console: master realm -> Users -> admin -> Credentials."
    }
    return $token
}

# Gives realm accounts a first, ONE-TIME password so a fresh -WithAuth install
# can be logged into: the realm seeds every account with its roles and no
# credential. `eddi` always; `viewer` and `user` only with -DemoUsers. An
# account that already has a password is never touched.
function Set-FirstLoginPassword {
    [CmdletBinding(SupportsShouldProcess)]
    param()
    if (-not $WithAuth) { return }
    if (-not $PSCmdlet.ShouldProcess("Keycloak realm eddi", "Set first-login passwords")) { return }
    # 127.0.0.1, the address the ports are published on, not "localhost": that name
    # can resolve to ::1 first, where a listener of another local user would hold
    # the same port number.
    $kcBase = "http://127.0.0.1:$KeycloakPort"
    $token = Connect-KeycloakAdmin $kcBase
    if (-not $token) {
        if ($KcAdminPasswordGenerated) {
            # A stopped legacy stack whose volume accepts neither the generated
            # password nor admin/admin: .env now holds a value nothing answers to.
            Write-Warn "KC_BOOTSTRAP_ADMIN_PASSWORD in $EddiDir\.env was just generated, but this Keycloak's console does not accept it (nor admin/admin) -- its data volume predates it. Replace the value in .env with your real console admin password (KC_BOOTSTRAP_ADMIN_PASSWORD='<password>') and re-run the installer."
        }
        else {
            Write-Warn "Could not log in to the Keycloak admin API -- set the eddi account's password in the admin console."
        }
        return
    }
    $headers = @{ Authorization = "Bearer $token" }
    Close-SpaPasswordGrant $kcBase $headers
    $script:RealmAccountsChecked = $true
    # `| Write-Output` on every list read: PowerShell 7's Invoke-RestMethod
    # emits a JSON array as ONE pipeline object, so @(...) around an empty
    # credentials list counted 1 and every account looked as if it already had
    # a password. Write-Output unrolls it; 5.1 unrolls either way.
    $accounts = @("eddi")
    if ($DemoUsers) { $accounts += @("viewer", "user") }
    foreach ($account in $accounts) {
        try {
            $user = @(Invoke-LocalRestMethod -Uri "$kcBase/admin/realms/eddi/users?username=$account&exact=true" -Headers $headers -ErrorAction Stop | Write-Output)[0]
            if (-not $user) { Write-Warn "Realm account '$account' not found."; continue }
            $creds = @(Invoke-LocalRestMethod -Uri "$kcBase/admin/realms/eddi/users/$($user.id)/credentials" -Headers $headers -ErrorAction Stop | Write-Output)
            if ($creds.Count -gt 0) {
                $script:FirstLogins += [pscustomobject]@{ Account = $account; Secret = "" }
                continue
            }
            $secret = Get-StackPassword
            $reset = @{ type = "password"; value = $secret; temporary = $true } | ConvertTo-Json
            Invoke-LocalRestMethod -Method Put -Uri "$kcBase/admin/realms/eddi/users/$($user.id)/reset-password" -Headers $headers -Body $reset -ContentType "application/json" -ErrorAction Stop | Out-Null
            $script:FirstLogins += [pscustomobject]@{ Account = $account; Secret = $secret }
        } catch {
            Write-Warn "Could not set a first-login password for '$account' ($($_.Exception.Message)) -- use the admin console."
        }
    }
    # Without -DemoUsers the fixtures are not touched -- but say whether they can
    # log in. A realm imported before they stopped shipping passwords still has
    # viewer/viewer and user/user (import is one-shot).
    if (-not $DemoUsers) {
        foreach ($account in @("viewer", "user")) {
            try {
                $user = @(Invoke-LocalRestMethod -Uri "$kcBase/admin/realms/eddi/users?username=$account&exact=true" -Headers $headers -ErrorAction Stop | Write-Output)[0]
                if (-not $user) { continue }
                $creds = @(Invoke-LocalRestMethod -Uri "$kcBase/admin/realms/eddi/users/$($user.id)/credentials" -Headers $headers -ErrorAction Stop | Write-Output)
                if ($creds.Count -gt 0) { $script:LegacyFixtureLogins += $account }
            } catch {
                Write-Verbose "Could not read the credentials of '$account': $($_.Exception.Message)"
            }
        }
    }
}

# Turns the password grant off on eddi-frontend. Realm import is one-shot, so a
# realm imported before eddi-realm.json switched it off keeps a public client
# that trades a username and password for a token without a browser. Runs on
# every path that reaches the Keycloak admin API.
function Close-SpaPasswordGrant([string]$KcBase, [hashtable]$Headers) {
    try {
        $client = @(Invoke-LocalRestMethod -Uri "$KcBase/admin/realms/eddi/clients?clientId=eddi-frontend" -Headers $Headers -ErrorAction Stop | Write-Output)[0]
        if (-not $client) { Write-Warn "eddi-frontend client not found -- password grant not checked."; return }
        $full = Invoke-LocalRestMethod -Uri "$KcBase/admin/realms/eddi/clients/$($client.id)" -Headers $Headers -ErrorAction Stop
        if (-not $full.directAccessGrantsEnabled) { return }
        $full.directAccessGrantsEnabled = $false
        # GET-modify-PUT the whole representation: a partial PUT wipes the rest.
        Invoke-LocalRestMethod -Method Put -Uri "$KcBase/admin/realms/eddi/clients/$($client.id)" -Headers $Headers -Body ($full | ConvertTo-Json -Depth 20) -ContentType "application/json" -ErrorAction Stop | Out-Null
        Write-Ok "Closed the password grant on eddi-frontend"
    } catch {
        Write-Warn "Could not close the password grant on eddi-frontend ($($_.Exception.Message)) -- turn off Direct access grants in the admin console."
    }
}

# The already-running path, for an install whose .env predates generated admin
# passwords. The overlays would fall back to admin/admin, and a service that
# still answers to it can be administered by anything on this machine: generate
# a password, move the service to it, and only THEN record it. Where that is
# impossible (the operator already changed it), warn with the line to add -- the
# running service keeps its own password either way. Then close the password
# grant and report the realm accounts, exactly as a fresh install does.
function Repair-RunningStack {
    [CmdletBinding(SupportsShouldProcess)]
    param()
    $configPath = Join-Path -Path $EddiDir -ChildPath ".eddi-config"
    $envPath = Join-Path -Path $EddiDir -ChildPath ".env"
    if (-not (Test-Path $configPath) -or -not (Test-Path $envPath)) { return }
    if (-not $PSCmdlet.ShouldProcess($envPath, "Check the stored Keycloak / Grafana admin passwords")) { return }
    $composeLine = (Get-Content $configPath | Where-Object { $_ -like "COMPOSE_FILES=*" } | Select-Object -First 1)

    if ($composeLine -match 'docker-compose\.auth\.yml') {
        $script:WithAuth = $true
        $port = Get-EnvFileValue "KEYCLOAK_PORT"
        if ($port) { $script:KeycloakPort = $port }
        if (-not $script:KeycloakAdminUser) { $script:KeycloakAdminUser = Get-EnvFileValue "KC_BOOTSTRAP_ADMIN_USERNAME" }
        if (-not $script:KeycloakAdminUser) { $script:KeycloakAdminUser = "admin" }
        $stored = Get-EnvFileValue "KC_BOOTSTRAP_ADMIN_PASSWORD"
        if ($stored) {
            $script:KeycloakAdminSecret = $stored
        }
        else {
            if (-not $script:KeycloakAdminSecret) { $script:KeycloakAdminSecret = Get-StackPassword }
            $script:KcAdminRotated = $false
            $kcBase = "http://127.0.0.1:$($script:KeycloakPort)"
            Connect-KeycloakAdmin $kcBase | Out-Null
            # Record the password only once Keycloak demonstrably accepts it: a
            # legacy admin/admin login whose rotation failed must not leave a
            # value in .env that nothing answers to.
            $accepted = $false
            try {
                if (-not (Test-ComposeServiceRunning "keycloak" ([uri]$kcBase).Port)) { throw "no running keycloak container" }
                $probe = @{ client_id = "admin-cli"; grant_type = "password"; username = $script:KeycloakAdminUser; password = $script:KeycloakAdminSecret }
                $accepted = [bool](Invoke-LocalRestMethod -Method Post -Uri "$kcBase/realms/master/protocol/openid-connect/token" -Body $probe -TimeoutSec 10 -ErrorAction Stop).access_token
            } catch {
                $accepted = $false
            }
            if ($accepted) {
                Add-Content -Path $envPath -Value "KC_BOOTSTRAP_ADMIN_USERNAME='$($script:KeycloakAdminUser)'"
                Add-Content -Path $envPath -Value "KC_BOOTSTRAP_ADMIN_PASSWORD='$($script:KeycloakAdminSecret)'"
                Protect-SensitiveFile $envPath
                Write-Ok "KC_BOOTSTRAP_ADMIN_PASSWORD added to $envPath"
            }
            else {
                Write-Warn "$envPath has no KC_BOOTSTRAP_ADMIN_PASSWORD, and the running Keycloak no longer accepts admin/admin, so the installer could not record its console password. To let the installer manage Keycloak on later runs, add the line KC_BOOTSTRAP_ADMIN_PASSWORD='<your console admin password>' to $envPath."
                $script:KeycloakAdminSecret = $null
            }
        }
        Set-FirstLoginPassword
    }

    if ($composeLine -match 'docker-compose\.monitoring\.yml') {
        $script:WithMonitoring = $true
        $port = Get-EnvFileValue "GRAFANA_PORT"
        if ($port) { $script:GrafanaPort = $port }
        if (-not $script:GrafanaAdminUser) { $script:GrafanaAdminUser = Get-EnvFileValue "GRAFANA_ADMIN_USER" }
        $stored = Get-EnvFileValue "GRAFANA_ADMIN_PASSWORD"
        if ($stored) {
            $script:GrafanaAdminSecret = $stored
            # A fresh install that stopped because the admin/admin change failed
            # kept its generated value in .env and said to re-run: this is the
            # retry. A value from .env counts as the operator's, so a mismatch
            # here only warns.
            Confirm-GrafanaLogin
        }
        else {
            if (-not $script:GrafanaAdminSecret) { $script:GrafanaAdminSecret = Get-StackPassword }
            $script:GrafanaRotated = $false
            Update-LegacyGrafanaLogin
            if ($script:GrafanaRotated) {
                Add-Content -Path $envPath -Value "GRAFANA_ADMIN_USER='$(Get-GrafanaAdminUser)'"
                Add-Content -Path $envPath -Value "GRAFANA_ADMIN_PASSWORD='$($script:GrafanaAdminSecret)'"
                Protect-SensitiveFile $envPath
            }
            else {
                Write-Warn "$envPath has no GRAFANA_ADMIN_PASSWORD, and Grafana no longer accepts $(Get-GrafanaAdminUser)/admin, so the installer could not record its admin password. To let the installer check Grafana on later runs, add the line GRAFANA_ADMIN_PASSWORD='<your Grafana admin password>' to $envPath."
                $script:GrafanaAdminSecret = $null
            }
        }
    }
}

# The Grafana admin user: GRAFANA_ADMIN_USER, else Grafana's default, admin.
function Get-GrafanaAdminUser {
    if ($script:GrafanaAdminUser) { return $script:GrafanaAdminUser }
    return "admin"
}

# Grafana applies GF_SECURITY_ADMIN_PASSWORD only when it creates its database,
# so a grafana-data volume from the admin/admin days still answers to that.
function Update-LegacyGrafanaLogin {
    [CmdletBinding(SupportsShouldProcess)]
    param()
    if (-not $WithMonitoring -or -not $GrafanaAdminSecret -or $GrafanaAdminSecret -eq "admin") { return }
    if (-not $PSCmdlet.ShouldProcess("Grafana", "Replace the legacy admin/admin login")) { return }
    $gBase = "http://127.0.0.1:$GrafanaPort"
    if (-not (Test-ComposeServiceRunning "grafana" ([uri]$gBase).Port)) {
        Write-Warn "No running grafana container found -- not sending Grafana credentials to $gBase."
        return
    }
    $legacyAuth = @{ Authorization = "Basic " + [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("$(Get-GrafanaAdminUser):admin")) }
    try {
        Invoke-LocalRestMethod -Uri "$gBase/api/user" -Headers $legacyAuth -TimeoutSec 10 -ErrorAction Stop | Out-Null
    } catch {
        return
    }
    try {
        $change = @{ oldPassword = "admin"; newPassword = $GrafanaAdminSecret; confirmNew = $GrafanaAdminSecret } | ConvertTo-Json
        Invoke-LocalRestMethod -Method Put -Uri "$gBase/api/user/password" -Headers $legacyAuth -Body $change -ContentType "application/json" -ErrorAction Stop | Out-Null
        $script:GrafanaRotated = $true
        Write-Warn "Grafana still had the old admin/admin login -- changed it to GRAFANA_ADMIN_PASSWORD in $EddiDir\.env"
    } catch {
        Write-Warn "Grafana still accepts admin/admin and it could not be changed -- change it in Grafana's profile page."
    }
}

# $true when Grafana accepts <GRAFANA_ADMIN_USER>:<Secret> on /api/user.
function Test-GrafanaLogin([string]$GrafanaBase, [string]$Secret) {
    $auth = @{ Authorization = "Basic " + [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("$(Get-GrafanaAdminUser):$Secret")) }
    try {
        Invoke-LocalRestMethod -Uri "$GrafanaBase/api/user" -Headers $auth -TimeoutSec 10 -ErrorAction Stop | Out-Null
        return $true
    } catch {
        return $false
    }
}

# Grafana applies GF_SECURITY_ADMIN_PASSWORD only when it creates its database,
# so an existing grafana-data volume keeps whatever admin password it already
# had. Confirms that the value .env now points at is one Grafana accepts,
# instead of printing a login that does not work:
#   - admin/admin accepted: Update-LegacyGrafanaLogin moves it to
#     GRAFANA_ADMIN_PASSWORD.
#   - GRAFANA_ADMIN_PASSWORD accepted: nothing to do.
#   - otherwise -- the admin/admin change failed, or Grafana has a password of
#     its own -- and this run GENERATED the value: .env holds a password
#     nothing answers to, so stop before Write-Success advertises it. The stack
#     stays up and .env keeps the generated value, so a re-run (the
#     already-running path, which calls this again) can retry the change.
#   - otherwise, but the password came from .env or the environment: the
#     operator chose it and may have changed it in Grafana since -- warn only.
# EDDI's readiness says nothing about Grafana's, so wait for Grafana first; one
# that never answers is reported as unverified, not as a wrong password.
function Confirm-GrafanaLogin {
    [CmdletBinding(SupportsShouldProcess)]
    param()
    if (-not $WithMonitoring -or -not $GrafanaAdminSecret -or $GrafanaAdminSecret -eq "admin") { return }
    if (-not $PSCmdlet.ShouldProcess("Grafana", "Confirm the admin login in .env")) { return }
    $gBase = "http://127.0.0.1:$GrafanaPort"
    if (-not (Test-ComposeServiceRunning "grafana" ([uri]$gBase).Port)) {
        Write-Warn "No running grafana container found -- not sending Grafana credentials to $gBase."
        return
    }
    $up = $false
    for ($waited = 0; $waited -le 60; $waited += 2) {
        try {
            Invoke-LocalRestMethod -Uri "$gBase/api/health" -TimeoutSec 5 -ErrorAction Stop | Out-Null
            $up = $true
            break
        } catch {
            Start-Sleep -Seconds 2
        }
    }
    if (-not $up) {
        Write-Warn "Grafana did not answer on $gBase within 60s, so the installer could not confirm that it accepts GRAFANA_ADMIN_PASSWORD in $EddiDir\.env."
        return
    }
    $script:GrafanaRotated = $false
    $legacyLogin = Test-GrafanaLogin $gBase "admin"
    if ($legacyLogin) {
        Update-LegacyGrafanaLogin
        if ($script:GrafanaRotated) { return }
    }
    # Whatever happened above, what matters is whether the value in .env works:
    # a change reported as failed may still have applied, and a still-valid
    # admin/admin login says nothing about GRAFANA_ADMIN_PASSWORD.
    if (Test-GrafanaLogin $gBase $GrafanaAdminSecret) { return }
    if ($legacyLogin) {
        if ($GrafanaPasswordGenerated) {
            Write-Fail "Grafana still has the old admin/admin login, and the installer could not change it to the GRAFANA_ADMIN_PASSWORD it generated in $EddiDir\.env. EDDI is running, and .env keeps the generated value. Either re-run the installer to retry the change, or log in to Grafana as admin/admin and set its password (profile page) to GRAFANA_ADMIN_PASSWORD from $EddiDir\.env."
        }
        Write-Warn "Grafana still accepts admin/admin, and the installer could not change it to GRAFANA_ADMIN_PASSWORD from $EddiDir\.env -- set it in Grafana's profile page."
        return
    }
    if ($GrafanaPasswordGenerated) {
        Write-Fail "GRAFANA_ADMIN_PASSWORD in $EddiDir\.env was just generated, but this Grafana accepts neither it nor admin/admin -- its grafana-data volume predates it and has its own admin password. EDDI is running. Replace the value in $EddiDir\.env with your Grafana admin password (GRAFANA_ADMIN_PASSWORD='<your Grafana admin password>') and re-run the installer."
    }
    Write-Warn "Grafana does not accept GRAFANA_ADMIN_PASSWORD from $EddiDir\.env -- if you changed the admin password in Grafana, update .env to match."
}

# -- Success banner ---------------------------------------

function Write-Success {
    Write-Information -MessageData ""
    Write-Information -MessageData "--- [done] Setup Complete! ----------------------------"
    Write-Information -MessageData ""
    Write-Information -MessageData "  Dashboard  ->  http://localhost:${EddiPort}"
    Write-Information -MessageData "  HTTPS      ->  https://localhost:${EddiHttpsPort}"
    Write-Information -MessageData "  MCP        ->  http://localhost:${EddiPort}/mcp"
    Write-Information -MessageData "  API docs   ->  http://localhost:${EddiPort}/q/swagger-ui"

    if ($WithMonitoring) {
        Write-Information -MessageData ""
        Write-Information -MessageData "  Grafana    ->  http://localhost:${GrafanaPort}  ($(Get-GrafanaAdminUser) / GRAFANA_ADMIN_PASSWORD in $EddiDir\.env)"
        Write-Information -MessageData "  Prometheus ->  http://localhost:${PrometheusPort}"
        Write-Information -MessageData "  Jaeger     ->  http://localhost:${JaegerPort}  (trace visualization)"
        if ($WithAuth) {
            # /q/metrics is authenticated once Keycloak is on, so the stock
            # scrape config gets 401 -- say so rather than leave an empty dashboard.
            Write-Information -MessageData "  With Keycloak on, Prometheus needs a token to scrape EDDI (the target shows DOWN until then):"
            Write-Information -MessageData "     https://github.com/labsai/EDDI/blob/main/docs/monitoring/monitoring-guide.md#scraping-with-authentication-on"
        }
    }

    if ($WithAuth) {
        Write-Information -MessageData ""
        Write-Information -MessageData "  --- [lock] Login ----------------------------------"
        # Each is a ONE-TIME password Keycloak replaces at the first login. On an
        # interactive console it is printed. Anywhere else -- a scheduled task, CI,
        # a transcript -- output lands in a log more people can read than should
        # become the EDDI administrator, so it goes to an owner-only file instead
        # and only the path is printed.
        $toFile = [Console]::IsOutputRedirected -or -not [Environment]::UserInteractive
        $secretsFile = Join-Path -Path $EddiDir -ChildPath "first-login.txt"
        if ($toFile -and ($FirstLogins | Where-Object { $_.Secret })) {
            # Replaced, not appended to: an earlier run's one-time password is
            # used up or superseded.
            Initialize-SensitiveFile $secretsFile
        }
        foreach ($entry in $FirstLogins) {
            if (-not $entry.Secret) {
                Write-Information -MessageData "  $($entry.Account)  (already had a password -- unchanged)"
            }
            elseif ($toFile) {
                Add-Content -Path $secretsFile -Value "$($entry.Account) / $($entry.Secret)  (one-time: Keycloak asks for a new password at the first login)"
                Write-Information -MessageData "  $($entry.Account)  (one-time password written to $secretsFile -- delete the file after the first login)"
            }
            else {
                Write-Information -MessageData "  $($entry.Account) / $($entry.Secret)  (one-time -- you choose a new one at first login)"
            }
        }
        # Only what was actually read is reported: after a failed admin login the
        # lists above are empty because nothing was looked at.
        if (-not $RealmAccountsChecked) {
            Write-Information -MessageData "  Could not read the eddi realm accounts -- check them in the Keycloak console."
        }
        elseif ($FirstLogins.Count -eq 0) {
            Write-Information -MessageData "  No account in the eddi realm has a password yet. Set one in the"
            Write-Information -MessageData "  Keycloak console below: Users -> eddi -> Credentials -> Set password."
        }
        if ($RealmAccountsChecked -and -not $DemoUsers) {
            if ($LegacyFixtureLogins.Count -gt 0) {
                Write-Warn "$($LegacyFixtureLogins -join ', ') still has a password. On a realm imported before they stopped shipping one that is viewer/viewer and user/user -- anyone who can reach Keycloak can log in. Reset or delete it: console -> Users -> <name> -> Credentials."
            }
            else {
                Write-Information -MessageData "  viewer (read-only) and user (end user) have no password; re-run"
                Write-Information -MessageData "  with -DemoUsers, or set one in the console, to use them."
            }
        }
        Write-Information -MessageData ""
        Write-Information -MessageData "  Keycloak console  ->  http://localhost:${KeycloakPort}/admin"
        Write-Information -MessageData "    $(if ($KeycloakAdminUser) { $KeycloakAdminUser } else { 'admin' }) / KC_BOOTSTRAP_ADMIN_PASSWORD in $EddiDir\.env"
    }

    Write-Information -MessageData ""
    Write-Information -MessageData "  +- [key] Vault Master Key ------------------------------+"
    Write-Information -MessageData "  |                                                    |"
    Write-Information -MessageData "  |  Stored in: $EddiDir\.env"
    Write-Information -MessageData "  |  Back up this file! If lost, encrypted             |"
    Write-Information -MessageData "  |  secrets (API keys) are unrecoverable.             |"
    Write-Information -MessageData "  +----------------------------------------------------+"
    Write-Information -MessageData ""
    Write-Information -MessageData "  [bot] Ready to create your first agent?"
    Write-Information -MessageData "     Activate the Platform Operator at http://localhost:${EddiPort}/manage/operator"
    Write-Information -MessageData "     and just describe the agent you want -- it builds and deploys it for you."
    Write-Information -MessageData "     Prefer a form? The wizard is at http://localhost:${EddiPort}/manage/agents/wizard"
    Write-Information -MessageData ""
    Write-Information -MessageData "  +- Claude Desktop / Cursor --------------------------+"
    Write-Information -MessageData "  | Add to your MCP config:                            |"
    Write-Information -MessageData "  |   `"eddi`": { `"url`": `"http://localhost:${EddiPort}/mcp`" }   |"
    Write-Information -MessageData "  +----------------------------------------------------+"
    Write-Information -MessageData ""
    Write-Information -MessageData "  Install dir: $EddiDir"
    Write-Information -MessageData ""

    # Open browser -- Manager SPA handles Keycloak login if auth is enabled
    $dashUrl = "http://localhost:${EddiPort}/manage"
    try { Start-Process $dashUrl } catch { Write-Verbose "Browser failed to launch: $($_.Exception.Message)" }
}

# -- Config summary ---------------------------------------

function Write-ConfigSummary {
    Write-Section "Configuration"
    $dbLabel = if ($Database -eq "postgres") { "PostgreSQL" } else { "MongoDB" }
    Write-Information -MessageData "  Database:       $dbLabel"
    Write-Information -MessageData "  Vault:          [lock] enabled (unique key)"
    $authLabel = if ($WithAuth) { "Keycloak" } else { "open access" }
    Write-Information -MessageData "  Authentication: $authLabel"
    $monLabel = if ($WithMonitoring) { "Grafana + Prometheus" } else { "none" }
    Write-Information -MessageData "  Monitoring:     $monLabel"
    Write-Information -MessageData "  HTTP port:      $EddiPort"
    Write-Information -MessageData "  HTTPS port:     $EddiHttpsPort"
    if ($MongoPort) { Write-Information -MessageData "  MongoDB port:   $MongoPort" }
    if ($WithAuth) { Write-Information -MessageData "  Keycloak port:  $KeycloakPort" }
    if ($WithMonitoring) {
        Write-Information -MessageData "  Grafana port:   $GrafanaPort"
        Write-Information -MessageData "  Prometheus:     $PrometheusPort"
        Write-Information -MessageData "  Jaeger port:    $JaegerPort  (OTLP $OtlpGrpcPort/$OtlpHttpPort)"
    }
    Write-Information -MessageData "  Install dir:    $EddiDir"
}

# -- Install CLI wrapper ---------------------------------

function Install-CliWrapper {
    [CmdletBinding(SupportsShouldProcess)]
    param()
    $cliPath = Join-Path -Path $EddiDir -ChildPath "eddi.cmd"

    # The monitoring assets are NOT listed here: eddi-fetch.ps1 reads them out of the
    # monitoring compose file of the ref being fetched (Get-MonitoringAssets).

    $cliContent = @"
@echo off
setlocal EnableDelayedExpansion
rem Start docker and powershell from PATH only, never from the folder this runs in
set "NoDefaultCurrentDirectoryInExePath=1"
set "EDDI_DIR=$EddiDir"
set "ENV_FILE=%EDDI_DIR%\.env"
set "CONFIG_FILE=%EDDI_DIR%\.eddi-config"

if not exist "%ENV_FILE%" (
    echo EDDI not installed. Run the install script first.
    exit /b 1
)

rem Safe config parsing -- only extract known keys to prevent variable injection
set "COMPOSE_FILES="
set "EDDI_PORT="
set "EDDI_HTTPS_PORT="
set "CFG_BRANCH="
set "CFG_SOURCE="
for /f "usebackq tokens=1,* delims==" %%A in ("%CONFIG_FILE%") do (
    if "%%A"=="COMPOSE_FILES" set "COMPOSE_FILES=%%B"
    if "%%A"=="EDDI_PORT" set "EDDI_PORT=%%B"
    if "%%A"=="EDDI_HTTPS_PORT" set "EDDI_HTTPS_PORT=%%B"
    if "%%A"=="EDDI_BRANCH" set "CFG_BRANCH=%%B"
    if "%%A"=="EDDI_BRANCH_SOURCE" set "CFG_SOURCE=%%B"
)
set "BRANCH_FROM_ENV="
if defined EDDI_BRANCH (set "BRANCH_FROM_ENV=1") else (
    if defined CFG_BRANCH (set "EDDI_BRANCH=!CFG_BRANCH!") else (set "EDDI_BRANCH=main")
)
rem A value set as `set EDDI_BRANCH=main & eddi update` (unquoted) carries a trailing space:
rem trim it, or the ref check below rejects it.
:trim_branch
if defined EDDI_BRANCH if "!EDDI_BRANCH:~-1!"==" " (
    set "EDDI_BRANCH=!EDDI_BRANCH:~0,-1!"
    goto trim_branch
)
call :check_ref || exit /b 1
set "COMPOSE_BASE_URL=https://raw.githubusercontent.com/labsai/EDDI/!EDDI_BRANCH!"

rem Build compose flags with delayed expansion for proper quoting
set "FLAGS=--env-file "%ENV_FILE%""
for %%F in (%COMPOSE_FILES%) do set "FLAGS=!FLAGS! -f "%%F""

if "%~1"=="start"     goto cmd_start
if "%~1"=="stop"      goto cmd_stop
if "%~1"=="restart"   goto cmd_restart
if "%~1"=="status"    goto cmd_status
if "%~1"=="logs"      goto cmd_logs
if "%~1"=="update"    goto cmd_update
if "%~1"=="uninstall" goto cmd_uninstall
goto cmd_help

:cmd_start
docker compose %FLAGS% up -d
if errorlevel 1 goto up_failed
echo EDDI started on port %EDDI_PORT%
goto :eof

:cmd_stop
docker compose %FLAGS% down
echo EDDI stopped.
goto :eof

:cmd_restart
docker compose %FLAGS% down
docker compose %FLAGS% up -d
if errorlevel 1 goto up_failed
echo EDDI restarted.
goto :eof

:up_failed
echo EDDI did not start. If the message above names bind-guard or mongodb-app-user, their log
echo says why and what to do:  eddi logs bind-guard mongodb-app-user
exit /b 1

:cmd_status
echo Containers:
docker compose %FLAGS% ps
echo.
curl -sf http://localhost:%EDDI_PORT%/q/health/ready >nul 2>&1 && (
    echo Health: ready
    for /f %%N in ('curl -sf http://localhost:%EDDI_PORT%/administration/production/deploymentstatus 2^>nul ^| findstr /c:"agentId" ^| find /c /v ""') do echo Deployed agents: %%N
) || (
    echo Health: not ready
)
goto :eof

:cmd_logs
shift
docker compose %FLAGS% logs %1 %2 %3 %4 %5 %6 %7 %8 %9
goto :eof

:cmd_update
rem Fetch the compose files from the ref that matches the image about to be pulled.
rem An EDDI_BRANCH from the environment, or one set explicitly at install time, wins;
rem a pinned EDDI_VERSION uses its release tag; 'latest' is looked up again on every
rem update (the newest release may have moved since the install), falling back to
rem main with a warning when the GitHub API cannot be reached.
if defined BRANCH_FROM_ENV goto update_ref_done
if /i "!CFG_SOURCE!"=="explicit" goto update_ref_done
set "TARGET_VERSION=%EDDI_VERSION%"
if not defined TARGET_VERSION for /f "usebackq tokens=1,* delims==" %%A in ("%ENV_FILE%") do if "%%A"=="EDDI_VERSION" set "TARGET_VERSION=%%B"
if not defined TARGET_VERSION set "TARGET_VERSION=latest"
rem An install made before EDDI_BRANCH_SOURCE existed recorded only the ref, and the
rem installer then only ever chose 'main' (or the version tag) by itself. Any other
rem ref was set by hand: keep it, and record it as explicit from now on.
if not defined CFG_SOURCE if /i not "!EDDI_BRANCH!"=="main" if /i not "!EDDI_BRANCH!"=="!TARGET_VERSION!" (
    set "CFG_SOURCE=explicit"
    goto update_ref_set
)
if /i not "!TARGET_VERSION!"=="latest" (
    set "EDDI_BRANCH=!TARGET_VERSION!"
    set "CFG_SOURCE=version"
    goto update_ref_set
)
set "LATEST_TAG="
rem No backticks (usebackq), no dollar signs and no exclamation marks here: this is a
rem PowerShell here-string, which would eat the first two, and delayed expansion would
rem eat the third. PowerShell itself keeps only a MAJOR.MINOR.PATCH tag, so nothing
rem else from the API answer ever reaches a cmd.exe parser.
for /f "delims=" %%T in ('powershell -NoProfile -NonInteractive -Command "try { (Invoke-RestMethod -TimeoutSec 10 -UseBasicParsing -Uri https://api.github.com/repos/labsai/EDDI/releases/latest).tag_name | Select-String -Pattern '^\d+\.\d+\.\d+\z' | ForEach-Object Line } catch {}"') do set "LATEST_TAG=%%T"
if defined LATEST_TAG (
    set "EDDI_BRANCH=!LATEST_TAG!"
    set "CFG_SOURCE=latest-release"
) else (
    rem An install that tracks releases must not slide onto main because one API call
    rem failed: main has no SHA256SUMS, so its compose files, which run with the vault
    rem key and the database credentials, would be unverified. Refuse instead.
    rem An operator who wants main on purpose says so: set "EDDI_BRANCH=main" ^& eddi update
    set "PINNED="
    if /i "!CFG_SOURCE!"=="version" set "PINNED=1"
    if /i "!CFG_SOURCE!"=="latest-release" set "PINNED=1"
    if "!EDDI_BRANCH:~0,1!" GEQ "0" if "!EDDI_BRANCH:~0,1!" LEQ "9" set "PINNED=1"
    if defined PINNED (
        echo Could not look up the newest EDDI release, and this install is pinned to release !EDDI_BRANCH!.
        echo Not falling back to main: its compose files are not checksum-verified. Nothing was changed.
        echo Retry later, or run: set "EDDI_BRANCH=main" ^& eddi update ^& set "EDDI_BRANCH="
        exit /b 1
    )
    set "EDDI_BRANCH=main"
    set "CFG_SOURCE=fallback-main"
    echo Warning: could not look up the newest EDDI release; refreshing compose files from main,
    echo          which can be newer than the 'latest' image.
)
:update_ref_set
call :check_ref || exit /b 1
set "COMPOSE_BASE_URL=https://raw.githubusercontent.com/labsai/EDDI/!EDDI_BRANCH!"
rem The ref is persisted for start/restart/update only AFTER the files from it were
rem verified and moved into place (see below): a refused update must leave the
rem recorded ref as it was.
set "PERSIST_REF=1"
:update_ref_done
echo Compose files from: !EDDI_BRANCH!
rem The tag compose will run: EDDI_VERSION of this shell, else of .env, else latest. Its
rem signature is checked with cosign, like the files; a -Local install builds its own image.
set "IMAGE_TAG=%EDDI_VERSION%"
if not defined IMAGE_TAG for /f "usebackq tokens=1,* delims==" %%A in ("%ENV_FILE%") do if "%%A"=="EDDI_VERSION" set "IMAGE_TAG=%%B"
if not defined IMAGE_TAG set "IMAGE_TAG=latest"
for %%F in (%COMPOSE_FILES%) do if /i "%%~nxF"=="docker-compose.local.yml" set "IMAGE_TAG="
set "REF_SOURCE=!CFG_SOURCE!"
if defined BRANCH_FROM_ENV set "REF_SOURCE=explicit"
set "PIN_FILE=%EDDI_DIR%\.eddi-image-pin"
del "%PIN_FILE%" >nul 2>nul
echo Refreshing compose files from GitHub...
rem The files are checked against the SHA256SUMS of the release, and the list's cosign
rem signature when cosign is installed, exactly as install.ps1 does for a fresh install:
rem eddi-fetch.ps1 (written next to this file) does the download and the check. It gets
rem the compose files AND the monitoring assets in ONE call and moves nothing into place
rem unless every one of them passed.
if not exist "%EDDI_DIR%\eddi-fetch.ps1" (
    echo eddi-fetch.ps1 is missing from %EDDI_DIR%: re-run install.ps1 to restore it. Nothing was changed.
    exit /b 1
)
set "FETCH_ITEMS="
for %%F in (%COMPOSE_FILES%) do set FETCH_ITEMS=!FETCH_ITEMS! "%%~nxF|%%~fF"
rem The monitoring assets have to be on disk BEFORE the containers are recreated:
rem Docker creates a directory at a missing bind-mount path, which either silently
rem drops the dashboard or fails the mount depending on the grafana-data volume's
rem contents. (No backticks in this here-string: PowerShell would eat them.)
set "MON_COMPOSE="
for %%F in (%COMPOSE_FILES%) do (
    if /i "%%~nxF"=="docker-compose.monitoring.yml" set "MON_COMPOSE=%%F"
)
if defined MON_COMPOSE (
    for %%F in ("!MON_COMPOSE!") do set "MON_DIR=%%~dpF"
    rem no trailing backslash: it would escape the closing quote of the argument
    if "!MON_DIR:~-1!"=="\" set "MON_DIR=!MON_DIR:~0,-1!"
    rem the helper reads the asset list out of the fetched monitoring compose file
    set FETCH_ITEMS=!FETCH_ITEMS! "::monitoring::!MON_DIR!"
)
echo Fetching and verifying...
powershell -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "%EDDI_DIR%\eddi-fetch.ps1" -Ref "!EDDI_BRANCH!" -BaseUrl "%COMPOSE_BASE_URL%" -ImageTag "!IMAGE_TAG!" -RefSource "!REF_SOURCE!" -ImagePinFile "%PIN_FILE%" -EnvFile "%ENV_FILE%" !FETCH_ITEMS!
if "!errorlevel!"=="3" goto update_assets_missing
if "!errorlevel!"=="4" goto update_rollback_failed
if "!errorlevel!"=="5" goto update_backup_present
if errorlevel 1 goto update_refused

if defined PERSIST_REF (
    findstr /v /b /c:"EDDI_BRANCH=" /c:"EDDI_BRANCH_SOURCE=" "%CONFIG_FILE%" > "%CONFIG_FILE%.tmp"
    >> "%CONFIG_FILE%.tmp" echo EDDI_BRANCH=!EDDI_BRANCH!
    >> "%CONFIG_FILE%.tmp" echo EDDI_BRANCH_SOURCE=!CFG_SOURCE!
    type "%CONFIG_FILE%.tmp" > "%CONFIG_FILE%"
    del "%CONFIG_FILE%.tmp" >nul 2>nul
)

rem An install from before docker-compose.postgres-only.yml required POSTGRES_PASSWORD
rem has none in .env, and its data volume was initialised with the old hardcoded
rem "eddi". Carry that value forward: Postgres reads the variable only at initdb, so
rem a fresh random one would lock EDDI out of the existing volume.
set "NEED_PG="
for %%F in (%COMPOSE_FILES%) do findstr /c:"POSTGRES_PASSWORD" "%%F" >nul 2>nul && set "NEED_PG=1"
if defined NEED_PG (
    findstr /b /c:"POSTGRES_PASSWORD=" "%ENV_FILE%" >nul 2>nul || (
        >> "%ENV_FILE%" echo POSTGRES_PASSWORD='eddi'
        echo Note: no POSTGRES_PASSWORD in .env, kept the legacy value eddi so the existing
        echo       database volume still accepts it. Rotate it when convenient.
    )
)

echo.
echo Pulling latest images...
rem The helper leaves tag@digest of the verified image here, or an empty line.
set "IMAGE_PIN="
if exist "%PIN_FILE%" set /p "IMAGE_PIN=" < "%PIN_FILE%"
del "%PIN_FILE%" >nul 2>nul
if not defined IMAGE_PIN goto pull_by_tag
for /f "tokens=2 delims=@" %%D in ("!IMAGE_PIN!") do set "IMAGE_DIGEST=%%D"
set "EDDI_VERSION=!IMAGE_PIN!"
docker compose %FLAGS% pull
if errorlevel 1 goto update_failed
set "EDDI_VERSION=!IMAGE_TAG!"
docker tag "labsai/eddi@!IMAGE_DIGEST!" "labsai/eddi:!IMAGE_TAG!"
if errorlevel 1 goto update_failed
goto pulled
:pull_by_tag
docker compose %FLAGS% pull
if errorlevel 1 goto update_failed
:pulled
docker compose %FLAGS% up -d
if errorlevel 1 goto up_failed
echo EDDI updated.
goto :eof

:update_failed
echo EDDI update failed: docker compose reported an error, see above. The compose files and .env may already be refreshed, so check the state with eddi status.
exit /b 1

:check_ref
rem Same rules as install.ps1's Test-GitRef: the character class alone lets '..'
rem through, and the download then resolves into another repository's path.
rem The value reaches findstr through a FILE, never through a pipe: each side of a
rem pipe is re-parsed by a child cmd.exe, so a ref carrying an ampersand ran what
rem followed it as a command, and only the part before it was checked. A redirect
rem of a delayed expansion is not re-parsed: the file holds the value as it is.
set "REF_FILE=%TEMP%\eddi-ref-%RANDOM%%RANDOM%.txt"
> "!REF_FILE!" (echo(!EDDI_BRANCH!)
set "REF_BAD="
findstr /r /x "[a-zA-Z0-9._/-][a-zA-Z0-9._/-]*" "!REF_FILE!" >nul || set "REF_BAD=1"
findstr /c:".." /c:"//" /c:"/." "!REF_FILE!" >nul && set "REF_BAD=1"
findstr /r /b /c:"[/.-]" "!REF_FILE!" >nul && set "REF_BAD=1"
findstr /r /e /c:"[/.]" /c:"\.lock" "!REF_FILE!" >nul && set "REF_BAD=1"
del "!REF_FILE!" >nul 2>nul
if defined REF_BAD goto check_ref_bad
exit /b 0
:check_ref_bad
echo Invalid EDDI_BRANCH: !EDDI_BRANCH!
exit /b 1

:update_assets_missing
echo.
echo Aborting before restart. The files listed above could not be downloaded
echo ^(compose files and the monitoring files they bind-mount are all required^).
echo Nothing was replaced or recorded and the running stack was left untouched.
echo Re-run once GitHub is reachable, or re-run the install script.
echo If GitHub is reachable, a compose file listed above is not a file of this release ^(renamed
echo by hand, or a docker-compose.override.yml that no longer exists^): every entry of the
echo COMPOSE_FILES line in %CONFIG_FILE% must be a compose file of the release,
echo docker-compose.local.yml or an existing docker-compose.override.yml. Correct that line
echo ^(put the release file name back, or remove the entry^), then run eddi update again.
exit /b 1

:update_backup_present
echo.
echo UPDATE NOT STARTED: an earlier update left original files as ^<name^>.eddi-old ^(see above^).
echo Replacing files now would overwrite them. Move each .eddi-old file back over its file
echo ^(or delete it if you no longer need it^), then run eddi update again. Nothing was changed.
exit /b 1

:update_rollback_failed
echo.
echo UPDATE FAILED AND COULD NOT BE ROLLED BACK. Some files were replaced and the files listed
echo above could not be restored. The recorded version and ref were NOT changed. Do not start
echo the stack until you have fixed each one: a file listed with "the original is kept at"
echo goes back by moving that ^<name^>.eddi-old file over it; a file listed as "a new file that
echo could not be removed" had no original, so delete it. Then run eddi update again.
exit /b 1

:update_refused
echo.
echo Update refused: a downloaded file failed verification against the release checksums,
echo the checksums could not be verified, the image is not signed by the release, or a file
echo could not be replaced, see above.
echo Nothing was replaced ^(files moved before a failure were restored^) and the running
echo stack was left untouched. Retry later; if it persists, report it.
exit /b 1

:cmd_uninstall
rem Sanity check: refuse to delete if EDDI_DIR doesn't contain .eddi
echo %EDDI_DIR% | findstr /c:".eddi" >nul
if errorlevel 1 (
    echo EDDI_DIR doesn't look safe to delete: %EDDI_DIR%
    goto :eof
)
echo This will stop EDDI and remove all data.
set /p CONFIRM="Are you sure? [y/N]: "
if /i "%CONFIRM%"=="y" (
    docker compose %FLAGS% down -v
    rem Remove EDDI_DIR from user PATH before deleting
    powershell -Command "[Environment]::SetEnvironmentVariable('PATH', (([Environment]::GetEnvironmentVariable('PATH','User') -split ';' | Where-Object { $_ -ne '%EDDI_DIR%' }) -join ';'), 'User')" 2>nul
    rmdir /s /q "%EDDI_DIR%"
    echo EDDI uninstalled.
    echo PATH entry removed. Restart your terminal.
)
goto :eof

:cmd_help
echo EDDI CLI
echo.
echo Usage: eddi ^<command^>
echo.
echo Commands:
echo   start       Start EDDI containers
echo   stop        Stop EDDI containers
echo   restart     Restart EDDI containers
echo   status      Show health and agent count
echo   logs [-f]   View container logs
echo   update      Refresh configs, pull latest images, restart
echo   uninstall   Remove EDDI and all data
goto :eof
"@
    $cliContent | Set-Content -Path $cliPath -Encoding ASCII

    # `eddi update` downloads and verifies through this script rather than through
    # curl: it reuses the installer's own functions (the text of the three below is
    # copied in, so the check cannot drift from the fresh-install one) and so
    # compares every file with the cosign-verified SHA256SUMS of the release.
    # Exit codes: 0 done, 2 refused (a mismatch or an unverifiable list), 3 a
    # monitoring asset that is not on disk could not be downloaded, 4 a rollback
    # that failed, 5 backups left by an earlier update. Two updates at once are not
    # supported (docs/security.md).
    $fetchPath = Join-Path -Path $EddiDir -ChildPath "eddi-fetch.ps1"
    $fetchHead = @'
# Written by install.ps1 -- used by `eddi update`. Do not edit.
# PositionalBinding off: the items come without a name and must all land in $Item.
[CmdletBinding(PositionalBinding = $false)]
param(
    [Parameter(Mandatory)][string]$Ref,
    [Parameter(Mandatory)][string]$BaseUrl,
    [string]$ImageTag = '',
    [string]$RefSource = '',
    [string]$ImagePinFile = '',
    [string]$EnvFile = '',
    [Parameter(ValueFromRemainingArguments)][string[]]$Item
)
$ErrorActionPreference = 'Stop'
$EddiBranch = $Ref
$script:ReleaseChecksums = $null
$script:ReleaseChecksumsLoaded = $false
$script:ReleaseSignerIdentityPrefix = "https://github.com/labsai/EDDI/.github/workflows/ci.yml@refs/tags/"
$script:FirstSignedRelease = [version]"6.6.0"
$script:ReleaseSignerIssuer = "https://token.actions.githubusercontent.com"
function Write-Warn($msg) { Write-Warning -Message $msg }
# Throws only: the catch at the end prints every failure's message exactly once.
function Write-Fail($msg) { throw $msg }
'@
    $fetchMain = @'

# Items before the `::assets::` marker are compose files, the rest monitoring assets
# that must be on disk before the containers are recreated. EVERYTHING is staged and
# verified first; nothing is replaced unless every item passed.
$staged = @()
$missing = @()
# Optional files this ref does not have (HTTP 404): never replaced, but still checked
# for a <name>.eddi-old an interrupted earlier update left behind.
$skipped = @()
$inAssets = $false
$script:rollbackFailed = $false
$script:backupBlocked = $false
$list = [System.Collections.ArrayList]@($Item)
try {
    Initialize-ReleaseChecksums
    if ($ImageTag -and $ImagePinFile) {
        $pin = Get-VerifiedImagePin -Tag $ImageTag -RefSource $RefSource
        [System.IO.File]::WriteAllText($ImagePinFile, "$pin`r`n")
        if ($pin) { Write-Host "  Image signature verified: labsai/eddi:$ImageTag" }
    }
    for ($i = 0; $i -lt $list.Count; $i++) {
        $entry = $list[$i]
        if ($entry -eq '::assets::') { $inAssets = $true; continue }
        if ($entry.StartsWith('::monitoring::')) {
            # Required assets = the regular files the monitoring compose of THIS ref mounts:
            # its fetched (staged) copy, or the installed one when it is not being updated.
            $monDir = $entry.Substring('::monitoring::'.Length)
            $monCompose = $null
            foreach ($s in $staged) { if ($s[2] -eq 'docker-compose.monitoring.yml') { $monCompose = $s[0] } }
            if (-not $monCompose) { $monCompose = Join-Path -Path $monDir -ChildPath 'docker-compose.monitoring.yml' }
            if (-not (Test-Path -LiteralPath $monCompose -PathType Leaf)) { throw "no monitoring compose file to read the assets from" }
            $derived = Get-MonitoringAssets $monCompose
            if ($derived.Count -eq 0) { throw "the monitoring compose file mounts no files" }
            foreach ($rel in $derived) {
                # "?" marks an optional provisioning file (see Get-MonitoringAssets); it stays
                # in front of the entry so the loop below can tell.
                $optionalMark = if ($rel.StartsWith('?')) { '?' } else { '' }
                $rel = $rel.TrimStart('?')
                [void]$list.Add($optionalMark + $rel + '|' + (Join-Path -Path $monDir -ChildPath ($rel -replace '/', [IO.Path]::DirectorySeparatorChar)))
            }
            $inAssets = $true
            continue
        }
        $rel, $target = $entry -split '\|', 2
        $entryOptional = $false
        if ($rel -and $rel.StartsWith('?')) { $entryOptional = $true; $rel = $rel.Substring(1) }
        if (-not $rel -or -not $target) { continue }
        $Assets = $inAssets
        # Files generated on this machine are not release files: the -Local overlay is the
        # checkout's own file, and docker-compose.override.yml is written by a provisioner
        # (the GCP one) and listed in COMPOSE_FILES. They are kept as they are and never
        # downloaded; they do not pin an image, so they cannot drift from the release.
        if (-not $Assets -and ($rel -eq 'docker-compose.local.yml' -or $rel -eq 'docker-compose.override.yml') -and
            (Test-Path -LiteralPath $target -PathType Leaf)) {
            Write-Host "  $rel : generated locally, not a release file, kept"
            continue
        }
        if ($Assets) {
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $target) | Out-Null
        }
        # This run's pid in the name: the staged bytes belong to this invocation only.
        $temporary = "$target.$PID.download"
        $downloaded = $false
        $status = $null
        try {
            Invoke-WebRequest -Uri "$BaseUrl/$rel" -OutFile $temporary -UseBasicParsing -ErrorAction Stop
            $downloaded = (Test-Path -LiteralPath $temporary) -and ((Get-Item -LiteralPath $temporary).Length -gt 0)
        }
        catch {
            $downloaded = $false
            # The HTTP status of the failed request, if there was a response at all.
            if ($_.Exception.Response) { $status = [int]$_.Exception.Response.StatusCode }
        }
        if ($downloaded) {
            Confirm-DownloadChecksum -RelativePath $rel -Path $temporary
            $staged += , @($temporary, $target, $rel, $Assets)
        }
        else {
            Remove-Item -LiteralPath $temporary -Force -ErrorAction SilentlyContinue
            # Every other item is REQUIRED: keeping an old file while the new ref is recorded
            # would run the new image with old files. Nothing is replaced or recorded.
            if ($entryOptional -and $status -eq 404) {
                # Provisioning file of a directory mount: a ref that predates it has none (a
                # confirmed HTTP 404); the installed copy (if any) stays. Any other failure
                # (network error, timeout, 5xx) is a failure like a required file's.
                Write-Host "  $rel : not in this ref (HTTP 404), skipped"
                $skipped += $target
                continue
            }
            Write-Host "  $rel : FAILED, could not be downloaded"
            $missing += $rel
        }
    }
    if ($missing.Count -gt 0) { throw "monitoring assets missing" }
    # An earlier failed rollback, or an update killed in the middle of the swap, leaves an
    # original as <name>.eddi-old; moving the current file onto that path would destroy
    # it. Refuse BEFORE anything is touched (docs/security.md has the recovery step).
    $blocking = @($staged | Where-Object { Test-Path -LiteralPath "$($_[1]).eddi-old" } | ForEach-Object { "$($_[1]).eddi-old" })
    # A skipped optional file is checked too: its original may sit there as the only copy.
    $blocking += @($skipped | Where-Object { Test-Path -LiteralPath "$_.eddi-old" } | ForEach-Object { "$_.eddi-old" })
    if ($blocking.Count -gt 0) {
        Write-Host "  Not starting: these backups from an earlier failed update exist and must not be overwritten:"
        foreach ($b in $blocking) { Write-Host "    $b" }
        $script:backupBlocked = $true
        throw "recovery backups present"
    }
    # Every item passed. A DIRECTORY where an asset belongs is what Docker leaves
    # behind after a failed mount; only an EMPTY one is removed (non-recursive, so a
    # directory with content throws and ends the update with nothing replaced yet).
    # A directory at a COMPOSE file's path is refused outright: Move-Item would put the
    # new file inside it and Compose would still be handed a directory.
    foreach ($s in $staged) {
        if (-not $s[3] -and (Test-Path -LiteralPath $s[1] -PathType Container)) {
            throw "$($s[1]) is a directory where a compose file belongs. Nothing was changed; move it away and retry."
        }
    }
    foreach ($s in $staged) {
        if ($s[3] -and (Test-Path -LiteralPath $s[1] -PathType Container)) { Remove-Item -LiteralPath $s[1] -Force }
    }
    # Replace with ROLLBACK: each existing file is set aside as <name>.eddi-old before its
    # replacement is moved in, and every one is put back if any move fails, so the
    # update is all-or-nothing even when a later Move-Item (locked file, full disk) fails.
    $moved = @()
    try {
        foreach ($s in $staged) {
            $backup = $null
            if (Test-Path -LiteralPath $s[1] -PathType Leaf) {
                $backup = "$($s[1]).eddi-old"
                Move-Item -LiteralPath $s[1] -Destination $backup -Force
            }
            $moved += , @($s[1], $backup)
            Move-Item -LiteralPath $s[0] -Destination $s[1] -Force
            Write-Host "  Updated $($s[2])"
        }
        foreach ($m in $moved) { if ($m[1]) { Remove-Item -LiteralPath $m[1] -Force -ErrorAction SilentlyContinue } }
        $staged = @()
    }
    catch {
        # Restore in reverse order, and REPORT every restore that fails: a backup that
        # could not be put back is kept (<name>.eddi-old) and named, never claimed restored.
        $rollbackErrors = @()
        [Array]::Reverse($moved)
        foreach ($m in $moved) {
            try {
                if ($m[1] -and (Test-Path -LiteralPath $m[1])) { Move-Item -LiteralPath $m[1] -Destination $m[0] -Force -ErrorAction Stop }
                # No original: the file is new in this update. Already absent (the move that
                # failed never created it) is the rolled-back state, not a failure.
                elseif (-not $m[1] -and (Test-Path -LiteralPath $m[0])) { Remove-Item -LiteralPath $m[0] -Force -ErrorAction Stop }
            }
            catch {
                $rollbackErrors += "$($m[0])" + $(if ($m[1]) { " (the original is kept at $($m[1]))" } else { " (a new file that could not be removed)" })
            }
        }
        if ($rollbackErrors.Count -gt 0) {
            Write-Host "  ROLLBACK FAILED. These files could NOT be restored and are left in an inconsistent state:"
            foreach ($e in $rollbackErrors) { Write-Host "    $e" }
            $script:rollbackFailed = $true
        }
        else {
            Write-Host "  A file could not be replaced; every file already replaced was restored."
        }
        throw
    }
}
catch {
    $failed = $true
    # The one place a failure is printed: a checksum or signature refusal (Write-Fail), a
    # directory with files in the way, or the Move-Item error that started a rollback.
    [Console]::Error.WriteLine($_.Exception.Message)
}
finally {
    foreach ($s in $staged) { Remove-Item -LiteralPath $s[0] -Force -ErrorAction SilentlyContinue }
}
if ($failed) { if ($script:rollbackFailed) { exit 4 } elseif ($script:backupBlocked) { exit 5 } elseif ($missing.Count -gt 0) { exit 3 } else { exit 2 } }
# The new files are in place. Not part of the all-or-nothing above: a failure here leaves
# a working install on the password it had.
if ($EnvFile) {
    try {
        foreach ($entry in $Item) {
            $rel, $target = $entry -split '\|', 2
            if ($rel -eq 'docker-compose.yml' -and (Add-MongoRootSecret -EnvFile $EnvFile -ComposePath $target)) {
                Write-Host "  MongoDB still had the public default root password: a generated one is now MONGO_INITDB_ROOT_PASSWORD"
                Write-Host "  in $EnvFile, and the database changes to it as the stack starts."
            }
        }
    }
    catch {
        Write-Warning "MongoDB keeps its public default root password (changeme): $($_.Exception.Message)"
    }
}
exit 0
'@
    $fetchFunctions = (@('Confirm-ReleaseChecksumsSignature', 'Initialize-ReleaseChecksums', 'Confirm-DownloadChecksum', 'Get-VerifiedImagePin', 'Get-StackPassword', 'Get-StoredEnvText', 'Test-DefaultMongoRoot', 'Add-MongoRootSecret', 'Get-MonitoringAssets') | ForEach-Object {
            "function $_ {" + [Environment]::NewLine + (Get-Command -Name $_ -CommandType Function).ScriptBlock.ToString() + [Environment]::NewLine + "}"
        }) -join ([Environment]::NewLine + [Environment]::NewLine)
    ($fetchHead, $fetchFunctions, $fetchMain) -join ([Environment]::NewLine + [Environment]::NewLine) | Set-Content -Path $fetchPath -Encoding UTF8

    # Add to user PATH if not already there (use exact boundary match).
    # SetEnvironmentVariable is a .NET call, so -WhatIf does not cover it the way
    # it covers Set-Content -- without this guard a -WhatIf run still edited the
    # user's PATH permanently, which is exactly what -WhatIf promises not to do.
    try {
        $userPath = [Environment]::GetEnvironmentVariable('PATH', 'User')
        $pathEntries = $userPath -split ';'
        if ($pathEntries -notcontains $EddiDir -and
            $PSCmdlet.ShouldProcess("user PATH", "Append $EddiDir")) {
            [Environment]::SetEnvironmentVariable('PATH', "$userPath;$EddiDir", 'User')
            Write-Ok "CLI wrapper installed (eddi.cmd). Restart terminal to use 'eddi' command."
        }
    }
    catch {
        Write-Information -MessageData "  Tip: Add $EddiDir to your PATH to use 'eddi' command"
    }
}

# -- Main -------------------------------------------------

$startTime = Get-Date

try {
    Write-Banner
    if ($RepairPermissions) {
        # The folder check alone, for an installation that is stopped or should keep
        # running untouched. Needs neither Docker nor the network.
        Write-Section "Install folder permissions"
        if (-not (Test-Path -LiteralPath $EddiDir -PathType Container)) {
            Write-Fail "There is no install folder at $EddiDir. Name the folder EDDI is installed in:  .\install.ps1 -RepairPermissions -EddiDir <folder>"
        }
        if (-not (@(".eddi-config", "docker-compose.yml") | Where-Object { Test-Path -LiteralPath (Join-Path -Path $EddiDir -ChildPath $_) })) {
            Write-Fail "$EddiDir holds no EDDI installation. Nothing was changed. Name the folder EDDI is installed in:  .\install.ps1 -RepairPermissions -EddiDir <folder>"
        }
        Protect-InstallDirectory
        if ($script:InstallDirProtected -eq $false) {
            Write-Fail "The install folder is not fully protected yet; see the message above. No setting was changed."
        }
        if (-not $WhatIfPreference) { Write-Ok "Only you and the administrators of this machine can change $EddiDir. No setting was changed." }
        exit 0
    }
    Test-Prerequisites
    # Before anything in the folder is read, written or run -- a running EDDI included.
    Protect-InstallDirectory

    if ($EddiAlreadyRunning) {
        Write-Section "EDDI Already Running"
        # Ensure .eddi-config exists (may be missing if EDDI was started manually)
        $configPath = Join-Path -Path $EddiDir -ChildPath ".eddi-config"
        if (-not (Test-Path $configPath)) {
            Write-Warn "No .eddi-config found -- creating minimal config for CLI wrapper."
            New-Item -ItemType Directory -Force -Path $EddiDir | Out-Null
            @"
COMPOSE_FILES=$(Join-Path -Path $EddiDir -ChildPath 'docker-compose.yml')
EDDI_PORT=$EddiPort
EDDI_HTTPS_PORT=$EddiHttpsPort
"@ | Set-Content -Path $configPath
        }
        Repair-RunningStack
        Write-DefaultMongoRootWarning
        Write-Success
        Install-CliWrapper
        exit 0
    }

    Step-Database
    Step-Security
    Step-Auth
    Step-Monitoring
    Step-Ports
    Resolve-StackCredential

    Write-ConfigSummary
    if (-not $Local) {
        $ImagePin = Get-VerifiedImagePin -Tag $EddiVersion -RefSource $EddiBranchSource
        if ($ImagePin) { Write-Ok "Image signature verified: labsai/eddi:$EddiVersion is signed by the EDDI release workflow" }
    }
    Get-ComposeFiles

    Start-Eddi
    Wait-ForReady
    Set-FirstLoginPassword
    Confirm-GrafanaLogin
    Write-Success
    Install-CliWrapper
    $elapsed = [math]::Round(((Get-Date) - $startTime).TotalSeconds)
    Write-Information -MessageData "  Total setup time: ${elapsed}s"
    Write-Information -MessageData ""
}
catch {
    if ($ContainersStarted -and -not $Healthy) {
        Write-Information -MessageData ""
        Write-Information -MessageData "⚠️  Setup interrupted. Cleaning up containers..."
        $envFile = Join-Path -Path $EddiDir -ChildPath ".env"
        $cleanupArgs = @("compose")
        if (Test-Path $envFile) { $cleanupArgs += @("--env-file", $envFile) }
        $cleanupArgs += ($ComposeFiles | ForEach-Object { @("-f", $_) }) + @("down")
        & docker @cleanupArgs 2>$null
    }
    throw
}
finally {
    # Scrub vault key from process environment and variable (defense-in-depth)
    Remove-Item Env:\EDDI_VAULT_MASTER_KEY -ErrorAction SilentlyContinue
    Remove-Item Env:\EDDI_VAULT_KEY -ErrorAction SilentlyContinue
    $EddiVaultMasterKey = $null
    $StoredVaultKeyValue = $null
    $KeycloakAdminSecret = $null
    $GrafanaAdminSecret = $null
    $MongoRootSecret = $null
    $MongoRootSecretStored = $null
}
