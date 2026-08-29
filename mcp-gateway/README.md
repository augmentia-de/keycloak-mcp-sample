# MCP API Gateway — Demo

> **This is a demonstration project** showing how to build a centralized API gateway/identity-aware proxy for MCP servers with Keycloak OIDC token validation and tool-level authorization.

A Quarkus-based gateway that sits in front of external MCP servers (like `@modelcontextprotocol/server-filesystem`), providing:

- **OIDC Token Validation** via Keycloak JWT authentication
- **Tool-Level Authorization** — granular permissions per tool (read/write/admin)
- **Stdio Transport Bridge** — forwards JSON-RPC messages to stdio-based MCP servers
- **MCP Auth Spec Compliance** — proper `insufficient_scope` error responses

## Architecture

```
┌──────────────┐  Bearer JWT  ┌─────────────────────────────────┐
│  VS Code /   │ ───────────▶ │      MCP API Gateway            │
│  AI Agent    │              │   (Quarkus + OIDC + Stdio)      │
└──────────────┘              │                                 │
                              │  ┌───────────────────────────┐  │
                              │  │ Policy Engine             │  │
                              │  │ - JWT Validation          │  │
                              │  │ - Role-Based Access       │  │
                              │  │ - Tool-to-Scope Mapping   │  │
                              │  └───────────┬───────────────┘  │
                              │              │                   │
                              │  ┌───────────▼───────────────┐  │
                              │  │ Stdio Transport Adapter   │  │
                              │  │ - Manages MCP Server Procs │  │
                              │  │ - JSON-RPC over stdin/stdout│  │
                              │  └───────────┬───────────────┘  │
                              └──────────────┼──────────────────┘
                                             │
                              ┌──────────────▼──────────────┐
                              │ External MCP Servers         │
                              │                             │
                              │ • @modelcontextprotocol/    │
                              │   server-filesystem         │
                              │ • Custom MCP Tools          │
                              └─────────────────────────────┘
                                             │
                              ┌──────────────▼──────────────┐
                              │   Keycloak (OIDC Provider)   │
                              │   Realm: lab                 │
                              └─────────────────────────────┘
```

## Quick Start

### Prerequisites

- Docker + Docker Compose
- Node.js (for running MCP server packages via npx)

### Using Docker Compose

```bash
cd mcp-gateway

# Build and start all services
docker compose up --build -d

# Wait for services to be ready
sleep 15

# Get an access token
KEYCLOAK_URL=http://localhost:8180 TOKEN=$(curl -s \
  -X POST "http://localhost:8180/realms/lab/protocol/openid-connect/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=keycloak-mcp-server" \
  -d "client_secret=keycloak-mcp-secret-change-me-in-prod" \
  -d "username=admin&password=admin" | jq -r '.access_token')

echo "Token obtained: ${TOKEN:0:20}..."

# Test: OIDC Metadata endpoint (no auth required)
curl -s http://localhost:6090/.well-known/oauth-protected-resource | jq

# Test: Send a tool call (read_file requires 'read' role)
curl -s -X POST http://localhost:6090/mcp/messages \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"read_file","arguments":{"path":"/data/workspace/test.txt"}}}'

# Stop everything
docker compose down -v
```

### Standalone Build & Run

```bash
# Build the gateway
mvn clean package -DskipTests

# Start with environment variables
export KEYCLOAK_URL=http://localhost:8180
export GATEWAY_PORT=6090        # public gateway bridge (Vert.x)
export QUARKUS_HTTP_PORT=6091   # internal Quarkus MCP HTTP transport
export MCP_GATEWAY_SERVERS_0_NAME=filesystem
export MCP_GATEWAY_SERVERS_0_COMMAND=npx,@modelcontextprotocol/server-filesystem,/tmp/workspace

java -jar target/mcp-gateway-1.0.0-SNAPSHOT.jar
```

## Endpoints

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/mcp/messages` | POST | Forward JSON-RPC requests to MCP servers |
| `/.well-known/oauth-protected-resource` | GET | OAuth2 Protected Resource Metadata (RFC9728) |

## Tool Authorization Policy

Tools are mapped to required scopes. The policy can be configured per server in `config/mcp-servers/*.json` (effective at runtime) and in `application.properties` (defaults):

| Tool(s) | Required Scope | Default User Can Access | Admin Can Access |
|---------|---------------|-------------------------|------------------|
| `read_file`, `read_multiple_files`, `read_text_file`, `list_directory`, `list_directory_with_sizes`, `directory_tree`, `search_files`, `get_file_info`, `list_allowed_directories` | `read` | ✅ Yes | ✅ Yes |
| `write_file`, `edit_file`, `create_directory`, `move_file` | `write` | ❌ No (with read only) | ✅ Yes |
| `read_media_file` | `admin` | ❌ No (needs admin role) | ✅ Yes |

### Configuration

```properties
# Tool -> scope mappings (filesystem MCP server tool set)
mcp.gateway.policy.read_file=read
mcp.gateway.policy.write_file=write
mcp.gateway.policy.edit_file=write
mcp.gateway.policy.read_media_file=admin

# Default scope for unknown tools
mcp.gateway.policy.default=read
```

When a client lacks the required scope:

```
HTTP/1.1 403 Forbidden
WWW-Authenticate: Bearer error="insufficient_scope", scope="write", resource_metadata="/.well-known/oauth-protected-resource"

{
  "jsonrpc": "2.0",
  "id": 1,
  "error": {
    "code": -32000,
    "message": "insufficient_scope: missing role 'write' for tool 'write_file'",
    "data": { ... }
  }
}
```

## Server Configuration

External MCP servers are configured via environment variables:

```bash
# Server 0 configuration
MCP_GATEWAY_SERVERS_0_NAME=filesystem
MCP_GATEWAY_SERVERS_0_COMMAND=npx,@modelcontextprotocol/server-filesystem,/data/workspace
MCP_GATEWAY_SERVERS_0_WORKSPACE=/data/workspace

# Server 1 configuration (optional, more servers can be added)
MCP_GATEWAY_SERVERS_1_NAME=puppeteer
MCP_GATEWAY_SERVERS_1_COMMAND=npx,@anthropic-ai/mcp-puppeteer
```

## Users and Roles

| User | Password | Roles | Permissions |
|------|----------|-------|-------------|
| `admin` | `admin` | admin, read, write | All tools (incl. `read_media_file`) |
| `reader` | `reader` | read | `read`-scoped tools only |
| `writer` | `writer` | read, write | `read` + `write`-scoped tools |
