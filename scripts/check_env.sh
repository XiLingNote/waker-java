#!/usr/bin/env bash
set -euo pipefail

# Pre-flight environment & configuration validator for Waker Java v0.1.1
# Usage:
#   bash scripts/check_env.sh             # Local development / zero-container check
#   bash scripts/check_env.sh --compose   # Docker Compose production stack check

MODE="local"
ENV_FILE=".env"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --compose)
      MODE="compose"
      shift
      ;;
    --env-file)
      ENV_FILE="${2:-.env}"
      shift 2
      ;;
    *)
      echo "Unknown option: $1 (supported: --compose, --env-file <path>)" >&2
      exit 2
      ;;
  esac
done

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

ERRORS=0
WARNINGS=0

err() {
  echo "[ERROR] $*" >&2
  ERRORS=$((ERRORS + 1))
}

warn() {
  echo "[WARN]  $*" >&2
  WARNINGS=$((WARNINGS + 1))
}

info() {
  echo "[INFO]  $*"
}

if [[ ! -f "$ENV_FILE" ]]; then
  err "Missing $ENV_FILE. Run: cp .env.example .env && chmod 600 .env"
else
  info "Found configuration file: $ENV_FILE"
  if command -v stat >/dev/null 2>&1; then
    PERMS="$(stat -c '%a' "$ENV_FILE" 2>/dev/null || stat -f '%Lp' "$ENV_FILE" 2>/dev/null || echo "")"
    if [[ -n "$PERMS" && "$PERMS" != "600" && "$PERMS" != "400" ]]; then
      warn "$ENV_FILE permissions are $PERMS (recommended: chmod 600 $ENV_FILE)"
    fi
  fi
fi

