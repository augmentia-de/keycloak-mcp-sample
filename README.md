# Keycloak MCP Server — Demo

> **This is a demonstration project** that shows how to secure MCP endpoints with Keycloak OIDC token authentication. It is **not** intended for production use — the filesystem tools, client secrets, and realm configuration are simplified for learning purposes.

A standalone [Model Context Protocol (MCP)](https://modelcontextprotocol.io) server that exposes filesystem tools — list, read, and write files — over the HTTP/SSE transport. All endpoints are secured with [Keycloak](https://www.keycloak.org/) OIDC token authentication, so only clients presenting a valid JWT can invoke tools.

The entire stack (Keycloak + MCP server) runs via Docker Compose with zero external dependencies.

## How It Works

```
┌─────────────┐     Bearer Token      ┌──────────────────┐
│  MCP Client │ ──────────────────────▶│  MCP Server      │
│  (curl, etc)│                        │  (Quarkus)       │
└─────────────┘                        └────────┬─────────┘
                                                │
                                     validates JWT│
                                                │
                                       ┌────────▼─────────┐
                                       │    Keycloak       │
                                       │  (OIDC Provider)  │
                                       │  Realm: lab       │
                                       └──────────────────┘
```

When a client connects to the MCP SSE endpoint, the Quarkus server extracts the `Authorization: Bearer <token>` header and validates the JWT against the Keycloak `lab` realm. If the token is missing or invalid the server responds with `401 Unauthorized`. If the token is valid but lacks the required role, a `403 Forbidden` with an `insufficient_scope` error is returned, pointing the client to the OAuth2 Protected Resource Metadata endpoint so it can discover how to obtain the right scopes.

## Prerequisites

- Docker + Docker Compose
- `curl` and `jq` (for token scripts and manual testing)

## Quick Start

```bash
cd keycloak-mcp-sample

# 1. Start both Keycloak and the MCP server
docker compose up --build -d

# 2. Wait for Keycloak to be ready (~15 s)
docker compose exec keycloak curl -sf http://localhost:8180/health/ready

# 3. Obtain an access token
./scripts/get-token.sh admin

# 4. Connect to the MCP server with the token
curl -v -H "Authorization: Bearer $(./scripts/get-token.sh admin 2>/dev/null | tail -1)" \
http://localhost:6081/mcp/sse

# 5. Run the security smoke tests
./scripts/test-security.sh
```

## Users and Roles

The `lab` realm ships with three demo users that illustrate role-based access control:

| User     | Password | Roles              | Access                             |
|----------|----------|--------------------|-------------------------------------|
| `admin`  | `admin`  | admin, read, write | All tools (read, write, list)       |
| `reader` | `reader` | read               | readFile, listFiles only            |
| `writer` | `writer` | read, write        | readFile, listFiles, writeFile      |

## Obtaining Tokens

### With the helper script

```bash
./scripts/get-token.sh admin    # Admin — full access
./scripts/get-token.sh reader   # Reader — read only
./scripts/get-token.sh writer   # Writer — read + write
```

### Manually with curl

```bash
curl -s -X POST http://localhost:8180/realms/lab/protocol/openid-connect/token \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=keycloak-mcp-server" \
  -d "client_secret=keycloak-mcp-secret-change-me-in-prod" \
  -d "username=admin" \
  -d "password=admin" \
  -d "scope=openid" | jq -r '.access_token'
```

## Testing the MCP Server

### Unauthenticated (expected: 401)

```bash
curl -v http://localhost:6081/mcp/sse
# HTTP/1.1 401 Unauthorized
```

### With a valid token (expected: 200)

```bash
TOKEN=$(./scripts/get-token.sh admin 2>/dev/null | tail -1)
curl -v -H "Authorization: Bearer $TOKEN" http://localhost:6081/mcp/sse
# HTTP/1.1 200 OK
# event: endpoint
# data: http://localhost:6081/mcp/messages?sessionId=...
```

### Using MCP Inspector

1. Get a token with `./scripts/get-token.sh admin`
2. Open the [MCP Inspector](https://modelcontextprotocol.io/inspector)
3. Enter the SSE URL `http://localhost:6081/mcp/sse`
4. Paste the Bearer token
5. Connect — browse available tools and invoke them interactively

## Available Tools

| Tool        | Required role | Description                                        | Parameters                |
|-------------|---------------|----------------------------------------------------|---------------------------|
| `listFiles` | `read`        | List files and subdirectories in a directory       | `path`                    |
| `readFile`  | `read`        | Read file content with line numbers and pagination | `path`, `offset`, `limit` |
| `writeFile` | `write`       | Write content to a file (creates dirs if needed)   | `path`, `content`         |

Per-tool access is enforced via `@RolesAllowed` on each tool method (Quarkus method security). A caller without the required role receives a JSON-RPC error from the MCP server.

All tools enforce **path traversal prevention** — any attempt to access files outside the configured workspace is rejected with an "access denied" error.

## OIDC Configuration

The Quarkus application is configured via environment variables (see `application.properties`):

```properties
# Protect MCP endpoints
quarkus.http.auth.permission.mcp-endpoints.paths=/mcp/*
quarkus.http.auth.permission.mcp-endpoints.policy=authenticated

# Keycloak as OIDC provider
quarkus.oidc.auth-server-url=${KEYCLOAK_URL}/realms/lab
quarkus.oidc.client-id=keycloak-mcp-server
quarkus.oidc.credentials.secret=${KEYCLOAK_CLIENT_SECRET}

# Token validation
quarkus.oidc.token.audience=keycloak-mcp-server
quarkus.oidc.roles.role-claim-path=roles

# OAuth2 Protected Resource Metadata (MCP Authorization Spec)
quarkus.oidc.resource-metadata.enabled=true
quarkus.oidc.resource-metadata.scopes=read,write,admin
```

## Error Handling

### 401 — Unauthorized

```json
{
  "error": "Unauthorized",
  "message": "Bearer token is required"
}
```

The request is missing an `Authorization: Bearer <token>` header or the token is invalid / expired.

### 403 — Forbidden (insufficient_scope)

```
HTTP/1.1 403 Forbidden
WWW-Authenticate: Bearer error="insufficient_scope", scope="write", resource_metadata="..."
```

The token is valid but does not carry the role required by the requested tool. The `resource_metadata` URL in the response lets MCP clients automatically discover which scopes they need.

## Production Considerations

When deploying beyond local development, review the following:

- **Client secret** — replace the default with a strong random value
- **TLS** — set `sslRequired = "all"` in the realm export
- **Brute-force protection** — already enabled; consider tighter lockout settings
- **User credentials** — mark all passwords as `temporary: true` so users are forced to change them on first login
- **Database** — switch Keycloak from the dev-file store to PostgreSQL

### Example production overrides

```yaml
# docker-compose.prod.yml
services:
  keycloak:
    image: quay.io/keycloak/keycloak:24.0
    command: start
    environment:
      KC_DB: postgres
      KC_DB_URL: jdbc:postgresql://db:5432/keycloak
      KC_HOSTNAME: keycloak.example.com
      KC_PROXY: edge
    secrets:
      - keycloak-admin-password

  lab-mcp:
    environment:
      QUARKUS_OIDC_AUTH_SERVER_URL: https://keycloak.example.com/realms/lab
      QUARKUS_OIDC_CLIENT_SECRET: ${KEYCLOAK_CLIENT_SECRET}
```

## Building

This project builds independently — no parent POM is required.

```bash
# Run tests
mvn clean verify

# Build JVM package
mvn clean package -DskipTests

# Build native image (requires GraalVM)
mvn clean package -Pnative -DskipTests
```

## Docker Images

Three Dockerfile variants are provided:

| Dockerfile              | Strategy       | Use case                    |
|-------------------------|----------------|-----------------------------|
| `Dockerfile.jvm`        | Pre-built jar  | Fast local builds           |
| `Dockerfile.uberjar`    | Uber-jar       | Self-contained jar          |
| `Dockerfile.multistage` | Native image   | Minimal container (~50 MB)  |

## Cleanup

```bash
docker compose down -v   # Remove containers and volumes
```
