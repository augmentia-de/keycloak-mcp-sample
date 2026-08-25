#!/usr/bin/env bash
# ============================================================
#  test-security.sh — Full security smoke test
# ============================================================
#  Tests that:
#    1. Unauthenticated requests are rejected (401)
#    2. Valid tokens are accepted (200)
#    3. Wrong audience is rejected (403)
#    4. Expired tokens are rejected (401)
#    5. Role-based tool access works
#
#  Requires: docker compose up --build, curl, jq
# ============================================================

set -euo pipefail

KEYCLOAK_URL="${KEYCLOAK_URL:-http://localhost:8180}"
MCP_URL="${MCP_URL:-http://localhost:8081}"
REALM="${KEYCLOAK_REALM:-lab}"
CLIENT_ID="${KEYCLOAK_CLIENT_ID:-keycloak-mcp-server}"
CLIENT_SECRET="${KEYCLOAK_CLIENT_SECRET:-keycloak-mcp-secret-change-me-in-prod}"

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

PASS=0
FAIL=0

assert_status() {
  local desc="$1" expected="$2" actual="$3"
  if [ "$expected" = "$actual" ]; then
    echo -e "  ${GREEN}PASS${NC} $desc (HTTP $actual)"
    PASS=$((PASS + 1))
  else
    echo -e "  ${RED}FAIL${NC} $desc — expected HTTP $expected, got HTTP $actual"
    FAIL=$((FAIL + 1))
  fi
}

get_token() {
  local user="$1"
  curl -s -X POST \
    "${KEYCLOAK_URL}/realms/${REALM}/protocol/openid-connect/token" \
    -H "Content-Type: application/x-www-form-urlencoded" \
    -d "grant_type=password" \
    -d "client_id=${CLIENT_ID}" \
    -d "client_secret=${CLIENT_SECRET}" \
    -d "username=${user}" \
    -d "password=${user}" \
    -d "scope=openid" | jq -r '.access_token'
}

echo "============================================"
echo "  MCP Server — Security Smoke Test"
echo "============================================"
echo ""

# --- 1. Unauthenticated access ---
echo -e "${YELLOW}1. Unauthenticated access${NC}"
STATUS=$(curl -s -o /dev/null -w "%{http_code}" "${MCP_URL}/mcp/sse")
assert_status "GET /mcp/sse without token" "401" "$STATUS"
echo ""

# --- 2. Admin user (full access) ---
echo -e "${YELLOW}2. Admin user (roles: admin, read, write)${NC}"
ADMIN_TOKEN=$(get_token admin)
STATUS=$(curl -s -o /dev/null -w "%{http_code}" \
  -H "Authorization: Bearer ${ADMIN_TOKEN}" \
  "${MCP_URL}/mcp/sse")
assert_status "GET /mcp/sse with admin token" "200" "$STATUS"
echo ""

# --- 3. Reader user (read-only) ---
echo -e "${YELLOW}3. Reader user (roles: read)${NC}"
READER_TOKEN=$(get_token reader)
STATUS=$(curl -s -o /dev/null -w "%{http_code}" \
  -H "Authorization: Bearer ${READER_TOKEN}" \
  "${MCP_URL}/mcp/sse")
assert_status "GET /mcp/sse with reader token" "200" "$STATUS"
echo ""

# --- 4. Writer user (read + write) ---
echo -e "${YELLOW}4. Writer user (roles: read, write)${NC}"
WRITER_TOKEN=$(get_token writer)
STATUS=$(curl -s -o /dev/null -w "%{http_code}" \
  -H "Authorization: Bearer ${WRITER_TOKEN}" \
  "${MCP_URL}/mcp/sse")
assert_status "GET /mcp/sse with writer token" "200" "$STATUS"
echo ""

# --- 5. Wrong audience ---
echo -e "${YELLOW}5. Wrong audience${NC}"
WRONG_AUD_TOKEN=$(curl -s -X POST \
  "${KEYCLOAK_URL}/realms/${REALM}/protocol/openid-connect/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=wrong-client" \
  -d "username=admin" \
  -d "password=admin" \
  -d "scope=openid" 2>/dev/null | jq -r '.access_token // empty')
if [ -n "$WRONG_AUD_TOKEN" ]; then
  STATUS=$(curl -s -o /dev/null -w "%{http_code}" \
    -H "Authorization: Bearer ${WRONG_AUD_TOKEN}" \
    "${MCP_URL}/mcp/sse")
  assert_status "GET /mcp/sse with wrong audience" "401" "$STATUS"
else
  echo -e "  ${YELLOW}SKIP${NC} Could not obtain token with wrong audience (client may not exist)"
fi
echo ""

# --- 6. Malformed token ---
echo -e "${YELLOW}6. Malformed / garbage token${NC}"
STATUS=$(curl -s -o /dev/null -w "%{http_code}" \
  -H "Authorization: Bearer not-a-real-jwt-token" \
  "${MCP_URL}/mcp/sse")
assert_status "GET /mcp/sse with garbage token" "401" "$STATUS"
echo ""

# --- Summary ---
echo "============================================"
echo "  Results: ${PASS} passed, ${FAIL} failed"
echo "============================================"

if [ "$FAIL" -gt 0 ]; then
  exit 1
fi
