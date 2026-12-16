#!/usr/bin/env bash
# Run the 014A real-component drill scenarios against the isolated drill project.
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
RUNTIME_DIR="${ARGUSGATE_DRILL_RUNTIME_DIR:-${TMPDIR:-/tmp}/argusgate-drill-runtime}"
ENV_FILE="${ARGUSGATE_DRILL_ENV_FILE:-$REPO_ROOT/deploy/.env}"
SECRETS_FILE="${ARGUSGATE_DRILL_SECRETS_FILE:-$RUNTIME_DIR/secrets.json}"
PROJECT="${ARGUSGATE_DRILL_PROJECT:-argusgate-drill}"
exec python3 "$REPO_ROOT/deploy/drill/drill.py" --project "$PROJECT" verify \
  --env-file "$ENV_FILE" --secrets-file "$SECRETS_FILE" --runtime-dir "$RUNTIME_DIR" "$@"
