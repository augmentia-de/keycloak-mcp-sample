package de.augmentia.lab.mcp.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Policy engine that maps MCP tool names to required scopes/roles.
 * Configuration is loaded from application.properties using the prefix "mcp.gateway.policy."
 */
@ApplicationScoped
public class ToolScopePolicy {

    private static final Logger log = Logger.getLogger(ToolScopePolicy.class);
    private static final String POLICY_PREFIX = "mcp.gateway.policy.";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    SseServerManager sseServerManager;

    @Inject
    McpServerConfigLoader configLoader;

    private String defaultScope = "read";
    private final Map<String, String> toolScopes = new HashMap<>();
    private final Map<String, Map<String, Object>> toolDefinitions = new LinkedHashMap<>();
    private final Set<String> disabledTools = new HashSet<>();
    private final Map<String, String> toolServers = new HashMap<>();

    /**
     * Initialize the policy at startup.
     */
    void init(@Observes StartupEvent event) {
        populateDefaults();
        
        try {
            loadFromConfig();
        } catch (Exception e) {
            log.warnf("Failed to read policy config, using defaults (%s)", e.getMessage());
        }

        if (this.defaultScope == null || this.defaultScope.isEmpty()) {
            this.defaultScope = "read";
        }

        log.infof("MCP Gateway Policy initialized - default scope: '%s', mappings: %d",
            this.defaultScope, toolScopes.size());

        // Connect the configured SSE servers (one config file per server) and
        // apply the per-tool scope / enable-disable configuration. Skipped in
        // test mode via MCP_GATEWAY_SKIP_HTTP_BRIDGE=true.
        if (!"true".equalsIgnoreCase(System.getenv().getOrDefault("MCP_GATEWAY_SKIP_HTTP_BRIDGE", "false"))) {
            sseServerManager.connectAll();
            Map<String, List<Map<String, Object>>> toolsByServer = sseServerManager.getDiscoveredToolsBySession();
            List<ServerConfig> serverConfigs = configLoader.getConfigs();
            applyServerConfigurations(serverConfigs, toolsByServer);
            if (!serverConfigs.isEmpty() && !configLoader.getErrors().isEmpty()) {
                for (String error : configLoader.getErrors()) {
                    log.errorf("MCP server config error: %s", error);
                }
            }
            log.infof("Gateway tool policy ready: %d tool(s) enabled, %d disabled, %d server config(s)",
                getToolsAsMcpList().size(), disabledTools.size(), serverConfigs.size());
        }
    }

    private void populateDefaults() {
        toolScopes.put("read_file", "read");
        toolScopes.put("read_multiple_files", "read");
        toolScopes.put("read_text_file", "read");
        toolScopes.put("list_directory", "read");
        toolScopes.put("list_directory_with_sizes", "read");
        toolScopes.put("directory_tree", "read");
        toolScopes.put("search_files", "read");
        toolScopes.put("get_file_info", "read");
        toolScopes.put("list_allowed_directories", "read");
        toolScopes.put("read_media_file", "admin");
        toolScopes.put("write_file", "write");
        toolScopes.put("edit_file", "write");
        toolScopes.put("create_directory", "write");
        toolScopes.put("move_file", "write");
        log.debug("Loaded hardcoded default policies");
    }

    private void loadFromConfig() {
        Config config = ConfigProvider.getConfig();
        
        // Get default scope from config
        try {
            String configuredDefault = config.getValue("mcp.gateway.policy.default", String.class);
            if (configuredDefault != null && !configuredDefault.isBlank()) {
                this.defaultScope = configuredDefault;
            }
        } catch (Exception e) {
            log.debugf("No default scope in config: %s", e.getMessage());
        }

        // Override/add from config
        int count = 0;
        for (String propertyName : config.getPropertyNames()) {
            if (propertyName.startsWith(POLICY_PREFIX) && !propertyName.equals(POLICY_PREFIX + "default")) {
                String toolName = propertyName.substring(POLICY_PREFIX.length());
                String requiredScope = config.getValue(propertyName, String.class);
                if (requiredScope != null && !requiredScope.isEmpty()) {
                    toolScopes.put(toolName.toLowerCase(), requiredScope);
                    count++;
                    log.debugf("Loaded policy: %s -> %s", toolName, requiredScope);
                }
            }
        }

        if (count > 0) {
            log.infof("Overloaded %d policies from config", count);
        }
    }

    /**
     * Get the required scope for a given tool name.
     * Falls back to default scope if no mapping exists.
     */
    public String getRequiredScope(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return defaultScope;
        }

        String mapped = toolScopes.get(toolName.toLowerCase());
        if (mapped == null) {
            log.debugf("No explicit scope mapping for tool '%s', using default: %s", toolName, defaultScope);
            return defaultScope;
        }

