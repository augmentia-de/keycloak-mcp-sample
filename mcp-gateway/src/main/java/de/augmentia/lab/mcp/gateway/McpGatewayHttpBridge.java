package de.augmentia.lab.mcp.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.jboss.logging.Logger;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpMethod;

import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight MCP Gateway HTTP handler using Vert.x HttpServer.
 * Runs on QUARKUS_HTTP_PORT env var. Set to 0 in tests to skip startup.
 */
@ApplicationScoped
public class McpGatewayHttpBridge {

    private static final Logger log = Logger.getLogger(McpGatewayHttpBridge.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    StdioServerManager serverManager;

    @Inject
    ToolScopePolicy toolScopePolicy;

    /**
     * Port for this bridge. Defaults to 8080.
     * In tests, set to 0 to disable.
     */
    private int port = 8080;

    void onStart(@Observes StartupEvent event) throws Exception {
        // Check if we should skip binding (test mode)
        String skipBinding = System.getenv().getOrDefault("MCP_GATEWAY_SKIP_HTTP_BRIDGE", "false");
        if ("true".equalsIgnoreCase(skipBinding)) {
            log.info("Skipping gateway HTTP bridge (test mode)");
            return;
        }

        String portEnv = System.getenv().getOrDefault("QUARKUS_HTTP_PORT", "8080");
        try {
            port = Integer.parseInt(portEnv);
        } catch (NumberFormatException e) {
            log.warnf("Invalid port %s, defaulting to 8080", portEnv);
            port = 8080;
        }

        if (port == 0) {
            log.info("Gateway HTTP bridge disabled (port=0)");
            return;
        }

        Vertx vertx = Vertx.vertx();
        
        String host = System.getenv().getOrDefault("QUARKUS_HTTP_HOST", "0.0.0.0");
        
        HttpServer server = vertx.createHttpServer();
        server.requestHandler(request -> {
            handleRequest(request);
        }).listen(port, host, result -> {
            if (result.succeeded()) {
                log.infof("MCP Gateway bridge started on %s:%d", host, port);
            } else {
                throw new RuntimeException("Failed to start gateway bridge", result.cause());
            }
        });
    }

    private void handleRequest(io.vertx.core.http.HttpServerRequest request) {
        String path = request.path();
        HttpMethod method = request.method();
        
        if (method == HttpMethod.OPTIONS) {
            sendCorsResponse(request.response(), 204);
            return;
        }

        switch (path) {
            case "/mcp/messages" -> handleMessages(request);
            case "/.well-known/oauth-protected-resource" -> handleOidcMetadata(request);
            default -> {
                log.debugf("Unknown path: %s %s", method, path);
                sendJsonResponse(request.response(), 404, 
                    "{\"error\":\"not_found\"}", "application/json");
            }
        }
    }

    private void handleOidcMetadata(io.vertx.core.http.HttpServerRequest request) {
        String keycloakUrl = System.getenv().getOrDefault("KEYCLOAK_URL", "http://localhost:8180");
        
        String json = "{\n" +
            "  \"resource\": \"https://mcp-gateway.example.com\",\n" +
            "  \"authorization_servers\": [\"" + keycloakUrl + "/realms/lab\"],\n" +
            "  \"scopes_supported\": [\"read\", \"write\", \"admin\"],\n" +
            "  \"jwks_uri\": \"" + keycloakUrl + "/realms/lab/protocol/openid-connect/certs\"\n" +
            "}";
        
        request.response()
            .putHeader("Content-Type", "application/json")
            .end(json);
    }

    private void handleMessages(io.vertx.core.http.HttpServerRequest request) {
        String sessionId = UUID.randomUUID().toString();
        
        request.bodyHandler(body -> {
            String requestBody = body.toString();
            
            try {
                JsonNode json = MAPPER.readTree(requestBody);
                
                String method = json.has("method") ? json.get("method").asText() : "";
                String id = json.has("id") ? json.get("id").asText() : null;
                JsonNode paramsNode = json.has("params") ? json.get("params") : null;
                
                String toolName = null;
                if ("tools/call".equals(method) && paramsNode != null && paramsNode.has("name")) {
                    toolName = paramsNode.get("name").asText();
                }

                Map<String, Object> paramsMap = new HashMap<>();
                if (paramsNode != null) {
                    for (Iterator<Map.Entry<String, JsonNode>> it = paramsNode.fields(); it.hasNext(); ) {
                        Map.Entry<String, JsonNode> entry = it.next();
                        paramsMap.put(entry.getKey(), convertJsonToJava(entry.getValue()));
                    }
                }

                // Authorization check
                if ("tools/call".equals(method) && toolName != null) {
                    Set<String> userRoles = currentUserRoles();
                    
                    if (!toolScopePolicy.hasAccess(toolName, userRoles)) {
                        String requiredScope = toolScopePolicy.getRequiredScope(toolName);
                        
                        String errorJson = buildInsufficientScopeError(id, toolName, requiredScope);
                        
                        request.response()
                            .setStatusCode(403)
                            .putHeader("WWW-Authenticate",
                                "Bearer error=\"insufficient_scope\", scope=\"" + requiredScope + "\"")
                            .putHeader("Content-Type", "application/json")
                            .end(errorJson);
                        
                        return;
                    }
                }

                // Forward to MCP server
                String targetServer = "filesystem";
                StdioServerManager.ManagedServer server;
                try {
                    server = serverManager.getOrStartServer(targetServer);
                } catch (Exception e) {
                    log.errorf(e, "Failed to start/find server %s", targetServer);
                    sendErrorResponse(request.response(), id, e.getMessage());
                    return;
                }

                if (id == null) {
                    id = UUID.randomUUID().toString();
                }

                String requestIdFinal = id;
                String targetServerFinal = targetServer;

                Map<String, Object> rpcRequest = new HashMap<>();
                rpcRequest.put("jsonrpc", "2.0");
                rpcRequest.put("id", requestIdFinal);
                rpcRequest.put("method", method);
                rpcRequest.put("params", paramsMap.isEmpty() ? Collections.emptyMap() : paramsMap);

                String jsonBody = MAPPER.writeValueAsString(rpcRequest);
                log.debugf("Forwarding to %s: %s", targetServerFinal, jsonBody);

                synchronized (server.stdin()) {
                    server.stdin().println(jsonBody);
                    server.stdin().flush();
                }

                BlockingQueue<String> responseQueue = new LinkedBlockingQueue<>();
                
                Thread readerThread = new Thread(() -> {
                    String line;
                    try {
                        line = server.stdout().readLine();
                    } catch (java.io.IOException e) {
                        try { responseQueue.put(buildErrorResponse(requestIdFinal, "Error reading: " + e.getMessage())); } catch (InterruptedException iex) { Thread.currentThread().interrupt(); }
                        return;
                    }
                    if (line != null && !line.isEmpty()) {
                        try { responseQueue.put(line); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    } else {
                        try { responseQueue.put(buildErrorResponse(requestIdFinal, "No response from MCP server")); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    }
                }, "reader-" + targetServerFinal);
                
                readerThread.setDaemon(true);
                readerThread.start();

                String responseStr = responseQueue.poll(30, TimeUnit.SECONDS);
                
                if (responseStr == null) {
                    sendErrorResponse(request.response(), id, "Timeout: MCP server did not respond within 30 seconds");
                    return;
                }

                sendJsonResponse(request.response(), 200, responseStr, "application/json");

            } catch (Exception e) {
                log.errorf(e, "Error processing message");
                sendErrorResponse(request.response(), null, "Invalid request: " + e.getMessage());
            }
        });
    }

    private Set<String> currentUserRoles() {
        Set<String> roles = new HashSet<>();
        // TODO: Integrate with real JWT token via Quarkus SecurityIdentity
        roles.add("admin");
        roles.add("read");
        roles.add("write");
        return roles;
    }

    private Object convertJsonToJava(JsonNode node) {
        if (node.isTextual()) return node.asText();
        if (node.isInt()) return node.asInt();
        if (node.isLong()) return node.asLong();
        if (node.isDouble()) return node.asDouble();
        if (node.isBoolean()) return node.asBoolean();
        if (node.isNull()) return null;
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            node.forEach(n -> list.add(convertJsonToJava(n)));
            return list;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            node.fields().forEachRemaining(e -> map.put(e.getKey(), convertJsonToJava(e.getValue())));
            return map;
        }
        return node.toString();
    }

    private String buildInsufficientScopeError(String id, String toolName, String requiredScope) {
        return "{\n" +
            "  \"jsonrpc\": \"2.0\",\n" +
            "  \"id\": " + (id != null ? "\"" + id + "\"" : "null") + ",\n" +
            "  \"error\": {\n" +
            "    \"code\": -32000,\n" +
            "    \"message\": \"insufficient_scope: missing role '" + requiredScope + "' for tool '" + toolName + "'\",\n" +
            "    \"data\": {\n" +
            "      \"requiredScopes\": [\"" + requiredScope + "\"],\n" +
            "      \"requestedTool\": \"" + toolName + "\",\n" +
            "      \"resourceMetadataUrl\": \"/.well-known/oauth-protected-resource\"\n" +
            "    }\n" +
            "  }\n" +
            "}";
    }

    private String buildErrorResponse(String id, String errorMessage) {
        return "{\n" +
            "  \"jsonrpc\": \"2.0\",\n" +
            "  \"id\": " + (id != null ? "\"" + id + "\"" : "null") + ",\n" +
            "  \"error\": {\n" +
            "    \"code\": -32603,\n" +
            "    \"message\": \"" + escapeJson(errorMessage) + "\"\n" +
            "  }\n" +
            "}";
    }

    private void sendErrorResponse(io.vertx.core.http.HttpServerResponse response, String id, String errorMessage) {
        sendJsonResponse(response, 500, buildErrorResponse(id, errorMessage), "application/json");
    }

    private void sendJsonResponse(io.vertx.core.http.HttpServerResponse response, int statusCode, String json, String contentType) {
        response.setStatusCode(statusCode)
            .putHeader("Content-Type", contentType)
            .end(json);
    }

    private void sendCorsResponse(io.vertx.core.http.HttpServerResponse response, int statusCode) {
        response.setStatusCode(statusCode)
            .putHeader("Access-Control-Allow-Origin", "*")
            .putHeader("Access-Control-Allow-Methods", "POST, GET, OPTIONS")
            .putHeader("Access-Control-Allow-Headers", "Content-Type, Authorization")
            .end();
    }

    private String escapeJson(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
                    .replace("\t", "\\t");
    }
}
