#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

export PORT="${PORT:-6081}"
export KEYCLOAK_URL="${KEYCLOAK_URL:-http://localhost:6180}"
export KEYCLOAK_CLIENT_ID="${KEYCLOAK_CLIENT_ID:-keycloak-mcp-server}"
export KEYCLOAK_CLIENT_SECRET="${KEYCLOAK_CLIENT_SECRET:-keycloak-mcp-secret-change-me-in-prod}"
WORKSPACE="./tmp/mcp-workspace"

mkdir -p "$WORKSPACE"
mkdir -p logs

echo "=== Keycloak MCP Server ==="
echo "  Port:     $PORT"
echo "  Workspace: $WORKSPACE"
echo "  SSE:      http://localhost:$PORT/mcp/sse"
echo ""
echo "  Keycloak:  http://localhost:6180 (admin/admin)"
echo "  Realm:     lab"
echo ""
echo "  Get token: ./scripts/get-token.sh admin"
echo ""

exec java -jar target/quarkus-app/quarkus-run.jar \
  -Dquarkus.http.port="$PORT" \
  -mcp.workspace="$WORKSPACE" \
  "$@"
