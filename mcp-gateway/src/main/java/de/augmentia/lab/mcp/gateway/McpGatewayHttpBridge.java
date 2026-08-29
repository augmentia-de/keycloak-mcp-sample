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
 * MCP Gateway HTTP handler using Vert.x HttpServer.
 * Accepts authenticated MCP requests, validates JWT + tool-level scopes,
 * and forwards to the backend SSE MCP server.
 */
@ApplicationScoped
public class McpGatewayHttpBridge {

    private static final Logger log = Logger.getLogger(McpGatewayHttpBridge.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    StdioServerManager serverManager;

    @Inject
    SseServerManager sseServerManager;

    @Inject
    ToolScopePolicy toolScopePolicy;

    @Inject
    JwtAuthenticator jwtAuthenticator;

    private int port = 6090;

    void onStart(@Observes StartupEvent event) throws Exception {
        // Check if we should skip binding (test mode)
        String skipBinding = System.getenv().getOrDefault("MCP_GATEWAY_SKIP_HTTP_BRIDGE", "false");
        if ("true".equalsIgnoreCase(skipBinding)) {
            log.info("Skipping gateway HTTP bridge (test mode)");
            return;
        }

        String portEnv = System.getenv().getOrDefault("GATEWAY_PORT", "6090");
        try {
            port = Integer.parseInt(portEnv);
        } catch (NumberFormatException e) {
            log.warnf("Invalid port %s, defaulting to 6090", portEnv);
            port = 6090;
        }

        if (port == 0) {
            log.info("Gateway HTTP bridge disabled (port=0)");
            return;
        }

        Vertx vertx = Vertx.vertx();
        
        String host = System.getenv().getOrDefault("GATEWAY_HOST", "0.0.0.0");
        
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

        Set<String> userRoles = authenticate(request);
        if (userRoles == null) {
            return;
        }

        request.bodyHandler(body -> {
            String requestBody = body.toString();
            
            try {
                JsonNode json = MAPPER.readTree(requestBody);
                
                String method = json.has("method") ? json.get("method").asText() : "";
                String id = json.has("id") ? json.get("id").asText() : null;
                JsonNode paramsNode = json.has("params") ? json.get("params") : null;
                
                // Handle tools/list - return discovered tools
                if ("tools/list".equals(method)) {
                    handleToolsList(request, id);
                    return;
                }

                // Handle tools/call with authorization check
                if ("tools/call".equals(method) && paramsNode != null && paramsNode.has("name")) {
                    String toolName = paramsNode.get("name").asText();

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

                    // Forward to SSE server
                    Map<String, Object> arguments = null;
                    if (paramsNode.has("arguments")) {
                        arguments = MAPPER.convertValue(paramsNode.get("arguments"), Map.class);
                    }
                    handleToolCall(request, id, toolName, arguments);
                    return;
                }

                // For other methods, try SSE server first, then fall back to stdio
                handleGenericRequest(request, id, method, paramsNode);

            } catch (Exception e) {
                log.errorf(e, "Error processing message");
                sendErrorResponse(request.response(), null, "Invalid request: " + e.getMessage());
            }
        });
    }

    private void handleToolsList(io.vertx.core.http.HttpServerRequest request, String id) {
        try {
            List<Map<String, Object>> tools = toolScopePolicy.getToolsAsMcpList();

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tools", tools);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("jsonrpc", "2.0");
            response.put("id", id);
            response.put("result", result);

            String responseJson = MAPPER.writeValueAsString(response);
            sendJsonResponse(request.response(), 200, responseJson, "application/json");
        } catch (Exception e) {
            log.errorf(e, "Error listing tools");
            sendErrorResponse(request.response(), id, "Failed to list tools: " + e.getMessage());
        }
    }

    private void handleToolCall(io.vertx.core.http.HttpServerRequest request, String id,
                                 String toolName, Map<String, Object> arguments) {
        try {
            String targetServer = toolScopePolicy.getServerName(toolName);

            if (targetServer != null && sseServerManager.isConnected(targetServer)) {
                log.infof("Forwarding tool call to SSE server '%s': %s", targetServer, toolName);
                JsonNode result = sseServerManager.callTool(targetServer, toolName, arguments);

                Map<String, Object> response = new LinkedHashMap<>();
                response.put("jsonrpc", "2.0");
                response.put("id", id);
                response.put("result", convertJsonToJava(result));

                String responseJson = MAPPER.writeValueAsString(response);
                sendJsonResponse(request.response(), 200, responseJson, "application/json");
            } else if (sseServerManager.isConnected("legacy")) {
                log.infof("Forwarding tool call to legacy SSE server: %s", toolName);
                JsonNode result = sseServerManager.callTool("legacy", toolName, arguments);

                Map<String, Object> response = new LinkedHashMap<>();
                response.put("jsonrpc", "2.0");
                response.put("id", id);
                response.put("result", convertJsonToJava(result));

                String responseJson = MAPPER.writeValueAsString(response);
                sendJsonResponse(request.response(), 200, responseJson, "application/json");
            } else {
                // Fallback to stdio server
                log.infof("SSE server not available, forwarding to stdio server: %s", toolName);
                Map<String, Object> paramsForStdio = new LinkedHashMap<>();
                if (arguments != null) {
                    paramsForStdio.put("name", toolName);
                    paramsForStdio.put("arguments", arguments);
                }
                forwardToStdioServer(request, id, "tools/call", paramsForStdio);
            }
        } catch (Exception e) {
            log.errorf(e, "Error calling tool %s", toolName);
            sendErrorResponse(request.response(), id, "Tool call failed: " + e.getMessage());
        }
    }

    private void handleGenericRequest(io.vertx.core.http.HttpServerRequest request, String id,
                                       String method, JsonNode paramsNode) {
        try {
            String targetServer = sseServerManager.firstConnectedName();
            if (targetServer != null && sseServerManager.isConnected(targetServer)) {
                Map<String, Object> params = new HashMap<>();
                if (paramsNode != null) {
                    for (Iterator<Map.Entry<String, JsonNode>> it = paramsNode.fields(); it.hasNext(); ) {
                        Map.Entry<String, JsonNode> entry = it.next();
                        params.put(entry.getKey(), convertJsonToJava(entry.getValue()));
                    }
                }

                JsonNode result = sseServerManager.sendRequest(targetServer, method, params);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("jsonrpc", "2.0");
                response.put("id", id);
                response.put("result", convertJsonToJava(result));

                String responseJson = MAPPER.writeValueAsString(response);
                sendJsonResponse(request.response(), 200, responseJson, "application/json");
            } else {
                Map<String, Object> params = new HashMap<>();
                if (paramsNode != null) {
                    for (Iterator<Map.Entry<String, JsonNode>> it = paramsNode.fields(); it.hasNext(); ) {
                        Map.Entry<String, JsonNode> entry = it.next();
                        params.put(entry.getKey(), convertJsonToJava(entry.getValue()));
                    }
                }
                forwardToStdioServer(request, id, method, params);
            }
        } catch (Exception e) {
            log.errorf(e, "Error handling generic request: %s", method);
            sendErrorResponse(request.response(), id, "Request failed: " + e.getMessage());
        }
    }

    private Set<String> authenticate(io.vertx.core.http.HttpServerRequest request) {
        String authorization = request.getHeader("Authorization");
        Optional<Set<String>> roles = jwtAuthenticator.authenticate(authorization);
        if (roles.isEmpty()) {
            log.warnf("Rejected request without a valid bearer token: %s %s", request.method(), request.path());
            sendUnauthorized(request.response());
            return null;
        }
        return roles.get();
    }

    private void sendUnauthorized(io.vertx.core.http.HttpServerResponse response) {
        response.setStatusCode(401)
            .putHeader("WWW-Authenticate", "Bearer")
            .putHeader("Content-Type", "application/json")
            .end("{\"error\":\"Unauthorized\",\"message\":\"Bearer token is required\"}");
    }

    private void forwardToStdioServer(io.vertx.core.http.HttpServerRequest request, String id,
                                       String method, Map<String, Object> paramsMap) {
        String targetServer = "filesystem";
        StdioServerManager.ManagedServer server;
        try {
            server = serverManager.getOrStartServer(targetServer);
        } catch (Exception e) {
            log.errorf(e, "Failed to start/find server %s", targetServer);
            sendErrorResponse(request.response(), id, e.getMessage());
            return;
        }

        Map<String, Object> rpcRequest = new HashMap<>();
        rpcRequest.put("jsonrpc", "2.0");
        rpcRequest.put("id", id != null ? id : UUID.randomUUID().toString());
        rpcRequest.put("method", method);
        rpcRequest.put("params", (paramsMap == null || paramsMap.isEmpty()) ? Collections.emptyMap() : paramsMap);

        String jsonBody;
        try {
            jsonBody = MAPPER.writeValueAsString(rpcRequest);
        } catch (Exception e) {
            sendErrorResponse(request.response(), id, "Failed to serialize request");
            return;
        }
        log.debugf("Forwarding to stdio server %s: %s", targetServer, jsonBody);

        synchronized (server.stdin()) {
            server.stdin().println(jsonBody);
            server.stdin().flush();
        }

        BlockingQueue<String> responseQueue = new LinkedBlockingQueue<>();
        Thread readerThread = new Thread(() -> {
            try {
                String line = server.stdout().readLine();
                if (line != null && !line.isEmpty()) {
                    responseQueue.put(line);
                } else {
                    responseQueue.put(buildErrorResponse(id, "No response from MCP server"));
                }
            } catch (Exception e) {
                try {
                    responseQueue.put(buildErrorResponse(id, "Error reading: " + e.getMessage()));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "reader-stdio");
        readerThread.setDaemon(true);
        readerThread.start();

        try {
            String responseStr = responseQueue.poll(30, TimeUnit.SECONDS);
            if (responseStr == null) {
                sendErrorResponse(request.response(), id, "Timeout: stdio MCP server did not respond within 30 seconds");
                return;
            }
            sendJsonResponse(request.response(), 200, responseStr, "application/json");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendErrorResponse(request.response(), id, "Interrupted waiting for stdio server response");
        }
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
