package de.augmentia.lab.mcp.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Connects to one or more external MCP servers via SSE transport and forwards
 * JSON-RPC messages. Server definitions come from {@link McpServerConfigLoader}
 * (one JSON file per server). When no config files exist, a single legacy
 * server is used (env {@code MCP_GATEWAY_SSE_URL}, default
 * {@code http://localhost:3001/sse}).
 */
@ApplicationScoped
public class SseServerManager {

    private static final Logger log = Logger.getLogger(SseServerManager.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LEGACY_SERVER = "legacy";

    /** A single SSE session to one MCP server. Instances are immutable; the
     * current state of a server is replaced atomically via the sessions map. */
    public record SseSession(String name, String configUrl, String mcpEndpoint, String sessionId,
                             List<Map<String, Object>> tools, boolean connected) {
    }

    @Inject
    McpServerConfigLoader configLoader;

    private Vertx vertx;
    private HttpClient httpClient;
    private String legacyUrl;

    private final ConcurrentHashMap<String, SseSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<JsonNode>> pendingResponses = new ConcurrentHashMap<>();

    @PostConstruct
    void init() {
        this.vertx = Vertx.vertx();
        this.httpClient = vertx.createHttpClient();
        this.legacyUrl = System.getenv().getOrDefault(
                "MCP_GATEWAY_SSE_URL", "http://localhost:3001/sse");
    }

    /**
     * Connect to all enabled, configured SSE servers. Falls back to the single
     * legacy {@code MCP_GATEWAY_SSE_URL} server when no config files exist.
     */
    public void connectAll() {
        List<ServerConfig> sseServers = configLoader.getSseServers();
        if (sseServers.isEmpty()) {
            log.infof("No SSE servers configured via config files - falling back to legacy URL %s", legacyUrl);
            connectSession(LEGACY_SERVER, legacyUrl);
            return;
        }
        for (ServerConfig config : sseServers) {
            connectSession(config.name(), config.url());
        }
    }

    /**
     * Connect to one SSE endpoint (blocking, during startup) and discover its
     * tools. Failed servers are logged but do not stop the gateway.
     */
    public void connectSession(String name, String url) {
        try {
            SseSession session = connect(name, url);
            if (session != null) {
                sessions.putIfAbsent(name, session);
                List<Map<String, Object>> discovered = discoverTools(session);
                sessions.replace(name, session, new SseSession(name, url, session.mcpEndpoint(), session.sessionId(),
                        discovered, true));
                log.infof("SSE server '%s' ready: %d tool(s) discovered", name, discovered.size());
            }
        } catch (Exception e) {
            log.errorf(e, "Failed to connect to SSE server '%s' at %s", name, url);
        }
    }

    private SseSession connect(String name, String url) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicReference<String> endpointRef = new AtomicReference<>();
        AtomicReference<String> sessionIdRef = new AtomicReference<>();

        URI uri = URI.create(url);
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 80;
        String path = uri.getPath().isEmpty() ? "/" : uri.getPath();

        log.infof("Connecting to SSE server '%s' at %s:%d%s", name, host, port, path);

        httpClient.request(HttpMethod.GET, port, host, path)
                .onSuccess(request -> {
                    request.putHeader("Accept", "text/event-stream");
                    request.send()
                        .onSuccess(response -> {
                            if (response.statusCode() != 200) {
                                log.errorf("SSE connection to '%s' failed with status: %d", name, response.statusCode());
                                latch.countDown();
                                return;
                            }
                            sessionIdRef.set(response.getHeader("mcp-session-id"));
                            response.handler(buffer -> handleSseChunk(name, buffer.toString(), endpointRef, latch));
                            response.endHandler(end -> {
                                SseSession existing = sessions.get(name);
                                if (existing != null) {
                                    log.warnf("SSE connection to '%s' closed", name);
                                    sessions.replace(name, existing,
                                            new SseSession(name, url, existing.mcpEndpoint(),
                                                    existing.sessionId(), existing.tools(), false));
                                }
                            });
                        })
                        .onFailure(err -> {
                            log.errorf(err, "Failed to send SSE request to '%s'", name);
                            latch.countDown();
                        });
                        })
                .onFailure(err -> {
                    log.errorf(err, "Failed to connect to SSE endpoint '%s'", name);
                    latch.countDown();
                });

        if (!latch.await(10, TimeUnit.SECONDS)) {
            log.warnf("Timed out connecting to SSE server '%s'", name);
            return null;
        }

        String endpoint = endpointRef.get();
        if (endpoint == null) {
            log.warnf("SSE server '%s' never sent an endpoint event", name);
            return null;
        }

        return new SseSession(name, url, endpoint, sessionIdRef.get(), List.of(), true);
    }

    private final Map<String, StringBuilder> sseBuffers = new ConcurrentHashMap<>();

    /**
     * Feed raw SSE chunks for a server. Events are separated by blank lines and
     * may span TCP chunks, so complete events are buffered and parsed only when
     * fully received.
     */
    private void handleSseChunk(String name, String chunk, AtomicReference<String> endpointRef, CountDownLatch latch) {
        StringBuilder buf = sseBuffers.computeIfAbsent(name, k -> new StringBuilder());
        synchronized (buf) {
            buf.append(chunk);
            String text = buf.toString();
            int idx;
            while ((idx = text.indexOf("\n\n")) != -1) {
                String event = text.substring(0, idx);
                text = text.substring(idx + 2);
                parseSseEvent(name, event, endpointRef, latch);
            }
            buf.setLength(0);
            buf.append(text);
        }
    }

    private void parseSseEvent(String name, String event, AtomicReference<String> endpointRef, CountDownLatch latch) {
        String[] lines = event.split("\n");
        String eventType = null;
        StringBuilder eventData = new StringBuilder();

        for (String line : lines) {
            if (line.startsWith("event: ")) {
                eventType = line.substring(7).trim();
            } else if (line.startsWith("data: ")) {
                eventData.append(line.substring(6));
            }
        }

        String eventBody = eventData.toString();
        if (eventBody.isEmpty()) {
            return;
        }

        if ("endpoint".equals(eventType)) {
            if (endpointRef.get() == null) {
                endpointRef.set(eventBody);
                latch.countDown();
            }
            return;
        }

        // JSON-RPC response (or notification) delivered over the SSE stream
        try {
            JsonNode json = MAPPER.readTree(eventBody);
            if (json.has("id")) {
                String id = json.get("id").asText();
                CompletableFuture<JsonNode> future = pendingResponses.remove(id);
                if (future != null) {
                    future.complete(json);
                }
            }
        } catch (Exception e) {
            log.debugf("SSE event (not JSON): type=%s, data=%s", eventType, eventBody);
        }
    }

    public boolean isConnected(String name) {
        SseSession session = sessions.get(name);
        return session != null && session.connected();
    }

    public boolean hasConnectedSessions() {
        return sessions.values().stream().anyMatch(SseSession::connected);
    }

    /** First connected session name (insertion order), or null. Used for generic requests. */
    public String firstConnectedName() {
        return sessions.entrySet().stream()
                .filter(e -> e.getValue().connected())
                .map(Map.Entry::getKey)
                .findFirst().orElse(null);
    }

    public SseSession getSession(String name) {
        return sessions.get(name);
    }

    public Map<String, List<Map<String, Object>>> getDiscoveredToolsBySession() {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        for (Map.Entry<String, SseSession> e : sessions.entrySet()) {
            result.put(e.getKey(), e.getValue().tools());
        }
        return result;
    }

    // --------------------------------------------------------------------
    // Legacy single-server helpers (still used when no config files exist)
    // --------------------------------------------------------------------

    public boolean isConnected() {
        return isConnected(LEGACY_SERVER);
    }

    public String getSseUrl() {
        return legacyUrl;
    }

    public List<Map<String, Object>> getDiscoveredTools() {
        SseSession session = sessions.get(LEGACY_SERVER);
        return session == null ? List.of() : session.tools();
    }

    // --------------------------------------------------------------------
    // JSON-RPC transport
    // --------------------------------------------------------------------

    /**
     * Send a JSON-RPC request to a specific server and wait for the response.
     */
    public JsonNode sendRequest(String name, String method, Map<String, Object> params) throws Exception {
        SseSession session = sessions.get(name);
        if (session == null || !session.connected() || session.mcpEndpoint() == null) {
            throw new IllegalStateException("Not connected to SSE server '" + name + "'");
        }

        String mcpEndpoint = session.mcpEndpoint();
        URI baseUri = URI.create(session.configUrl());
        URI endpointUri = URI.create(mcpEndpoint);

        // Endpoints are usually relative (e.g. "/messages?sessionId=.."), so
        // resolve host/port/path against the config URL the SSE stream came from.
        String host = baseUri.getHost();
        int port = baseUri.getPort() > 0 ? baseUri.getPort() : 80;
        String path = endpointUri.getPath() == null || endpointUri.getPath().isEmpty() ? "/" : endpointUri.getPath();
        if (endpointUri.getRawQuery() != null) {
            path += "?" + endpointUri.getRawQuery();
        }

        // Absolute endpoint (rare) - use its own authority
        if (endpointUri.getScheme() != null && endpointUri.getHost() != null) {
            host = endpointUri.getHost();
            port = endpointUri.getPort() > 0 ? endpointUri.getPort() : port;
        }

        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("jsonrpc", "2.0");
        String requestId = UUID.randomUUID().toString();
        request.put("id", requestId);
        request.put("method", method);
        if (params != null) {
            request.put("params", params);
        }

        CompletableFuture<JsonNode> responseFuture = new CompletableFuture<>();
        pendingResponses.put(requestId, responseFuture);

        String jsonBody = MAPPER.writeValueAsString(request);
        log.debugf("Sending to '%s' MCP endpoint %s:%d%s: %s", name, host, port, path, jsonBody);

        httpClient.request(HttpMethod.POST, port, host, path)
                .onSuccess(req -> {
                    req.putHeader("Content-Type", "application/json");
                    req.putHeader("Accept", "application/json, text/event-stream");
                    if (session.sessionId() != null) {
                        req.putHeader("mcp-session-id", session.sessionId());
                    }
                    req.send(jsonBody)
                            .onSuccess(response -> response.bodyHandler(buffer -> {
                                try {
                                    JsonNode respJson = MAPPER.readTree(buffer.toString());
                                    // Some servers reply with the JSON-RPC result directly in the POST body
                                    if (respJson.has("jsonrpc")) {
                                        responseFuture.complete(respJson);
                                    }
                                } catch (Exception ignored) {
                                    // Body is typically just "Accepted"; the result is streamed back over SSE
                                }
                            }))
                            .onFailure(err -> {
                                pendingResponses.remove(requestId);
                                errorRef.set(err);
                            });
                })
                .onFailure(err -> {
                    pendingResponses.remove(requestId);
                    errorRef.set(err);
                });

        JsonNode response;
        try {
            response = responseFuture.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            pendingResponses.remove(requestId);
            throw new RuntimeException("Timeout waiting for response from server '" + name + "'");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pendingResponses.remove(requestId);
            throw new RuntimeException("Interrupted waiting for response from server '" + name + "'", e);
        } catch (ExecutionException e) {
            pendingResponses.remove(requestId);
            throw new RuntimeException(e.getCause());
        }

        if (errorRef.get() != null) {
            Throwable err = errorRef.get();
            if (err instanceof Exception) throw (Exception) err;
            throw new RuntimeException(err);
        }

        return response;
    }

    /** Legacy single-server request helper. */
    public JsonNode sendRequest(String method, Map<String, Object> params) throws Exception {
        return sendRequest(LEGACY_SERVER, method, params);
    }

    /**
     * Discover tools from a connected session via {@code tools/list}.
     */
    public List<Map<String, Object>> discoverTools(SseSession session) {
        try {
            JsonNode result = sendRequest(session.name(), "tools/list", null);
            if (result != null && result.has("result")) {
                JsonNode toolsNode = result.get("result").get("tools");
                if (toolsNode != null && toolsNode.isArray()) {
                    List<Map<String, Object>> tools = new ArrayList<>();
                    for (JsonNode tool : toolsNode) {
                        Map<String, Object> toolMap = new LinkedHashMap<>();
                        toolMap.put("name", tool.get("name").asText());
                        if (tool.has("description")) {
                            toolMap.put("description", tool.get("description").asText());
                        }
                        if (tool.has("inputSchema") && !tool.get("inputSchema").isNull()) {
                            toolMap.put("inputSchema", MAPPER.convertValue(tool.get("inputSchema"), Map.class));
                        }
                        tools.add(toolMap);
                    }
                    log.infof("Discovered %d tools from server '%s'", tools.size(), session.name());
                    return tools;
                }
            }
            log.warn("No tools found in response from server '" + session.name() + "'");
            return List.of();
        } catch (Exception e) {
            log.errorf(e, "Failed to discover tools from server '%s'", session.name());
            return List.of();
        }
    }

    /**
     * Call a tool on a specific remote MCP server.
     */
    public JsonNode callTool(String name, String toolName, Map<String, Object> arguments) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", toolName);
        if (arguments != null) {
            params.put("arguments", arguments);
        }

        JsonNode result = sendRequest(name, "tools/call", params);
        if (result == null) {
            throw new RuntimeException("No response from server '" + name + "'");
        }
        if (result.has("error")) {
            JsonNode error = result.get("error");
            String msg = error.has("message") ? error.get("message").asText() : "Unknown error";
            throw new RuntimeException("Remote MCP error: " + msg);
        }
        return result.has("result") ? result.get("result") : result;
    }

    /** Legacy single-server tool call helper. */
    public JsonNode callTool(String toolName, Map<String, Object> arguments) throws Exception {
        return callTool(LEGACY_SERVER, toolName, arguments);
    }

    @PreDestroy
    public void shutdown() {
        if (httpClient != null) {
            httpClient.close();
        }
        if (vertx != null) {
            vertx.close();
        }
    }
}