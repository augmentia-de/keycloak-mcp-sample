package de.augmentia.lab.mcp.gateway;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Typed configuration for a single MCP server, loaded from a JSON file per
 * server (see {@link McpServerConfigLoader}). The file is named after the
 * server (e.g. {@code filesystem.json}).
 *
 * <pre>
 * {
 *   "name": "filesystem",
 *   "description": "Dateisystem-Zugriff via SSE",
 *   "transport": "sse",                        // "sse" | "stdio"
 *   "url": "${FILESYSTEM_URL:-http://localhost:3001/sse}",
 *   "enabled": true,
 *   "defaultScope": "read",                    // fallback scope for tools
 *   "tools": {                                 // per-tool configuration
 *     "read_file":  { "scope": "read" },
 *     "read_media_file": { "scope": "admin" }
 *   }
 * }
 * </pre>
 */
public record ServerConfig(
        String name,
        String description,
        String transport,
        String url,
        String command,
        String workspace,
        String defaultScope,
        Boolean enabled,
        Map<String, ToolConfig> tools) {

    public static final String TRANSPORT_SSE = "sse";
    public static final String TRANSPORT_STDIO = "stdio";

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_.]+)(?::-([^}]*))?}");

    /**
     * A single tool entry: the required scope plus an on/off switch.
     * A missing {@code scope} falls back to {@code defaultScope}, a missing
     * {@code enabled} means the tool is enabled.
     */
    public record ToolConfig(String scope, Boolean enabled) {

        public boolean isEnabled() {
            return enabled == null || enabled;
        }
    }

    public boolean isEnabled() {
        return enabled == null || enabled;
    }

    public boolean isSse() {
        return TRANSPORT_SSE.equalsIgnoreCase(transport == null ? TRANSPORT_SSE : transport);
    }

    public boolean isStdio() {
        return TRANSPORT_STDIO.equalsIgnoreCase(transport == null ? TRANSPORT_STDIO : transport);
    }

    public ToolConfig toolConfig(String toolName) {
        return tools == null ? null : tools.get(toolName);
    }

    public String scopeFor(String toolName) {
        ToolConfig tc = toolConfig(toolName);
        return tc == null ? null : tc.scope();
    }

    /**
     * Resolves {@code ${ENV_VAR}} and {@code ${ENV_VAR:-default}} placeholders
     * in configuration values so the same file can be reused on the host, in
     * Docker, or with different endpoints.
     */
    public static String resolveEnv(String raw) {
        if (raw == null || !raw.contains("${")) {
            return raw;
        }
        Matcher matcher = PLACEHOLDER.matcher(raw);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String value = System.getenv(matcher.group(1));
            if (value == null || value.isEmpty()) {
                value = matcher.group(2);
            }
            if (value == null) {
                value = "";
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}