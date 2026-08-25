#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

echo "=== Recreating Docker containers ==="
docker compose down -v
docker compose up --build -d

echo ""
echo "Waiting for Keycloak to be ready..."
until curl -sf http://localhost:8180/realms/lab > /dev/null 2>&1; do
  sleep 2
done
echo "Keycloak is ready."

echo ""
echo "Services:"
echo "  Keycloak:   http://localhost:8180 (admin/admin)"
echo "  MCP Server: http://localhost:8081/mcp/sse"
