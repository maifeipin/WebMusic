#!/usr/bin/env bash
set -euo pipefail

# Phase 1 Step 1: Safe, non-destructive PostgreSQL backup script.
# Supports direct local/remote pg_dump, local Docker exec, or SSH + Docker exec.
# Produces a timestamped custom-format .dump (default) plus a verified .sha256 sidecar.

MODE="auto"
SSH_HOST=""
CONTAINER=""
PG_HOST="${PGHOST:-127.0.0.1}"
PG_PORT="${PGPORT:-5432}"
PG_USER="${PGUSER:-postgres}"
PG_DB="${PGDATABASE:-webmusic}"
OUTPUT_DIR="./backups/postgres"
PREFIX="webmusic_postgres"
FORMAT="c"
VERIFY_RESTORE=0
STRICT_VERIFY=0
DRY_RUN=0

usage() {
  cat <<'EOF'
Usage: backup_prod_db.sh [OPTIONS]

Safe, read-only PostgreSQL backup script with timestamped output and SHA-256 verification.

Options:
  --mode <auto|local|docker|ssh-docker>
                          Execution mode (default: auto)
  --ssh-host <host>       SSH target (e.g. media or root@media)
  --container <name>      Docker container name (e.g. webmusic-postgres)
  --host <host>           PostgreSQL host for local mode (default: $PGHOST or 127.0.0.1)
  --port <port>           PostgreSQL port for local mode (default: $PGPORT or 5432)
  --user <user>           PostgreSQL user (default: $PGUSER or postgres)
  --db <dbname>           PostgreSQL database name (default: $PGDATABASE or webmusic)
  --output-dir <dir>      Backup output directory (default: ./backups/postgres)
  --prefix <prefix>       Output filename prefix (default: webmusic_postgres)
  --format <c|t|p>        pg_dump format: c=custom(.dump), t=tar(.tar), p=plain(.sql) (default: c)
  --verify-restore        Run pg_restore --list (for c/t formats) when pg_restore is available
  --strict-verify         Fail if --verify-restore cannot find pg_restore
  --dry-run               Print planned commands and paths without connecting or writing
  -h, --help              Show this help message

Examples:
  # Dry-run via SSH + Docker container
  ./backup_prod_db.sh --ssh-host media --container webmusic-postgres --dry-run

  # Local Docker container backup
  ./backup_prod_db.sh --container webmusic-postgres --output-dir ./backups/postgres

  # Direct local/network pg_dump
  ./backup_prod_db.sh --host 127.0.0.1 --port 5432 --user postgres --db webmusic
EOF
}

die() {
  echo "ERROR: $*" >&2
  exit 1
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --mode)
      [ "$#" -ge 2 ] || die "--mode requires a value"
      MODE="$2"
      shift 2
      ;;
    --ssh-host)
      [ "$#" -ge 2 ] || die "--ssh-host requires a value"
      SSH_HOST="$2"
      shift 2
      ;;
    --container)
      [ "$#" -ge 2 ] || die "--container requires a value"
      CONTAINER="$2"
      shift 2
      ;;
    --host)
      [ "$#" -ge 2 ] || die "--host requires a value"
      PG_HOST="$2"
      shift 2
      ;;
    --port)
      [ "$#" -ge 2 ] || die "--port requires a value"
      PG_PORT="$2"
      shift 2
      ;;
    --user)
      [ "$#" -ge 2 ] || die "--user requires a value"
      PG_USER="$2"
      shift 2
      ;;
    --db)
      [ "$#" -ge 2 ] || die "--db requires a value"
      PG_DB="$2"
      shift 2
      ;;
    --output-dir)
      [ "$#" -ge 2 ] || die "--output-dir requires a value"
      OUTPUT_DIR="$2"
      shift 2
      ;;
    --prefix)
      [ "$#" -ge 2 ] || die "--prefix requires a value"
      PREFIX="$2"
      shift 2
      ;;
    --format)
      [ "$#" -ge 2 ] || die "--format requires a value"
      FORMAT="$2"
      shift 2
      ;;
    --verify-restore)
      VERIFY_RESTORE=1
      shift
      ;;
    --strict-verify)
      VERIFY_RESTORE=1
      STRICT_VERIFY=1
      shift
      ;;
    --dry-run)
      DRY_RUN=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      die "Unknown argument: $1 (use --help for usage)"
      ;;
  esac
done

case "$FORMAT" in
  c) EXT="dump" ;;
  t) EXT="tar" ;;
  p) EXT="sql" ;;
  *) die "Unsupported --format '$FORMAT' (expected c, t, or p)" ;;
esac

if [ "$MODE" = "auto" ]; then
  if [ -n "$SSH_HOST" ]; then
    if [ -z "$CONTAINER" ]; then
      CONTAINER="webmusic-postgres"
    fi
    MODE="ssh-docker"
  elif [ -n "$CONTAINER" ]; then
    MODE="docker"
  else
    MODE="local"
  fi
fi

case "$MODE" in
  local)
    ;;
  docker)
    [ -n "$CONTAINER" ] || CONTAINER="webmusic-postgres"
    ;;
  ssh-docker)
    [ -n "$SSH_HOST" ] || die "--ssh-host is required when --mode is ssh-docker"
    [ -n "$CONTAINER" ] || CONTAINER="webmusic-postgres"
    ;;
  *)
    die "Unsupported --mode '$MODE' (expected auto, local, docker, or ssh-docker)"
    ;;
esac

