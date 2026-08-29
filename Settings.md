# Settings.md — Tool Access Rights Configuration

## 1. Overview

The project enforces tool-level authorization in **two layers**:

| Layer | Component | Purpose |
|-------|-----------|---------|
| 1. Endpoint authentication | `quarkus-oidc` + `quarkus.http.auth.permission` | Every request to `/mcp/*` must present a valid Keycloak JWT |
| 2a. Tool-level authorization (standalone server) | `@RolesAllowed` annotations + quarkus method security | Each `@Tool` method requires a specific realm role |
| 2b. Tool-level authorization (gateway) | `ToolScopePolicy` (mcp-gateway) | Each individual MCP tool (`tools/call`) requires a specific scope/role |

Layer 2a (standalone server, section 6) and Layer 2b (gateway, main sections 3–6) are described in this document. Both use the **realm roles** (`read`, `write`, `admin`) carried in the JWT `roles` claim.

---

## 2. Configuration Files

| File | Module | Content |
|------|--------|---------|
| `mcp-gateway/src/main/resources/application.properties` | `mcp-gateway` | Tool-to-scope mapping (`mcp.gateway.policy.*`), OIDC, default scope |
| `mcp-gateway/src/main/java/.../gateway/ToolScopePolicy.java` | `mcp-gateway` | Policy engine: hardcoded defaults, load/override logic, access checks |
| `mcp-gateway/src/main/java/.../gateway/McpGatewayHttpBridge.java` | `mcp-gateway` | Enforcement point that rejects `tools/call` on missing scope |
| `config/keycloak/realm-export.json` | Keycloak | Realm roles `admin`, `read`, `write`, direct role grant on the `keycloak-mcp-server` client, and user-to-role assignments |
| `src/main/resources/application.properties` | Standalone server | Endpoint auth (`/mcp/*`) + role claim path; per-tool roles via annotations (section 6) |

The scope names in the policy (`read`, `write`, `admin`) are **realm roles** issued by Keycloak. They are extracted from the JWT `roles` claim via:

```properties
quarkus.oidc.roles.role-claim-path=roles
```

---

## 3. The Tool-to-Scope Mapping (`mcp.gateway.policy.*`)

Every property with the prefix `mcp.gateway.policy.` maps one **tool name** to the **required scope** (role), e.g. `mcp.gateway.policy.read_file=read` means "calling the `read_file` tool requires the `read` role".

Default configuration from `mcp-gateway/src/main/resources/application.properties` (matching the tool set of the `@modelcontextprotocol/server-filesystem` SSEServer):

```properties
# ---- Tool Scope Policy Configuration ----
# Maps tool names to required scopes/roles (filesystem MCP server tool set)
mcp.gateway.policy.read_file=read
mcp.gateway.policy.read_multiple_files=read
mcp.gateway.policy.read_text_file=read
mcp.gateway.policy.list_directory=read
mcp.gateway.policy.list_directory_with_sizes=read
mcp.gateway.policy.directory_tree=read
mcp.gateway.policy.search_files=read
mcp.gateway.policy.get_file_info=read
mcp.gateway.policy.list_allowed_directories=read
mcp.gateway.policy.read_media_file=admin
mcp.gateway.policy.write_file=write
mcp.gateway.policy.edit_file=write
mcp.gateway.policy.create_directory=write
mcp.gateway.policy.move_file=write

# Default fallback scope when no mapping exists
mcp.gateway.policy.default=read
```

### Effective mapping table

| Tool | Required scope |
|------|----------------|
| `read_file` | `read` |
| `read_multiple_files` | `read` |
| `read_text_file` | `read` |
| `list_directory` | `read` |
| `list_directory_with_sizes` | `read` |
| `directory_tree` | `read` |
| `search_files` | `read` |
| `get_file_info` | `read` |
| `list_allowed_directories` | `read` |
| `write_file` | `write` |
| `edit_file` | `write` |
| `create_directory` | `write` |
| `move_file` | `write` |
| `read_media_file` | `admin` |
| *(any other/unknown tool)* | `read` (default) |

