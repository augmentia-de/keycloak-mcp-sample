#!/usr/bin/env bash
# ============================================================
#  get-token.sh — Obtain a Keycloak JWT for MCP server access
# ============================================================
#  Usage:
#    ./scripts/get-token.sh              # admin user (default)
#    ./scripts/get-token.sh reader       # reader user
#    ./scripts/get-token.sh writer       # writer user
#
#  Requires: curl, jq
# ============================================================

set -euo pipefail

KEYCLOAK_URL="${KEYCLOAK_URL:-http://localhost:8180}"
REALM="${KEYCLOAK_REALM:-lab}"
CLIENT_ID="${KEYCLOAK_CLIENT_ID:-keycloak-mcp-server}"
CLIENT_SECRET="${KEYCLOAK_CLIENT_SECRET:-keycloak-mcp-secret-change-me-in-prod}"
USERNAME="${1:-admin}"

# Derive password from username (admin/admin, reader/reader, writer/writer)
PASSWORD="$USERNAME"

echo "=== Obtaining token for user: $USERNAME ==="
echo "    Keycloak: $KEYCLOAK_URL"
echo "    Realm:    $REALM"
echo "    Client:   $CLIENT_ID"
echo ""

TOKEN_RESPONSE=$(curl -s -X POST \
  "${KEYCLOAK_URL}/realms/${REALM}/protocol/openid-connect/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=${CLIENT_ID}" \
  -d "client_secret=${CLIENT_SECRET}" \
  -d "username=${USERNAME}" \
  -d "password=${PASSWORD}" \
  -d "scope=openid")

# Check for error
if echo "$TOKEN_RESPONSE" | jq -e '.error' >/dev/null 2>&1; then
  echo "ERROR: Token request failed:"
  echo "$TOKEN_RESPONSE" | jq .
  exit 1
fi

ACCESS_TOKEN=$(echo "$TOKEN_RESPONSE" | jq -r '.access_token')
EXPIRES_IN=$(echo "$TOKEN_RESPONSE" | jq -r '.expires_in')

echo "=== Token obtained ==="
echo "    Expires in: ${EXPIRES_IN}s"
echo ""
echo "--- Access Token (first 80 chars) ---"
echo "${ACCESS_TOKEN:0:80}..."
echo ""

# Decode JWT payload
echo "--- JWT Claims ---"
echo "$ACCESS_TOKEN" | cut -d'.' -f2 | base64 -d 2>/dev/null | jq . 2>/dev/null || \
  echo "$ACCESS_TOKEN" | cut -d'.' -f2 | python3 -c "import sys,base64,json; d=sys.stdin.read().strip(); d+='='*(4-len(d)%4); print(json.dumps(json.loads(base64.urlsafe_b64decode(d)),indent=2))"
echo ""

# Export for subshell usage
export ACCESS_TOKEN

# Test MCP server access
echo "=== Testing MCP server access ==="
echo "GET /mcp/sse (expect 200 with valid token, 401 without)..."
STATUS=$(curl -s -o /dev/null -w "%{http_code}" \
  -H "Authorization: Bearer ${ACCESS_TOKEN}" \
  http://localhost:8081/mcp/sse)
echo "    With token: HTTP $STATUS"

STATUS_NO_TOKEN=$(curl -s -o /dev/null -w "%{http_code}" \
  http://localhost:8081/mcp/sse)
echo "    Without token: HTTP $STATUS_NO_TOKEN"
echo ""

echo "=== Copy token for use with MCP clients ==="
echo "$ACCESS_TOKEN"