detect_sha256_tool() {
  if command -v sha256sum >/dev/null 2>&1; then
    echo "sha256sum"
  elif command -v shasum >/dev/null 2>&1; then
    echo "shasum"
  else
    die "Neither sha256sum nor shasum found on PATH"
  fi
}

TIMESTAMP="$(date -u +%Y%m%d_%H%M%S)"
OUTPUT_FILE="${OUTPUT_DIR}/${PREFIX}_${TIMESTAMP}.${EXT}"
TMP_FILE="${OUTPUT_FILE}.tmp.$$"
SHA_FILE="${OUTPUT_FILE}.sha256"

build_pg_dump_desc() {
  case "$MODE" in
    local)
      printf 'pg_dump -h %q -p %q -U %q -d %q -F %q --no-owner --no-acl' \
        "$PG_HOST" "$PG_PORT" "$PG_USER" "$PG_DB" "$FORMAT"
      ;;
    docker)
      printf 'docker exec %q pg_dump -U %q -d %q -F %q --no-owner --no-acl' \
        "$CONTAINER" "$PG_USER" "$PG_DB" "$FORMAT"
      ;;
    ssh-docker)
      printf 'ssh -o BatchMode=yes -o ConnectTimeout=15 %q -- docker exec %q pg_dump -U %q -d %q -F %q --no-owner --no-acl' \
        "$SSH_HOST" "$CONTAINER" "$PG_USER" "$PG_DB" "$FORMAT"
      ;;
  esac
}

if [ "$DRY_RUN" -eq 1 ]; then
  echo "[DRY-RUN] mode=$MODE"
  echo "[DRY-RUN] command: $(build_pg_dump_desc) > ${OUTPUT_FILE}"
  echo "[DRY-RUN] checksum: ${SHA_FILE}"
  if [ "$VERIFY_RESTORE" -eq 1 ]; then
    echo "[DRY-RUN] restore-list check enabled (format=$FORMAT)"
  fi
  exit 0
fi

SHA_TOOL="$(detect_sha256_tool)"
umask 077
mkdir -p "$OUTPUT_DIR"

cleanup() {
  rm -f "$TMP_FILE"
}
trap cleanup EXIT INT TERM

echo "[$(date -u '+%Y-%m-%dT%H:%M:%SZ')] Starting PostgreSQL backup (mode=$MODE, db=$PG_DB, format=$FORMAT)"

case "$MODE" in
  local)
    command -v pg_dump >/dev/null 2>&1 || die "pg_dump not found on PATH"
    pg_dump -h "$PG_HOST" -p "$PG_PORT" -U "$PG_USER" -d "$PG_DB" -F "$FORMAT" --no-owner --no-acl > "$TMP_FILE"
    ;;
  docker)
    command -v docker >/dev/null 2>&1 || die "docker not found on PATH"
    docker exec "$CONTAINER" pg_dump -U "$PG_USER" -d "$PG_DB" -F "$FORMAT" --no-owner --no-acl > "$TMP_FILE"
    ;;
  ssh-docker)
    command -v ssh >/dev/null 2>&1 || die "ssh not found on PATH"
    ssh -o BatchMode=yes -o ConnectTimeout=15 "$SSH_HOST" \
      "docker exec $(printf '%q' "$CONTAINER") pg_dump -U $(printf '%q' "$PG_USER") -d $(printf '%q' "$PG_DB") -F $(printf '%q' "$FORMAT") --no-owner --no-acl" > "$TMP_FILE"
    ;;
esac

if [ ! -s "$TMP_FILE" ]; then
  die "Backup produced an empty file: $TMP_FILE"
fi

mv "$TMP_FILE" "$OUTPUT_FILE"
trap - EXIT INT TERM

OUTPUT_BASENAME="$(basename "$OUTPUT_FILE")"
SHA_BASENAME="$(basename "$SHA_FILE")"

if [ "$SHA_TOOL" = "sha256sum" ]; then
  (cd "$OUTPUT_DIR" && sha256sum "$OUTPUT_BASENAME" > "$SHA_BASENAME" && sha256sum -c "$SHA_BASENAME")
else
  (cd "$OUTPUT_DIR" && shasum -a 256 "$OUTPUT_BASENAME" > "$SHA_BASENAME" && shasum -a 256 -c "$SHA_BASENAME")
fi

if [ "$VERIFY_RESTORE" -eq 1 ] && [ "$FORMAT" != "p" ]; then
  if command -v pg_restore >/dev/null 2>&1; then
    pg_restore --list "$OUTPUT_FILE" >/dev/null
    echo "Archive structure verified via local pg_restore --list"
  elif [ "$MODE" = "docker" ]; then
    docker exec -i "$CONTAINER" pg_restore --list < "$OUTPUT_FILE" >/dev/null
    echo "Archive structure verified via container pg_restore --list"
  elif [ "$MODE" = "ssh-docker" ]; then
    ssh -o BatchMode=yes -o ConnectTimeout=15 "$SSH_HOST" \
      "docker exec -i $(printf '%q' "$CONTAINER") pg_restore --list" < "$OUTPUT_FILE" >/dev/null
    echo "Archive structure verified via remote container pg_restore --list"
  else
    if [ "$STRICT_VERIFY" -eq 1 ]; then
      die "pg_restore not found for --strict-verify"
    fi
    echo "WARNING: pg_restore not available locally; skipped --list verification" >&2
  fi
fi

FILE_SIZE_BYTES="$(wc -c < "$OUTPUT_FILE" | tr -d '[:space:]')"
echo "Backup completed: $OUTPUT_FILE (${FILE_SIZE_BYTES} bytes)"
echo "Checksum verified: $SHA_FILE"
