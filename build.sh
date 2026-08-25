#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

echo "=== MCP Server — Build ==="
mvn clean package -DskipTests "$@"

echo ""
echo "Build successful: target/keycloak-mcp-sample-1.0.0-SNAPSHOT.jar"
echo ""
echo "Start with:  ./start.sh"
echo "Docker with: docker compose up --build"