        return mapped;
    }

    /**
     * Check if a user's roles include the required scope for a tool.
     * Admin role grants access to all tools.
     */
    public boolean hasAccess(String toolName, Set<String> userRoles) {
        if (userRoles == null || userRoles.isEmpty()) {
            return false;
        }

        // Disabled tools are unavailable to everyone, including admins.
        if (!isToolEnabled(toolName)) {
            log.debugf("Access check: tool=%s is disabled in the policy configuration", toolName);
            return false;
        }

        // Admin role grants access to everything
        boolean isAdmin = userRoles.stream().anyMatch(r -> r.equalsIgnoreCase("admin"));
        if (isAdmin) {
            log.debugf("User is admin, granting access to all tools");
            return true;
        }

        String requiredScope = getRequiredScope(toolName);
        boolean hasAccess = userRoles.stream()
            .anyMatch(role -> role.equalsIgnoreCase(requiredScope));

        log.debugf("Access check: tool=%s, required=%s, userRoles=%s, allowed=%b",
            toolName, requiredScope, userRoles, hasAccess);

        return hasAccess;
    }

    /**
     * Get all configured tool scopes.
     */
    public Map<String, String> getAllMappings() {
        return Collections.unmodifiableMap(toolScopes);
    }

    /**
     * Get required scope set for a tool (for WWW-Authenticate header).
     */
    public Set<String> getRequiredScopesForHeader(String toolName) {
        String scope = getRequiredScope(toolName);
        Set<String> scopes = new HashSet<>();
        scopes.add(scope);
        return scopes;
    }

    /**
     * Apply per-server configuration (one config file per MCP server) on top of
     * the discovered tools. For every tool it sets:
     *   - the required scope (explicit tool config &gt; server defaultScope &gt; global default)
     *   - whether the tool is enabled/disabled
     *   - which server the tool call must be routed to
     * When no server configs exist, tools come from the legacy single SSE
     * server and keep the global default scope.
     */
    public void applyServerConfigurations(List<ServerConfig> servers,
                                          Map<String, List<Map<String, Object>>> discoveredByServer) {
        if (toolScopes.isEmpty()) {
            populateDefaults();
        }

        if (servers.isEmpty()) {
            int count = 0;
            for (Map.Entry<String, List<Map<String, Object>>> e : discoveredByServer.entrySet()) {
                for (Map<String, Object> tool : e.getValue()) {
                    String name = (String) tool.get("name");
                    if (name == null || name.isBlank()) continue;
                    toolDefinitions.put(name, tool);
                    String lower = name.toLowerCase(Locale.ROOT);
                    toolScopes.putIfAbsent(lower, defaultScope);
                    toolServers.put(lower, e.getKey());
                    count++;
                }
            }
            log.infof("Applied legacy server config: %d tool(s) mapped with default scope '%s'", count, defaultScope);
            return;
        }

        toolDefinitions.clear();
        disabledTools.clear();
        toolServers.clear();
        int mapped = 0;
        int disabled = 0;

        for (ServerConfig server : servers) {
            if (!server.isEnabled()) {
                log.infof("Server '%s' is disabled in its config - skipping", server.name());
                continue;
            }

            // Make explicit tool entries known even when the server is not
            // reachable (scope overrides + disabled tools are still honored).
            if (server.tools() != null) {
                for (Map.Entry<String, ServerConfig.ToolConfig> entry : server.tools().entrySet()) {
                    String lower = entry.getKey().toLowerCase(Locale.ROOT);
                    ServerConfig.ToolConfig tc = entry.getValue();
                    if (tc != null && tc.scope() != null) {
                        toolScopes.put(lower, tc.scope());
                    }
                    if (tc != null && !tc.isEnabled()) {
                        disabledTools.add(lower);
                        disabled++;
                    }
                }
            }

            List<Map<String, Object>> tools = discoveredByServer.getOrDefault(server.name(), List.of());
            for (Map<String, Object> tool : tools) {
                String name = (String) tool.get("name");
                if (name == null || name.isBlank()) continue;

                String lower = name.toLowerCase(Locale.ROOT);
                ServerConfig.ToolConfig tc = server.toolConfig(name);
                String scope = tc != null && tc.scope() != null
                        ? tc.scope()
                        : (server.defaultScope() != null ? server.defaultScope() : defaultScope);
                boolean enabled = tc == null || tc.isEnabled();

                toolScopes.put(lower, scope);
                toolDefinitions.put(name, tool);
                if (enabled) {
                    disabledTools.remove(lower);
                    toolServers.put(lower, server.name());
                } else {
                    disabledTools.add(lower);
                    disabled++;
                }
                mapped++;
            }
        }

        log.infof("Applied %d server config(s): %d tool(s) mapped, %d tool(s) disabled, default scope '%s'",
                servers.size(), mapped, disabled, defaultScope);
    }

    /** Whether a tool is enabled (not excluded via its config). */
    public boolean isToolEnabled(String toolName) {
        if (toolName == null) {
            return true;
        }
        return !disabledTools.contains(toolName.toLowerCase(Locale.ROOT));
    }

    /** The configured server name a tool should be routed to, or null. */
    public String getServerName(String toolName) {
        return toolServers.get(toolName == null ? null : toolName.toLowerCase(Locale.ROOT));
    }

    /** Names of all tools that have been disabled in configuration. */
    public Set<String> getDisabledTools() {
        return Collections.unmodifiableSet(disabledTools);
    }

    /**
     * Get all tools as MCP tool list for tools/list response.
     * Returns enabled tools with name, description, and inputSchema.
     */
    public List<Map<String, Object>> getToolsAsMcpList() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> toolDef : toolDefinitions.values()) {
            Object rawName = toolDef.get("name");
            if (rawName != null && disabledTools.contains(rawName.toString().toLowerCase(Locale.ROOT))) {
                continue;
            }
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", toolDef.get("name"));
            if (toolDef.containsKey("description")) {
                tool.put("description", toolDef.get("description"));
            }
            if (toolDef.containsKey("inputSchema")) {
                tool.put("inputSchema", toolDef.get("inputSchema"));
            }
            result.add(tool);
        }
        return result;
    }

    /**
     * Get tool definition for a specific tool name.
     */
    public Map<String, Object> getToolDefinition(String toolName) {
        return toolDefinitions.get(toolName);
    }

    /**
     * Check if tool definitions have been populated.
     */
    public boolean hasToolDefinitions() {
        return !toolDefinitions.isEmpty();
    }
}
