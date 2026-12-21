#!/usr/bin/env bash
set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
export DEBCONF_NONINTERACTIVE_SEEN=true
export NEEDRESTART_MODE=l
export LANG=C.UTF-8
export LC_ALL=C.UTF-8

BOOTSTRAP_VERSION="${OPENCODE_BOOTSTRAP_VERSION:-1}"
STAMP_FILE="/opt/.opencode_bootstrap_v${BOOTSTRAP_VERSION}"

RETRY_DELAYS=(3 5 8 12 15 20)
MAX_RETRIES="${#RETRY_DELAYS[@]}"

log_stage() {
  echo "[stage] $1"
}

log_info() {
  echo "[setup] $1"
}

echo "Kernel: $(uname -a)"
echo "User: $(id)"
ls -ld / /etc /root /opt /tmp || true

for d in /etc/apt/keyrings /root/workspace /root/.config/opencode /root/.local/share/opencode /opt/opencode-runtime /var/lib/apt/lists/partial /var/cache/apt/archives/partial; do
  if [ ! -d "$d" ]; then
    mkdir -p "$d"
  fi
done

# Ensure DNS and resilient APT config are present inside proot
if [ ! -s /etc/resolv.conf ]; then
  printf "nameserver 1.1.1.1\nnameserver 8.8.8.8\n" > /etc/resolv.conf
fi

write_apt_config() {
  cat > /etc/apt/apt.conf.d/99opencode-proot <<'APTCONF'
APT::Sandbox::User "root";
APT::Get::Fix-Broken "true";
APT::Install-Recommends "false";
APT::Install-Suggests "false";
Acquire::Retries "10";
Acquire::Retries::Delay::Maximum "15";
Acquire::http::Timeout "60";
Acquire::https::Timeout "60";
Acquire::http::Pipeline-Depth "0";
Acquire::Queue-Mode "access";
Acquire::Languages "none";
Dpkg::Options {
   "--force-confdef";
   "--force-confold";
};
APTCONF
}

write_apt_config

# Pure-bash check (works even before procps is installed) so we never strip active locks.
is_pkg_tool_running() {
  local pid comm_path comm
  for comm_path in /proc/[0-9]*/comm; do
    [ -r "$comm_path" ] || continue
    pid="${comm_path#/proc/}"
    pid="${pid%/comm}"
    [ "$pid" = "$$" ] && continue
    IFS= read -r comm < "$comm_path" || continue
    case "$comm" in
      dpkg|apt|apt-get|aptitude|unattended-upgr)
        return 0
        ;;
    esac
  done
  return 1
}

clear_stale_locks() {
  if is_pkg_tool_running; then
    log_info "Package manager appears active; leaving locks intact."
    return 0
  fi
  rm -f /var/lib/dpkg/lock /var/lib/dpkg/lock-frontend /var/lib/apt/lists/lock /var/cache/apt/archives/lock || true
}

needs_dpkg_repair() {
  if ls /var/lib/dpkg/updates/[0-9]* >/dev/null 2>&1; then
    return 0
  fi
  local audit_out
  audit_out="$(dpkg --audit 2>/dev/null || echo "audit-failed")"
  if [ -n "$audit_out" ]; then
    return 0
  fi
  return 1
}

repair_dpkg() {
  clear_stale_locks
  if needs_dpkg_repair; then
    log_stage "Repairing interrupted package state..."
    log_info "Running dpkg --configure -a to resume interrupted installs..."
    dpkg --configure -a --force-confdef --force-confold || true
    log_info "Checking for broken dependencies..."
    apt-get install -f -y --no-install-recommends \
      -o Dpkg::Options::=--force-confdef \
      -o Dpkg::Options::=--force-confold || true
  fi
}

is_pkg_installed() {
  local pkg="$1"
  local status
  status="$(dpkg-query -W -f='${Status}' "$pkg" 2>/dev/null || true)"
  [ "$status" = "install ok installed" ]
}

retry_step() {
  local label="$1"
  shift
  local attempt=1
  local delay_sec=3
  local rc=0

  while true; do
    if "$@"; then
      return 0
    else
      rc=$?
    fi

    if [ "$attempt" -ge "$MAX_RETRIES" ]; then
      log_info "Step '${label}' failed after ${attempt} attempts (last exit code ${rc})."
      return "$rc"
    fi

    delay_sec="${RETRY_DELAYS[$((attempt - 1))]}"
    log_stage "Hiccup during ${label} — auto-resuming (${attempt}/${MAX_RETRIES})..."
    log_info "Command exited with ${rc}; repairing package state and retrying in ${delay_sec}s..."
    repair_dpkg
    sleep "$delay_sec"
    attempt=$((attempt + 1))
  done
}

