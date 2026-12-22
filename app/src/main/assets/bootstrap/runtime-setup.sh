#!/usr/bin/env bash
set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
export DEBCONF_NONINTERACTIVE_SEEN=true
export NEEDRESTART_MODE=l
export LANG=C.UTF-8
export LC_ALL=C.UTF-8

BOOTSTRAP_VERSION="${OPENCODE_BOOTSTRAP_VERSION:-2}"
STAMP_FILE="/opt/.opencode_bootstrap_v${BOOTSTRAP_VERSION}"
LEGACY_STAMP_FILE="/opt/.opencode_bootstrap_v1"
COMP_DIR="/opt/.opencode_components"
MANIFEST_FILE="/opt/opencode-scripts/components.manifest"
ONLY_IDS="${OPENCODE_ONLY_IDS:-}"
FORCE_SYNC="${OPENCODE_FORCE_SYNC:-0}"

RETRY_DELAYS=(3 5 8 12 15 20)
MAX_RETRIES="${#RETRY_DELAYS[@]}"

log_stage() {
  echo "[stage] $1"
}

log_info() {
  echo "[setup] $1"
}

# Structured progress marker parsed by RuntimeService:
# [progress] percent|doneMb|totalMb|isEstimate|label
emit_progress() {
  local pct="$1"
  local done_mb="$2"
  local total_mb="$3"
  local is_est="$4"
  local label="$5"
  echo "[progress] ${pct}|${done_mb}|${total_mb}|${is_est}|${label}"
}

echo "Kernel: $(uname -a)"
echo "User: $(id)"
ls -ld / /etc /root /opt /tmp || true

for d in /etc/apt/keyrings /root/workspace /root/.config/opencode /root/.local/share/opencode /opt/opencode-runtime "$COMP_DIR" /var/lib/apt/lists/partial /var/cache/apt/archives/partial; do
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
  [ -f /var/lib/apt/lists/.opencode_update_ok ] && \
    find /var/lib/apt/lists/.opencode_update_ok -mmin -360 2>/dev/null | grep -q .
}

apt_update_once() {
  apt-get update -y && touch /var/lib/apt/lists/.opencode_update_ok
}