read_env_val() {
  local key="$1"
  local default_val="${2:-}"
  if [[ -n "${!key:-}" ]]; then
    printf '%s' "${!key}"
    return
  fi
  if [[ -f "$ENV_FILE" ]]; then
    local line
    line="$(grep -E "^(export[[:space:]]+)?${key}=" "$ENV_FILE" | tail -n 1 || true)"
    if [[ -n "$line" ]]; then
      local val="${line#*=}"
      val="${val#"${val%%[![:space:]]*}"}"
      val="${val%"${val##*[![:space:]]}"}"
      if [[ "$val" =~ ^\".*\"$ || "$val" =~ ^\'.*\'$ ]]; then
        val="${val:1:${#val}-2}"
      else
        val="${val%%[[:space:]]#*}"
      fi
      printf '%s' "$val"
      return
    fi
  fi
  printf '%s' "$default_val"
}

AUTH_ENABLED="$(read_env_val AUTH_ENABLED true)"
AUTH_JWT_SECRET="$(read_env_val AUTH_JWT_SECRET "")"
LLM_MOCK_ENABLED="$(read_env_val LLM_MOCK_ENABLED false)"
LLM_API_KEY="$(read_env_val LLM_API_KEY "")"
LLM_BASE_URL="$(read_env_val LLM_BASE_URL "https://api.openai.com/v1")"
DB_PASSWORD="$(read_env_val DB_PASSWORD "")"
WAKER_STORAGE_MODE="$(read_env_val WAKER_STORAGE_MODE memory)"
WAKER_SANDBOX_ENABLED="$(read_env_val WAKER_SANDBOX_ENABLED true)"
WAKER_SANDBOX_MODE="$(read_env_val WAKER_SANDBOX_MODE local)"
WAKER_SANDBOX_NETWORK_MODE="$(read_env_val WAKER_SANDBOX_NETWORK_MODE none)"
WAKER_CHANNELS_SECRET_ENCRYPTION_KEY="$(read_env_val WAKER_CHANNELS_SECRET_ENCRYPTION_KEY "")"

if [[ "${AUTH_ENABLED,,}" != "true" ]]; then
  warn "AUTH_ENABLED=false disables console & API authentication. Only use on isolated loopback dev environments."
fi

if [[ "${AUTH_ENABLED,,}" == "true" ]]; then
  if [[ -z "$AUTH_JWT_SECRET" || "${AUTH_JWT_SECRET,,}" == replace-with-* || "$AUTH_JWT_SECRET" == "dev-only-change-me-in-env-file-32bytes-minimum" || "${AUTH_JWT_SECRET,,}" == change_me* ]]; then
    err "AUTH_JWT_SECRET is unset or uses a known placeholder/default secret. Generate one with: openssl rand -hex 32"
  elif (( ${#AUTH_JWT_SECRET} < 32 )); then
    err "AUTH_JWT_SECRET must be at least 32 bytes (current length: ${#AUTH_JWT_SECRET})"
  fi
fi

if [[ "$MODE" == "compose" || "${WAKER_STORAGE_MODE,,}" == "jdbc" ]]; then
  if [[ -z "$DB_PASSWORD" || "${DB_PASSWORD,,}" == replace-with-* || "${DB_PASSWORD,,}" == "change_me" || "${DB_PASSWORD,,}" == "change_me_in_env" ]]; then
    err "DB_PASSWORD is unset or uses a known placeholder/default password. Set a strong PostgreSQL password in .env"
  fi
fi

if [[ "${LLM_MOCK_ENABLED,,}" == "true" ]]; then
  info "LLM_MOCK_ENABLED=true (running in zero-credential simulated LLM demo mode)"
else
  if [[ ! "$LLM_BASE_URL" =~ ^https?:// ]]; then
    err "LLM_BASE_URL ('$LLM_BASE_URL') must start with http:// or https://"
  fi
  if [[ "${LLM_API_KEY,,}" == replace-with-* ]]; then
    err "LLM_API_KEY still uses the .env.example placeholder. Set a real key or set LLM_MOCK_ENABLED=true"
  elif [[ -z "$LLM_API_KEY" ]]; then
    warn "LLM_API_KEY is empty while LLM_MOCK_ENABLED=false (only valid for keyless local gateways such as Ollama)"
  fi
fi

if [[ "$MODE" == "compose" ]]; then
  if ! command -v docker >/dev/null 2>&1; then
    err "docker command not found"
  elif ! docker compose version >/dev/null 2>&1; then
    err "docker compose v2 plugin not available"
  else
    info "Docker Compose detected: $(docker compose version --short 2>/dev/null || echo 'available')"
  fi
  if [[ -z "$DB_PASSWORD" || "${DB_PASSWORD,,}" == replace-with-* ]]; then
    err "DB_PASSWORD is unset or still uses the .env.example placeholder for Docker Compose PostgreSQL"
  fi
else
  if ! command -v java >/dev/null 2>&1; then
    err "java command not found (JDK 21+ required for local execution)"
  else
    JAVA_MAJOR="$(java -version 2>&1 | awk -F '[\".]' '/version/ {print $2; exit}')"
    if [[ -n "$JAVA_MAJOR" && "$JAVA_MAJOR" -lt 21 ]]; then
      err "JDK 21+ required (detected Java major version: $JAVA_MAJOR)"
    else
      info "Detected Java major version: ${JAVA_MAJOR:-unknown}"
    fi
  fi
  if [[ "${WAKER_STORAGE_MODE,,}" == "jdbc" && "${DB_PASSWORD,,}" == replace-with-* ]]; then
    err "DB_PASSWORD still uses the .env.example placeholder while WAKER_STORAGE_MODE=jdbc"
  fi
fi

if [[ "${WAKER_SANDBOX_ENABLED,,}" == "true" ]]; then
  if [[ "$MODE" == "compose" && "${WAKER_SANDBOX_MODE,,}" == "local" ]]; then
    warn "WAKER_SANDBOX_MODE=local runs tool subprocesses inside waker-server. Keep HITL auto/ask enabled (default for trusted teams & DWS/Lark CLI mounts)."
  elif [[ "$MODE" == "compose" && "${WAKER_SANDBOX_MODE,,}" == "docker" ]]; then
    warn "WAKER_SANDBOX_MODE=docker inside Docker Compose (Docker-out-of-Docker) requires mounting /var/run/docker.sock and using an identical host bind-mount path for WAKER_WORKSPACE_ROOT (see SECURITY.md)."
  fi
  if [[ "${WAKER_SANDBOX_MODE,,}" == "docker" && "${WAKER_SANDBOX_NETWORK_MODE,,}" != "none" ]]; then
    warn "WAKER_SANDBOX_NETWORK_MODE='$WAKER_SANDBOX_NETWORK_MODE' allows outbound network access from sandbox containers (recommended: none)."
  fi
fi

if [[ "$MODE" == "compose" && -z "$WAKER_CHANNELS_SECRET_ENCRYPTION_KEY" ]]; then
  warn "WAKER_CHANNELS_SECRET_ENCRYPTION_KEY is empty; channel secrets will derive encryption key from AUTH_JWT_SECRET. Set a dedicated 32-byte key so JWT rotation does not invalidate stored channel credentials."
fi

if (( ERRORS > 0 )); then
  echo "Pre-flight check FAILED with $ERRORS error(s) and $WARNINGS warning(s)." >&2
  exit 1
fi

info "Pre-flight check PASSED ($WARNINGS warning(s))."
