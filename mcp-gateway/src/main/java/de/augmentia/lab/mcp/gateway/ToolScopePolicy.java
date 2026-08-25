package de.augmentia.lab.mcp.gateway;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.util.*;

/**
 * Policy engine that maps MCP tool names to required scopes/roles.
 * Configuration is loaded from application.properties using the prefix "mcp.gateway.policy."
 */
@ApplicationScoped
public class ToolScopePolicy {

    private static final Logger log = Logger.getLogger(ToolScopePolicy.class);
    private static final String POLICY_PREFIX = "mcp.gateway.policy.";

    private String defaultScope = "read";
    private final Map<String, String> toolScopes = new HashMap<>();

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
    }

    private void populateDefaults() {
        toolScopes.put("readfile", "read");
        toolScopes.put("read_many_files", "read");
        toolScopes.put("get_file_system_info", "read");
        toolScopes.put("search_files", "read");
        toolScopes.put("listfiles", "read");
        toolScopes.put("list_files", "read");
        toolScopes.put("writefile", "write");
        toolScopes.put("write_file", "write");
        toolScopes.put("createdirectory", "write");
        toolScopes.put("create_directory", "write");
        toolScopes.put("deletefile", "write");
        toolScopes.put("delete_file", "write");
        toolScopes.put("movefile", "write");
        toolScopes.put("move_file", "write");
        toolScopes.put("editsection", "write");
        toolScopes.put("edit_section", "write");
        toolScopes.put("glob", "admin");
        toolScopes.put("start_mcp_server", "admin");
        toolScopes.put("execute_command", "admin");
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
}
