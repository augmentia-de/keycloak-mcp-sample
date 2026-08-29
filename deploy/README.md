# MCP Demo Stack — Docker Compose Files

Drei modulare Docker Compose Dateien, die jeweils eine Schicht des Stacks definieren. Sie funktionieren **unabhängig** und lassen sich **kombinieren**.

## Layer-Übersicht

| Datei | Schicht | Container | Port | Beschreibung |
|-------|---------|-----------|------|--------------|
| `keycloak.yml` | 1 (Identity) | `lab-keycloak` | 8180 | Keycloak OIDC Provider mit Realm `lab` |
| `sample-tools.yml` | 2 (Sample) | `keycloak-mcp-server` | 6081 | Originaler MCP Server mit eingebauten Tools |
| `gateway.yml` | 3 (Gateway) | `mcp-gateway` | 6090 | Token-validierender Proxy + Filesystem-Server |

## Quick Start

### Alle Schichten starten (Empfohlen)

```bash
cd ..
./deploy/run.sh all
```

Oder direkt:

```bash
docker compose \
  -f deploy/keycloak.yml \
  -f deploy/sample-tools.yml \
  -f deploy/gateway.yml up --build -d
```

### Einzelne Schicht starten

```bash
./deploy/run.sh keycloak       # Nur Keycloak
./deploy/run.sh sample-tools   # Original MCP Server
./deploy/run.sh gateway        # Gateway + Filesystem
```

### Stoppen

```bash
./deploy/run.sh stop
```

## Endpunkte nach dem Start

| Service | URL | Zugang |
|---------|-----|--------|
| Keycloak Admin Console | http://localhost:8180 | admin/admin |
| Sample MCP Server SSE | http://localhost:6081/mcp/sse | JWT required |
| Sample MCP Server HTTP | http://localhost:6081/mcp | JWT required |
| MCP API Gateway | http://localhost:6090/mcp | JWT required |
| Gateway OAuth Metadata | http://localhost:6090/.well-known/oauth-protected-resource | Keine Auth |

## Wie die Kombination funktioniert

Docker Compose V2 unterstützt mehrere `-f` Flags. Alle Dienste landen in einem gemeinsamen Stack (`mcp-demo`) und teilen sich ein standard Bridge-Network. Services referenziereninander per Service-Name als hostname (z.B. `http://keycloak:8180`).

```
┌──────────────┐     ┌──────────────────────────────┐     ┌─────────────────┐
│              │     │      docker compose          │     │                 │
│   keycloak   │────▶├── deploy/keycloak.yml         │────▶│ lab-keycloak    │
│   .yml       │     ├── deploy/sample-tools.yml     │     │ :8180           │
└──────────────┘     ├── deploy/gateway.yml          │     │                 │
                     │                          │     │  ┌──────────────┐  │
                     └──────────────────────────┘     │  │ mcp-stack-net│  │
                                                      │  └──────────────┘  │
                     ┌─────────────────────────────┐ │                    │
                     │                              │ │ ┌──────────────┐  │
│      keycloak-mcp-server      │ │ │ mcp-gateway  │  │
│      :6081                    │ │ │ :6090        │  │
                     │                              │ │ │                │  │
                     └─────────────────────────────┘ │ └────────────────┘  │
                                                     └────────────────────┘
```