APT_UPDATED_THIS_RUN=0
apt_update_resumable() {
  local force="${1:-0}"
  if [ "$force" != "force" ] && [ "$APT_UPDATED_THIS_RUN" -eq 1 ]; then
    return 0
  fi
  if [ "$force" != "force" ] && apt_lists_are_fresh; then
    log_info "Package lists are already fresh; skipping redundant apt-get update."
    APT_UPDATED_THIS_RUN=1
    return 0
  fi

  log_stage "Updating Ubuntu package lists..."
  if ! retry_step "package list update" apt_update_once; then
    log_info "Clearing partial apt list downloads and retrying update..."
    rm -rf /var/lib/apt/lists/partial/* || true
    retry_step "clean package list update" apt_update_once
  fi
  APT_UPDATED_THIS_RUN=1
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

  apt_update_resumable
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

ensure_runtime_package_json() {
  if [ ! -f /opt/opencode-runtime/package.json ]; then
    cat > /opt/opencode-runtime/package.json <<'PKGJSON'
{
  "name": "opencode-runtime",
  "private": true,
  "version": "1.0.0"
}
PKGJSON
  fi
}

npm_install_pkg() {
  local pkg_spec="$1"
  ensure_runtime_package_json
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
    --save "$pkg_spec"
}

is_comp_stamped() {
  local id="$1"
  local ver="$2"
  [ -f "${COMP_DIR}/${id}" ] && [ "$(cat "${COMP_DIR}/${id}" 2>/dev/null || true)" = "$ver" ]
}

stamp_comp() {
  local id="$1"
  local ver="$2"
  echo "$ver" > "${COMP_DIR}/${id}"
}

should_process_id() {
  local id="$1"
  if [ -z "$ONLY_IDS" ]; then
    return 0
  fi
  case ",${ONLY_IDS}," in
    *",${id},"*) return 0 ;;
    *) return 1 ;;
  esac
}

install_component() {
  local id="$1"
  local ver="$2"
  local label="$3"
  local kind="$4"
  local spec="$5"

  case "$kind" in
    apt)
      # shellcheck disable=SC2086
      install_batch "$label" $spec
      stamp_comp "$id" "$ver"
      ;;
    npm)
      log_stage "Installing ${label}..."
      retry_step "$label" npm_install_pkg "$spec"
      # Expose any newly installed CLI binaries on /usr/local/bin
      if [ -d /opt/opencode-runtime/node_modules/.bin ]; then
        local b name
        for b in /opt/opencode-runtime/node_modules/.bin/*; do
          [ -e "$b" ] || continue
          name="$(basename "$b")"
          ln -sf "$b" "/usr/local/bin/${name}"
        done
      fi
      stamp_comp "$id" "$ver"
      ;;
    custom)
      case "$spec" in
        gh)
          if [ "$FORCE_SYNC" -eq 1 ] && is_comp_stamped "$id" "$ver" && command -v gh >/dev/null 2>&1; then
            log_info "Already installed: GitHub CLI (gh)"
          elif ! command -v gh >/dev/null 2>&1; then
            log_stage "Configuring GitHub CLI (gh)..."
            install_github_cli_repo
            install_batch "GitHub CLI (gh)" gh
          fi
          stamp_comp "$id" "$ver"
          ;;
        node22)
          local need_node=1 node_major=0
          if command -v node >/dev/null 2>&1; then
            node_major="$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)"
            if [ "$node_major" -ge 22 ] 2>/dev/null; then
              need_node=0
            fi
          fi
          if [ "$need_node" -eq 1 ]; then
            log_stage "Configuring Node.js 22 LTS..."
            install_nodesource_repo
            install_batch "Node.js 22 LTS" nodejs
          else
            log_info "Node.js ${node_major} already installed."
          fi
          stamp_comp "$id" "$ver"
          ;;
        opencode)
          local need_oc=1
          if [ "$FORCE_SYNC" -eq 0 ] && is_comp_stamped "$id" "$ver" && \
             [ -x /opt/opencode-runtime/node_modules/.bin/opencode ] && \
             /opt/opencode-runtime/node_modules/.bin/opencode --version >/dev/null 2>&1; then
            need_oc=0
          elif [ "$FORCE_SYNC" -eq 0 ] && [ ! -f "${COMP_DIR}/${id}" ] && [ -f "$LEGACY_STAMP_FILE" ] && \
               [ -x /opt/opencode-runtime/node_modules/.bin/opencode ] && \
               /opt/opencode-runtime/node_modules/.bin/opencode --version >/dev/null 2>&1; then
            # Seamless first migration from pre-manifest v0.1.6 without re-downloading OpenCode.
            need_oc=0
          fi
          if [ "$need_oc" -eq 1 ]; then
            log_stage "Installing OpenCode CLI (@opencode/cli)..."
            retry_step "OpenCode CLI install" npm_install_pkg "@opencode/cli"
          else
            log_info "OpenCode CLI already installed and verified."
          fi
          ln -sf /opt/opencode-runtime/node_modules/.bin/opencode /usr/local/bin/opencode
          stamp_comp "$id" "$ver"
          ;;
        *)
          log_info "Unknown custom component spec: ${spec}"
          return 1
          ;;
      esac
      ;;
    *)
      log_info "Unknown component kind: ${kind}"
      return 1
      ;;
  esac
}

# Always heal any previously interrupted dpkg/apt state before touching packages.
repair_dpkg

if [ ! -f "$MANIFEST_FILE" ]; then
  log_info "ERROR: Missing components manifest at ${MANIFEST_FILE}"
  exit 1
fi

# Collect pending components and total estimated MB for accurate progress bar reporting.
PENDING_LINES=()
TOTAL_MB=0
while IFS= read -r raw_line || [ -n "$raw_line" ]; do
  raw_line="${raw_line#"${raw_line%%[![:space:]]*}"}"
  [ -z "$raw_line" ] && continue
  case "$raw_line" in \#*) continue ;; esac
  IFS='|' read -r c_id c_ver c_label c_kind c_spec c_mb <<< "$raw_line"
  [ -z "$c_id" ] && continue
  if ! should_process_id "$c_id"; then
    continue
  fi
  if [ "$FORCE_SYNC" -eq 0 ] && is_comp_stamped "$c_id" "$c_ver"; then
    continue
  fi
  PENDING_LINES+=("${c_id}|${c_ver}|${c_label}|${c_kind}|${c_spec}|${c_mb:-1}")
  c_mb_int="${c_mb%.*}"
  TOTAL_MB=$((TOTAL_MB + ${c_mb_int:-1}))
done < "$MANIFEST_FILE"

[ "$TOTAL_MB" -lt 1 ] && TOTAL_MB=1
PENDING_COUNT="${#PENDING_LINES[@]}"

if [ "$PENDING_COUNT" -eq 0 ]; then
  log_info "All components are already up to date."
  emit_progress 100 0 0 0 "All components up to date"
else
  DONE_MB=0
  IDX=0
  for entry in "${PENDING_LINES[@]}"; do
    IFS='|' read -r c_id c_ver c_label c_kind c_spec c_mb <<< "$entry"
    IDX=$((IDX + 1))
    START_PCT=$((DONE_MB * 96 / TOTAL_MB))
    [ "$START_PCT" -gt 95 ] && START_PCT=95
    emit_progress "$START_PCT" "$DONE_MB" "$TOTAL_MB" 1 "Step ${IDX}/${PENDING_COUNT} · ${c_label}"
    install_component "$c_id" "$c_ver" "$c_label" "$c_kind" "$c_spec"
    c_mb_int="${c_mb%.*}"
    DONE_MB=$((DONE_MB + ${c_mb_int:-1}))
    END_PCT=$((DONE_MB * 96 / TOTAL_MB))
    [ "$END_PCT" -gt 96 ] && END_PCT=96
    emit_progress "$END_PCT" "$DONE_MB" "$TOTAL_MB" 1 "Completed ${c_label} (${IDX}/${PENDING_COUNT})"
  done
fi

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

emit_progress 97 "$TOTAL_MB" "$TOTAL_MB" 1 "Verifying installed tools..."
log_stage "Verifying installed versions..."
echo "Ubuntu: $(. /etc/os-release && echo "${PRETTY_NAME:-unknown}")"
command -v node >/dev/null 2>&1 && echo "Node: $(node --version)"
command -v git >/dev/null 2>&1 && echo "Git: $(git --version)"
command -v gh >/dev/null 2>&1 && echo "GitHub CLI: $(gh --version | head -n 1)"
command -v opencode >/dev/null 2>&1 && echo "OpenCode: $(opencode --version)"

echo "${BOOTSTRAP_VERSION}" > "$STAMP_FILE"
if [ -f "$LEGACY_STAMP_FILE" ]; then
  echo "${BOOTSTRAP_VERSION}" > "$LEGACY_STAMP_FILE"
fi

# Clean apt cache ONLY AFTER everything succeeded and stamps are written.
apt-get clean || true
rm -rf /var/lib/apt/lists/* || true

emit_progress 100 "$TOTAL_MB" "$TOTAL_MB" 0 "Setup complete"
log_stage "Setup complete."