> **Note:** the effective mapping at runtime is driven by `config/mcp-servers/filesystem.json` (per-server config), which takes precedence over the hardcoded defaults in `populateDefaults()` (`ToolScopePolicy.java`) and the `mcp.gateway.policy.*` properties. All three sources are kept aligned by convention; tool lookup is case-insensitive.

---

## 4. Precedence and Override Rules

Configuration is loaded in `ToolScopePolicy.init()` (`ToolScopePolicy.java:36`):

1. **Hardcoded defaults** are populated first (`populateDefaults()`).
2. Values from `application.properties` are loaded **on top** (`loadFromConfig()`), overriding defaults for the same key.
3. Tool names are stored **lower-cased**; lookup is case-insensitive (`toolName.toLowerCase()`).
4. The **default fallback** is read from `mcp.gateway.policy.default` and falls back to `read` when unset or blank.

So to change the required role for a tool you only need one line — it wins over both the hardcoded default and the shipped properties default:

```properties
mcp.gateway.policy.read_media_file=read   # downgrade read_media_file from admin to read
mcp.gateway.policy.read_file=admin        # restrict read_file to admins
```

---

## 5. Access Check Semantics

`ToolScopePolicy.hasAccess(toolName, userRoles)` (`ToolScopePolicy.java:130`):

1. **No roles → denied** (empty/null role set returns `false`).
2. **`admin` role → allowed for everything** — the admin role bypasses all other mappings.
3. Otherwise the required scope for the tool is looked up (mapping or default) and the user's roles are checked for a case-insensitive match.

| User roles | read_file | list_directory | read_media_file | write_file |
|------------|-----------|----------------|-----------------|------------|
| `read`     | ✅ | ✅ | ❌ | ❌ |
| `read, write` | ✅ | ✅ | ❌ | ✅ |
| `admin`    | ✅ | ✅ | ✅ | ✅ |
| *(no roles)* | ❌ | ❌ | ❌ | ❌ |

---

## 6. Enforcement in the HTTP Bridge

The check happens per JSON-RPC call in `McpGatewayHttpBridge.handleMessages()` (`McpGatewayHttpBridge.java:144`):

```java
if ("tools/call".equals(method) && paramsNode.has("name")) {
    String toolName = paramsNode.get("name").asText();
    Set<String> userRoles = authenticate(request);   // validated JWT roles, 401 if missing/invalid
    if (userRoles == null) return;

    if (!toolScopePolicy.hasAccess(toolName, userRoles)) {
        String requiredScope = toolScopePolicy.getRequiredScope(toolName);
        // -> 403 + WWW-Authenticate header + JSON-RPC error
        return;
    }
    // -> forward to SSE backend server
}
```

On denial the client receives:

```
HTTP/1.1 403 Forbidden
WWW-Authenticate: Bearer error="insufficient_scope", scope="write"
```

plus a JSON-RPC error body containing `requiredScopes`, the requested tool name, and the `/.well-known/oauth-protected-resource` metadata URL, so MCP clients can discover the scopes they are missing.

> **Authentication:** Because the gateway runs its own Vert.x HTTP server (outside the Quarkus OIDC filter chain), the JWT is verified directly in `JwtAuthenticator` (`jose4j`): the Bearer token is checked against the realm JWKS (`<KEYCLOAK_URL>/realms/lab/protocol/openid-connect/certs`), verifying signature, expiry, issuer, and audience, then the `roles` claim is extracted and passed to `ToolScopePolicy.hasAccess(...)`. Requests without a valid token receive `401 Unauthorized` (see the `authenticate()` helper in `McpGatewayHttpBridge.java`).

---

## 6b. Standalone Server — Per-Tool Roles (`@RolesAllowed`)

The standalone server (root module) enforces per-tool rights with Quarkus method security directly on the `@Tool` methods. Permissions are declared in code, not in `application.properties`:

| Tool | Class | Requires |
|------|-------|----------|
| `listFiles` | `ListFilesMcpTool.java:33` | `@RolesAllowed("read")` |
| `readFile` | `ReadFileMcpTool.java:40` | `@RolesAllowed("read")` |
| `writeFile` | `WriteFileMcpTool.java:34` | `@RolesAllowed("write")` |

