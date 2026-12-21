#!/usr/bin/env bash
set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
export LANG=C.UTF-8
export LC_ALL=C.UTF-8

BOOTSTRAP_VERSION="${OPENCODE_BOOTSTRAP_VERSION:-1}"
STAMP_FILE="/opt/.opencode_bootstrap_v${BOOTSTRAP_VERSION}"

log_stage() {
  echo "[stage] $1"
}

echo "Kernel: $(uname -a)"
echo "User: $(id)"
ls -ld / /etc /root /opt /tmp || true

for d in /etc/apt/keyrings /root/workspace /root/.config/opencode /root/.local/share/opencode /opt/opencode-runtime; do
  if [ ! -d "$d" ]; then
    mkdir -p "$d"
  fi
done

# Ensure DNS and APT config are present inside proot
if [ ! -s /etc/resolv.conf ]; then
  printf "nameserver 1.1.1.1\nnameserver 8.8.8.8\n" > /etc/resolv.conf
fi

cat > /etc/apt/apt.conf.d/99opencode-proot <<'APTCONF'
APT::Sandbox::User "root";
Acquire::Retries "3";
Dpkg::Options {
   "--force-confdef";
   "--force-confold";
};
APTCONF

log_stage "Updating Ubuntu package lists..."
apt-get update -y

log_stage "Installing core Linux & Git tools..."
apt-get install -y --no-install-recommends \
  ca-certificates \
  curl \
  gnupg \
  git \
  bash \
  jq \
  python3 \
  python3-pip \
  ripgrep \
  openssh-client \
  unzip \
  xz-utils \
  procps

# Install GitHub CLI (gh) from official signed APT repository
if ! command -v gh >/dev/null 2>&1; then
  log_stage "Installing GitHub CLI (gh)..."
  curl -fsSL https://cli.github.com/packages/githubcli-archive-keyring.gpg \
    -o /etc/apt/keyrings/githubcli-archive-keyring.gpg
  chmod go+r /etc/apt/keyrings/githubcli-archive-keyring.gpg
  ARCH="$(dpkg --print-architecture)"
  echo "deb [arch=${ARCH} signed-by=/etc/apt/keyrings/githubcli-archive-keyring.gpg] https://cli.github.com/packages stable main" \
    > /etc/apt/sources.list.d/github-cli.list
  apt-get update -y
  apt-get install -y --no-install-recommends gh
fi

# Install Node.js 22 LTS from official signed NodeSource APT repository
NEED_NODE=1
if command -v node >/dev/null 2>&1; then
  NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]' || echo 0)"
  if [ "$NODE_MAJOR" -ge 22 ]; then
    NEED_NODE=0
  fi
fi

if [ "$NEED_NODE" -eq 1 ]; then
  log_stage "Installing Node.js 22 LTS..."
  curl -fsSL https://deb.nodesource.com/gpgkey/nodesource-repo.gpg.key \
    | gpg --dearmor --yes -o /etc/apt/keyrings/nodesource.gpg
  chmod go+r /etc/apt/keyrings/nodesource.gpg
  echo "deb [signed-by=/etc/apt/keyrings/nodesource.gpg] https://deb.nodesource.com/node_22.x nodistro main" \
    > /etc/apt/sources.list.d/nodesource.list
  apt-get update -y
  apt-get install -y --no-install-recommends nodejs
fi

log_stage "Installing OpenCode CLI (@opencode/cli)..."
if [ ! -f /opt/opencode-runtime/package.json ]; then
  cat > /opt/opencode-runtime/package.json <<'PKGJSON'
{
  "name": "opencode-runtime",
  "private": true,
  "version": "1.0.0"
}
PKGJSON
fi

npm install --prefix /opt/opencode-runtime --no-audit --no-fund --save @opencode/cli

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

# Clean apt cache to save phone storage
apt-get clean
rm -rf /var/lib/apt/lists/*

echo "[stage] Verifying installed versions..."
echo "Ubuntu: $(. /etc/os-release && echo "${PRETTY_NAME:-unknown}")"
echo "Node: $(node --version)"
echo "Git: $(git --version)"
echo "GitHub CLI: $(gh --version | head -n 1)"
echo "OpenCode: $(opencode --version)"

echo "${BOOTSTRAP_VERSION}" > "$STAMP_FILE"
log_stage "Setup complete."
