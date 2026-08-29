#!/usr/bin/env bash
# ============================================================
#  start-gateway.sh — Start the MCP API Gateway
# ============================================================
#  Reads one JSON config file per MCP server from a config
#  directory (default: config/mcp-servers). Each server file
#  defines the transport (sse | stdio), the endpoint and the
#  per-tool scope + enable/disable settings.
#
#  Usage:
#    ./scripts/start-gateway.sh                # start the gateway
#    ./scripts/start-gateway.sh --build        # build first, then start
#    ./scripts/start-gateway.sh -b
#    GATEWAY_PORT=6090 KEYCLOAK_URL=http://localhost:8180 ./scripts/start-gateway.sh
#
#  Environment:
#    MCP_GATEWAY_CONFIG_DIR    config dir  (default: config/mcp-servers)
#    GATEWAY_PORT              public gateway bridge port (default: 6090)
#    QUARKUS_HTTP_PORT         internal quarkus http/MCP transport port (default: 6091)
#    KEYCLOAK_URL              Keycloak base URL (default: http://localhost:8180)
#    FILESYSTEM_URL            optional override of the filesystem SSE URL
# ============================================================

set -euo pipefail
cd "$(dirname "$0")/.."

BUILD=0
for arg in "$@"; do
  case "$arg" in
    --build|-b) BUILD=1 ;;
    -h|--help) sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $arg (see ./scripts/start-gateway.sh --help)" >&2; exit 1 ;;
  esac
done

CONFIG_DIR="${MCP_GATEWAY_CONFIG_DIR:-$PWD/config/mcp-servers}"
PORT="${GATEWAY_PORT:-6090}"
KEYCLOAK_URL="${KEYCLOAK_URL:-http://localhost:8180}"

if [[ ! -d "$CONFIG_DIR" ]]; then
  echo "ERROR: Config directory not found: $CONFIG_DIR" >&2
  exit 1
fi

echo "=== MCP API Gateway ==="
echo "  Config dir:  $CONFIG_DIR"
echo "  Port:        $PORT"
echo "  Keycloak:    $KEYCLOAK_URL"
echo ""
echo "  Configured servers:"

if ls "$CONFIG_DIR"/*.json >/dev/null 2>&1; then
  for f in "$CONFIG_DIR"/*.json; do
    [ -e "$f" ] || continue
    if ! jq -e . "$f" >/dev/null 2>&1; then
      echo "    INVALID JSON: $f" >&2
      exit 1
    fi
    name=$(jq -r '.name // empty' "$f")
    [[ -z "$name" ]] && name="$(basename "$f" .json)"
    transport=$(jq -r '.transport // "sse"' "$f")
    url=$(jq -r '.url // "-"' "$f")
    enabled=$(jq -r '.enabled // true' "$f")
    tools=$(jq -r '([.tools | to_entries[] | select(.value.enabled != false)] | length)' "$f")
    disabled=$(jq -r '([.tools | to_entries[] | select(.value.enabled == false)] | length)' "$f")
    echo "    - $name  [$transport]  url=$url  enabled=$enabled  tools=${tools} enabled, ${disabled} disabled"
  done
else
  echo "    (none - gateway will fall back to MCP_GATEWAY_SSE_URL)"
fi

if [[ "$BUILD" == "1" ]]; then
  echo ""
  echo "=== Building gateway ==="
  (cd mcp-gateway && mvn -q package -DskipTests)
fi

JAR="mcp-gateway/target/quarkus-app/quarkus-run.jar"
if [[ ! -f "$JAR" ]]; then
  echo ""
  echo "ERROR: Gateway not built yet. Run with --build first:  ./scripts/start-gateway.sh --build" >&2
  exit 1
fi

echo ""
echo "=== Starting gateway ==="
export MCP_GATEWAY_CONFIG_DIR="$CONFIG_DIR"
export GATEWAY_PORT="$PORT"
export QUARKUS_HTTP_PORT="${QUARKUS_HTTP_PORT:-6091}"
export KEYCLOAK_URL="$KEYCLOAK_URL"

echo "  Gateway bridge:  http://localhost:${PORT}"
echo "  Quarkus http:    http://localhost:${QUARKUS_HTTP_PORT}"
echo "  Keycloak:        $KEYCLOAK_URL"

exec java -jar "$JAR" "$@"