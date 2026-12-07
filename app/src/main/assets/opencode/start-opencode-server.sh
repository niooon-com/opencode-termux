#!/data/data/com.termux/files/usr/bin/bash
# Starts the opencode HTTP server inside Debian so the native chat UI can talk to it.
# This script is kept alive by a TermuxSession; output goes to server.log.

DIR="/data/data/com.termux/files/home/.opencode-termux"
LOG="$DIR/server.log"
export PATH="/data/data/com.termux/files/usr/bin:$PATH"

exec >>"$LOG" 2>&1

echo "=== opencode server starting: $(date) ==="

OC_PATH=$(cat "$DIR/opencode-path" 2>/dev/null | tr -d '\r\n')
if [ -z "$OC_PATH" ]; then
    OC_PATH=$(proot-distro login debian -- bash -lc 'for p in /root/.opencode/bin/opencode /root/.local/bin/opencode /usr/local/bin/opencode; do if [ -x "$p" ]; then echo "$p"; exit 0; fi; done; command -v opencode 2>/dev/null || true' | tr -d '\r' | head -n 1)
fi
if [ -z "$OC_PATH" ]; then
    OC_PATH="/root/.opencode/bin/opencode"
fi

echo "Using opencode binary: $OC_PATH"
exec proot-distro login debian -- "$OC_PATH" serve --port 4096 --hostname 127.0.0.1 --print-logs
