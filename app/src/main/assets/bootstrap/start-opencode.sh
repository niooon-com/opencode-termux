#!/usr/bin/env bash
set -euo pipefail

export LANG=C.UTF-8
export LC_ALL=C.UTF-8
export HOME=/root
export XDG_CONFIG_HOME=/root/.config
export XDG_DATA_HOME=/root/.local/share
export XDG_CACHE_HOME=/root/.cache
export XDG_STATE_HOME=/root/.local/state
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/opt/opencode-runtime/node_modules/.bin"

export PROXY_HOST="${PROXY_HOST:-127.0.0.1}"
export PROXY_PORT="${PROXY_PORT:-3000}"
export OPENCODE_HOST="${OPENCODE_HOST:-127.0.0.1}"
export OPENCODE_PORT="${OPENCODE_PORT:-4096}"

if [ -z "${OPENCODE_SERVER_PASSWORD:-}" ]; then
  echo "ERROR: OPENCODE_SERVER_PASSWORD environment variable is required."
  exit 1
fi

for d in /root/workspace /root/.config/opencode /root/.local/share/opencode; do
  [ -d "$d" ] || mkdir -p "$d"
done

if [ ! -s /etc/resolv.conf ]; then
  printf "nameserver 1.1.1.1\nnameserver 8.8.8.8\n" > /etc/resolv.conf
fi

if [ ! -f /root/.config/opencode/opencode.json ]; then
  cat > /root/.config/opencode/opencode.json <<'OCJSON'
{
  "$schema": "https://opencode.ai/config.json",
  "model": "opencode/deepseek-v4.1-flash-free",
  "small_model": "opencode/deepseek-v4.1-flash-free"
}
OCJSON
fi

cd /root/workspace

if ! command -v opencode >/dev/null 2>&1; then
  echo "opencode binary missing; reinstalling @opencode/cli..."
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
  ln -sf /opt/opencode-runtime/node_modules/.bin/opencode /usr/local/bin/opencode
fi

exec node /opt/opencode-scripts/local-proxy.mjs
