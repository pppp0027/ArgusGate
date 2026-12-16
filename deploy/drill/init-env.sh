#!/usr/bin/env bash
# Generate fresh 0600 drill-only credentials outside version control.
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
RUNTIME_DIR="${ARGUSGATE_DRILL_RUNTIME_DIR:-${TMPDIR:-/tmp}/argusgate-drill-runtime}"
ENV_FILE="${ARGUSGATE_DRILL_ENV_FILE:-$REPO_ROOT/deploy/.env}"
SECRETS_FILE="${ARGUSGATE_DRILL_SECRETS_FILE:-$RUNTIME_DIR/secrets.json}"
PROJECT="${ARGUSGATE_DRILL_PROJECT:-argusgate-drill}"
umask 077
mkdir -p "$RUNTIME_DIR"
chmod 700 "$RUNTIME_DIR"
exec python3 "$REPO_ROOT/deploy/drill/drill.py" --project "$PROJECT" init-env \
  --env-file "$ENV_FILE" --secrets-file "$SECRETS_FILE" "$@"