The beans stay `@Authenticated` at class level; the method annotation is enforced because tool methods are invoked through the CDI proxy, where Quarkus' security interceptor runs. Roles are resolved from the JWT `roles` claim (`quarkus.oidc.roles.role-claim-path=roles`).

### Behavior (verified end-to-end against the `lab` realm)

| Caller | Roles | `listFiles` / `readFile` | `writeFile` |
|--------|-------|--------------------------|-------------|
| `reader` | read | ✅ | ❌ (MCP error, HTTP 200 with JSON-RPC `error`) |
| `writer` | read, write | ✅ | ✅ |
| `admin` | admin, read, write | ✅ | ✅ |

A denied tool call is returned to the MCP client as a JSON-RPC error (`code -32005`, `ForbiddenException`). The `quarkus-mcp-server-oidc` extension can upgrade this to a spec-compliant `insufficient_scope` challenge when configured with an OIDC tenant.

---

## 7. Keycloak Roles and Users

Defined in `config/keycloak/realm-export.json`:

- **Realm roles:** `admin`, `read`, `write`
- Demo users and their realm roles:

| User | Password | Realm roles | Effective tool access |
|------|----------|-------------|------------------------|
| `admin` | `admin` | admin, read, write | everything (admin bypass + mappings) |
| `writer` | `writer` | read, write | read + write tools only |
| `reader` | `reader` | read | read tools only |

Because the client has `fullScopeAllowed: false`, Keycloak only puts roles into an access token that are explicitly granted to the client. Therefore the realm export grants the realm roles **directly** to the `keycloak-mcp-server` client via a plain scope mapping (no OAuth2 client scopes involved):

```json
"scopeMappings": [
  {
    "client": "keycloak-mcp-server",
    "roles": ["read", "write", "admin"]
  }
]
```

This is the whole access-rights setup in Keycloak — realm roles + direct client grant + per-user assignments. There are no custom client scopes.

---

## 8. Related OIDC Properties (Context)

```properties
# JWT audience validation
quarkus.oidc.token.audience=keycloak-mcp-server

# Where roles are read from in the JWT
quarkus.oidc.roles.role-claim-path=roles

# OAuth2 Protected Resource Metadata (MCP Authorization spec)
quarkus.oidc.resource-metadata.enabled=true
quarkus.oidc.resource-metadata.scopes=read,write,admin
```

- `quarkus.oidc.resource-metadata.scopes=read,write,admin` advertises which scopes exist; this is separate from the per-tool mapping and is used for client discovery only.

---

## 9. Quick Reference — Changing Access Rights

| Goal | Change |
|------|--------|
| Lock `read_media_file` to admins only (default) | `mcp.gateway.policy.read_media_file=admin` (already default) |
| Let writers call `read_media_file` | `mcp.gateway.policy.read_media_file=write` |
| Require admin for `read_file` | `mcp.gateway.policy.read_file=admin` |
| Change the fallback for unmapped tools | `mcp.gateway.policy.default=read` |
| Point JWT validation at another Keycloak instance | `KEYCLOAK_URL` (or `QUARKUS_OIDC_AUTH_SERVER_URL`) |
| Override the JWKS endpoint | `KEYCLOAK_JWKS_URL` |
| Enforce a different audience | `QUARKUS_OIDC_TOKEN_AUDIENCE` |

---

## 10. Open Items / Known Limitations

- **Single naming convention:** tool lookup is case-insensitive and all sources (`populateDefaults()`, `application.properties`, per-server JSON) use the snake_case names of the filesystem server tool set.
- **Admin bypass:** any user holding the `admin` realm role can invoke every tool regardless of mapping; there is no way to block an `admin` user from a specific tool.
- **Role claim sources:** roles are read from the top-level `roles` claim with a `realm_access.roles` fallback (both honor the `claim.name`/`claim.path` of the realm's role mapper).
- **Tool set drift:** the per-server tool mapping (`config/mcp-servers/filesystem.json`) must be kept in sync with the actual tools the backend MCP server exposes (`tools/list`). Not-yet-discovered tools keep their `mcp.gateway.policy.*` default scope.