#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

echo "=== Keycloak MCP Server — Docker ==="
echo "  Starting Keycloak + MCP Server..."
echo ""

docker compose up --build "$@"
