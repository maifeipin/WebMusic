#!/usr/bin/env bash
# Pre-flight validation before starting MediaMetadataGateway in production.
# Verifies UID 1000:1000 mount directory permissions, non-public bind address, and required secrets.
set -euo pipefail

ENV_FILE="${1:-.env}"
if [ -f "$ENV_FILE" ]; then
  # shellcheck disable=SC1090
  set -a; source "$ENV_FILE"; set +a
fi

DATA_DIR_HOST="${GATEWAY_DATA_DIR:-./data}"
BIND_IP="${GATEWAY_BIND_IP:-127.0.0.1}"

echo "=== MediaMetadataGateway Deployment Pre-flight Check ==="

# 1. Prevent accidental 0.0.0.0 exposure
if [ "$BIND_IP" = "0.0.0.0" ] || [ "$BIND_IP" = "::" ]; then
  echo "ERROR: GATEWAY_BIND_IP must not be 0.0.0.0 or :: (bind specific LAN IP such as 10.67.89.105)." >&2
  exit 1
fi
echo "[OK] Bind IP: ${BIND_IP}:${GATEWAY_PORT:-8095}"

# 2. Ensure persistent data directory exists and is owned/writable by container UID 1000:1000
mkdir -p "${DATA_DIR_HOST}/image_cache"
OWNER_UID="$(stat -c '%u' "$DATA_DIR_HOST" 2>/dev/null || echo 'unknown')"
OWNER_GID="$(stat -c '%g' "$DATA_DIR_HOST" 2>/dev/null || echo 'unknown')"
if [ "$OWNER_UID" != "1000" ] || [ "$OWNER_GID" != "1000" ]; then
  echo "[WARN] ${DATA_DIR_HOST} owner is ${OWNER_UID}:${OWNER_GID} (container runs as UID 1000:1000)."
  if [ "$(id -u)" -eq 0 ]; then
    chown -R 1000:1000 "$DATA_DIR_HOST"
    chmod 750 "$DATA_DIR_HOST"
    echo "[FIXED] Updated ownership of ${DATA_DIR_HOST} to 1000:1000."
  else
    echo "ERROR: Run 'sudo chown -R 1000:1000 ${DATA_DIR_HOST}' before starting container." >&2
    exit 1
  fi
else
  echo "[OK] Data directory ${DATA_DIR_HOST} owned by 1000:1000."
fi

# 3. Verify Admin/MCP keys are configured (never echo secret values!)
if [ -z "${ADMIN_API_KEY:-}" ] && [ -z "${GATEWAY_API_KEY:-}" ]; then
  echo "ERROR: ADMIN_API_KEY (or GATEWAY_API_KEY) must be configured in ${ENV_FILE}." >&2
  exit 1
fi
echo "[OK] Admin API key configured."

if [ "${MCP_REQUIRE_API_KEY:-true}" = "true" ] && [ -z "${MCP_API_KEY:-}" ] && [ -z "${GATEWAY_API_KEY:-}" ]; then
  echo "ERROR: MCP_API_KEY (or GATEWAY_API_KEY) must be configured when MCP_REQUIRE_API_KEY=true." >&2
  exit 1
fi
echo "[OK] MCP API key policy valid."

# 4. Warn if TMDB token is still blank (allowed for staged bring-up)
if [ -z "${TMDB_READ_ACCESS_TOKEN:-}" ] && [ -z "${TMDB_API_KEY:-}" ]; then
  echo "[INFO] TMDB credentials not configured yet; local IMDb/Wikidata/ImageProxy remain active."
else
  echo "[OK] TMDB credentials configured."
fi

echo "=== Pre-flight Check Passed ==="