apt_lists_are_fresh() {
  [ -f /var/lib/apt/lists/.opencode_update_ok ] &&     find /var/lib/apt/lists/.opencode_update_ok -mmin -360 2>/dev/null | grep -q .
}

apt_update_once() {
  apt-get update -y && touch /var/lib/apt/lists/.opencode_update_ok
}

apt_update_resumable() {
  local force="${1:-0}"
  if [ "$force" != "force" ] && apt_lists_are_fresh; then
    log_info "Package lists are already fresh; skipping redundant apt-get update."
    return 0
  fi

  log_stage "Updating Ubuntu package lists..."
  if ! retry_step "package list update" apt_update_once; then
    log_info "Clearing partial apt list downloads and retrying update..."
    rm -rf /var/lib/apt/lists/partial/* || true
    retry_step "clean package list update" apt_update_once
  fi
}

install_batch() {
  local label="$1"
  shift
  local missing=()
  local pkg
  for pkg in "$@"; do
    if ! is_pkg_installed "$pkg"; then
      missing+=("$pkg")
    fi
  done

  if [ "${#missing[@]}" -eq 0 ]; then
    log_info "Already installed: $label"
    return 0
  fi

  log_stage "Installing ${label}..."
  retry_step "$label" apt-get install -y --no-install-recommends \
    -o Dpkg::Options::=--force-confdef \
    -o Dpkg::Options::=--force-confold \
    "${missing[@]}"
}

download_file_resumable() {
  local url="$1"
  local dest="$2"
  local tmp="${dest}.part"

  rm -f "${dest}.tmp" || true
  if curl -fsSL \
    --retry 8 \
    --retry-delay 3 \
    --retry-all-errors \
    --connect-timeout 20 \
    --max-time 120 \
    -C - \
    -o "$tmp" \
    "$url" && [ -s "$tmp" ]; then
    mv -f "$tmp" "$dest"
    return 0
  fi

  # If server rejected resume range or partial file is corrupt, restart clean once.
  rm -f "$tmp" || true
  curl -fsSL \
    --retry 8 \
    --retry-delay 3 \
    --retry-all-errors \
    --connect-timeout 20 \
    --max-time 120 \
    -o "$tmp" \
    "$url"
  [ -s "$tmp" ]
  mv -f "$tmp" "$dest"
}

install_github_cli_repo() {
  local keyring="/etc/apt/keyrings/githubcli-archive-keyring.gpg"
  local list_file="/etc/apt/sources.list.d/github-cli.list"
  local arch repo_line changed=0

  if [ ! -s "$keyring" ]; then
    retry_step "GitHub CLI signing key" \
      download_file_resumable "https://cli.github.com/packages/githubcli-archive-keyring.gpg" "$keyring"
    chmod go+r "$keyring"
    changed=1
  fi

  arch="$(dpkg --print-architecture)"
  repo_line="deb [arch=${arch} signed-by=${keyring}] https://cli.github.com/packages stable main"
  if [ ! -f "$list_file" ] || [ "$(cat "$list_file" 2>/dev/null || true)" != "$repo_line" ]; then
    echo "$repo_line" > "$list_file"
    changed=1
  fi

  if [ "$changed" -eq 1 ] || ! apt-cache show gh >/dev/null 2>&1; then
    apt_update_resumable force
  fi
}

install_nodesource_repo() {
  local raw_key="/etc/apt/keyrings/nodesource-repo.gpg.key"
  local keyring="/etc/apt/keyrings/nodesource.gpg"
  local list_file="/etc/apt/sources.list.d/nodesource.list"
  local repo_line changed=0

  if [ ! -s "$keyring" ]; then
    retry_step "NodeSource signing key" \
      download_file_resumable "https://deb.nodesource.com/gpgkey/nodesource-repo.gpg.key" "$raw_key"
    gpg --dearmor --yes -o "${keyring}.tmp" "$raw_key"
    [ -s "${keyring}.tmp" ]
    mv -f "${keyring}.tmp" "$keyring"
    rm -f "$raw_key" || true
    chmod go+r "$keyring"
    changed=1
  fi

  repo_line="deb [signed-by=${keyring}] https://deb.nodesource.com/node_22.x nodistro main"
  if [ ! -f "$list_file" ] || [ "$(cat "$list_file" 2>/dev/null || true)" != "$repo_line" ]; then
    echo "$repo_line" > "$list_file"
    changed=1
  fi

  if [ "$changed" -eq 1 ] || ! apt-cache show nodejs >/dev/null 2>&1; then
    apt_update_resumable force
  fi
}

npm_install_opencode() {
  NODE_OPTIONS="--max-old-space-size=512" npm install \
    --prefix /opt/opencode-runtime \
    --no-audit \
    --no-fund \
    --no-progress \
    --prefer-offline \
    --fetch-retries=10 \
    --fetch-retry-factor=2 \
    --fetch-retry-mintimeout=2000 \
    --fetch-retry-maxtimeout=30000 \
    --fetch-timeout=60000 \
    --save @opencode/cli
}

# Always heal any previously interrupted dpkg/apt state before touching packages.
repair_dpkg

# Update package index only when needed (and resume cleanly if interrupted).
apt_update_resumable

# Install in small low-memory batches to avoid Android OOM / Phantom Process Killer kills.
# Already-installed packages are skipped automatically on resume, and .deb cache is kept until the end.
install_batch "SSL certificates" ca-certificates
install_batch "curl & GnuPG" curl gnupg
install_batch "Git" git
install_batch "Python 3" python3
install_batch "Python pip" python3-pip
install_batch "shell & search tools" bash jq ripgrep
install_batch "SSH & archive tools" openssh-client unzip xz-utils procps

# Install GitHub CLI (gh) from official signed APT repository
if ! command -v gh >/dev/null 2>&1; then
  log_stage "Configuring GitHub CLI (gh)..."
  install_github_cli_repo
  install_batch "GitHub CLI (gh)" gh
fi

# Install Node.js 22 LTS from official signed NodeSource APT repository
NEED_NODE=1
if command -v node >/dev/null 2>&1; then
  NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)"
  if [ "$NODE_MAJOR" -ge 22 ] 2>/dev/null; then
    NEED_NODE=0
  fi
fi

if [ "$NEED_NODE" -eq 1 ]; then
  log_stage "Configuring Node.js 22 LTS..."
  install_nodesource_repo
  install_batch "Node.js 22 LTS" nodejs
fi

# Install OpenCode CLI (@opencode/cli) with low-memory Node options and npm retries
if [ ! -f /opt/opencode-runtime/package.json ]; then
  cat > /opt/opencode-runtime/package.json <<'PKGJSON'
{
  "name": "opencode-runtime",
  "private": true,
  "version": "1.0.0"
}
PKGJSON
fi

NEED_OPENCODE=1
if [ -x /opt/opencode-runtime/node_modules/.bin/opencode ] && \
   /opt/opencode-runtime/node_modules/.bin/opencode --version >/dev/null 2>&1; then
  NEED_OPENCODE=0
fi

if [ "$NEED_OPENCODE" -eq 1 ]; then
  log_stage "Installing OpenCode CLI (@opencode/cli)..."
  retry_step "OpenCode CLI install" npm_install_opencode
else
  log_info "OpenCode CLI already installed and verified."
fi

# Convenience symlink on PATH
ln -sf /opt/opencode-runtime/node_modules/.bin/opencode /usr/local/bin/opencode

# Default OpenCode configuration using free model out of the box (do not overwrite user edits)
if [ ! -f /root/.config/opencode/opencode.json ]; then
  cat > /root/.config/opencode/opencode.json <<'OCJSON'
{
  "$schema": "https://opencode.ai/config.json",
  "model": "opencode/deepseek-v4.1-flash-free",
  "small_model": "opencode/deepseek-v4.1-flash-free"
}
OCJSON
fi

echo "[stage] Verifying installed versions..."
echo "Ubuntu: $(. /etc/os-release && echo "${PRETTY_NAME:-unknown}")"
echo "Node: $(node --version)"
echo "Git: $(git --version)"
echo "GitHub CLI: $(gh --version | head -n 1)"
echo "OpenCode: $(opencode --version)"

echo "${BOOTSTRAP_VERSION}" > "$STAMP_FILE"

# Clean apt cache ONLY AFTER everything succeeded and stamp is written.
apt-get clean || true
rm -rf /var/lib/apt/lists/* || true

log_stage "Setup complete."
