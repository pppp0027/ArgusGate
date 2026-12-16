#!/usr/bin/env bash
# Print the isolated drill project's container and readiness summary.
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PROJECT="${ARGUSGATE_DRILL_PROJECT:-argusgate-drill}"
ENV_FILE="${ARGUSGATE_DRILL_ENV_FILE:-$REPO_ROOT/deploy/.env}"
exec python3 "$REPO_ROOT/deploy/drill/drill.py" --project "$PROJECT" status \
  --env-file "$ENV_FILE" "$@"
