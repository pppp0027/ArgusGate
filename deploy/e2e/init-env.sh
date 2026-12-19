#!/usr/bin/env bash
# Generate isolated E2E secrets under deploy/e2e/.runtime/ (ignored by Git).
set -euo pipefail
set +x
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUNTIME_DIR="${SCRIPT_DIR}/.runtime"
mkdir -p "${RUNTIME_DIR}"
chmod 700 "${RUNTIME_DIR}"

sha256_hex() {
  printf '%s' "$1" | sha256sum | cut -d ' ' -f 1
}

NACOS_AUTH_TOKEN="$(openssl rand -base64 48 | tr -d '\n')"
NACOS_AUTH_IDENTITY_KEY="e2e-$(openssl rand -hex 12)"
NACOS_AUTH_IDENTITY_VALUE="$(openssl rand -hex 32)"
NACOS_PASSWORD="E2e!$(openssl rand -hex 16)"
REDIS_PASSWORD="$(openssl rand -hex 32)"
DB_PASSWORD="$(openssl rand -hex 32)"
CENTER_ADMIN_TOKEN="$(openssl rand -hex 24)"
CENTER_ADMIN_TOKEN_HASH="$(sha256_hex "${CENTER_ADMIN_TOKEN}")"
DEMO_API_KEY="$(openssl rand -hex 24)"
DEMO_API_KEY_HASH="$(sha256_hex "${DEMO_API_KEY}")"
FAKE_LLM_API_KEY="$(openssl rand -hex 24)"

cat > "${RUNTIME_DIR}/compose.env" <<EOF
NACOS_NAMESPACE=public
NACOS_USERNAME=nacos
NACOS_PASSWORD=${NACOS_PASSWORD}
NACOS_AUTH_TOKEN=${NACOS_AUTH_TOKEN}
NACOS_AUTH_IDENTITY_KEY=${NACOS_AUTH_IDENTITY_KEY}
NACOS_AUTH_IDENTITY_VALUE=${NACOS_AUTH_IDENTITY_VALUE}
REDIS_PASSWORD=${REDIS_PASSWORD}
ARGUSGATE_CENTER_DB_NAME=argusgate_center
ARGUSGATE_CENTER_DB_USERNAME=argusgate
ARGUSGATE_CENTER_DB_PASSWORD=${DB_PASSWORD}
ARGUSGATE_CENTER_ACTOR=admin
ARGUSGATE_CENTER_ADMIN_TOKEN_HASH=${CENTER_ADMIN_TOKEN_HASH}
E2E_LLM_PROVIDER_KEY=${FAKE_LLM_API_KEY}
EOF

cat > "${RUNTIME_DIR}/secrets.env" <<EOF
E2E_BASE_URL=http://127.0.0.1:8088
E2E_ADMIN_TOKEN=${CENTER_ADMIN_TOKEN}
E2E_API_KEY=${DEMO_API_KEY}
E2E_API_KEY_HASH=${DEMO_API_KEY_HASH}
EOF

chmod 600 "${RUNTIME_DIR}/compose.env" "${RUNTIME_DIR}/secrets.env"
echo "Generated isolated E2E env under ${RUNTIME_DIR} (0600)."
