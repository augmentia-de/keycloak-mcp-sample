package de.augmentia.lab.mcp.gateway;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the per-tool scope / enable-disable policy that is applied from the
 * per-server config files, plus the tool -> server routing.
 */
class ToolScopePolicyConfigTest {

    private ServerConfig filesystemConfig() {
        return new ServerConfig(
                "filesystem",
                "Dateisystem-Zugriff via SSE",
                ServerConfig.TRANSPORT_SSE,
                "http://localhost:3001/sse",
                null,
                null,
                "read",
                true,
                Map.of(
                        "read_file", new ServerConfig.ToolConfig("read", true),
                        "write_file", new ServerConfig.ToolConfig("write", true),
                        "delete_file", new ServerConfig.ToolConfig("write", false),
                        "glob", new ServerConfig.ToolConfig("admin", true)));
    }

    private ToolScopePolicy apply(List<ServerConfig> servers,
                                  Map<String, List<Map<String, Object>>> discoveredByServer) {
        ToolScopePolicy policy = new ToolScopePolicy();
        policy.applyServerConfigurations(servers, discoveredByServer);
        return policy;
    }

    private Map<String, Object> discoveredTool(String name) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("description", "tool " + name);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        tool.put("inputSchema", schema);
        return tool;
    }

    @Test
    void configSetsPerToolScopes() {
        ToolScopePolicy policy = apply(List.of(filesystemConfig()),
                Map.of("filesystem", List.of(
                        discoveredTool("read_file"),
                        discoveredTool("write_file"),
                        discoveredTool("glob"))));

        assertEquals("read", policy.getRequiredScope("read_file"));
        assertEquals("write", policy.getRequiredScope("write_file"));
        assertEquals("admin", policy.getRequiredScope("glob"));
    }

    @Test
    void disabledToolIsRejectedForEveryoneIncludingAdmin() {
        ToolScopePolicy policy = apply(List.of(filesystemConfig()),
                Map.of("filesystem", List.of(discoveredTool("delete_file"))));

        assertFalse(policy.isToolEnabled("delete_file"));
        assertFalse(policy.getDisabledTools().isEmpty());
        assertFalse(policy.hasAccess("delete_file", Set.of("read", "write")),
                "reader/writer must not call a disabled tool");
        assertFalse(policy.hasAccess("delete_file", Set.of("admin")),
                "even admin must not call a disabled tool");
    }

    @Test
    void disabledToolIsHiddenFromToolsList() {
        ToolScopePolicy policy = apply(List.of(filesystemConfig()),
                Map.of("filesystem", List.of(
                        discoveredTool("read_file"),
                        discoveredTool("delete_file"),
                        discoveredTool("write_file"))));

        List<String> names = policy.getToolsAsMcpList().stream()
                .map(t -> (String) t.get("name"))
                .toList();

        assertTrue(names.contains("read_file"));
        assertTrue(names.contains("write_file"));
        assertFalse(names.contains("delete_file"), "disabled tool must not be exposed via tools/list");
    }

    @Test
    void discoveredToolRoutesToItsConfiguredServer() {
        ToolScopePolicy policy = apply(List.of(filesystemConfig()),
                Map.of("filesystem", List.of(discoveredTool("read_file"))));

        assertEquals("filesystem", policy.getServerName("read_file"));
        assertEquals("filesystem", policy.getServerName("READ_FILE"), "routing is case-insensitive");
        assertNull(policy.getServerName("some_tool"));
    }

    @Test
    void discoveredToolWithoutConfigEntryGetsServerDefaultScope() {
        ToolScopePolicy policy = apply(List.of(filesystemConfig()),
                Map.of("filesystem", List.of(discoveredTool("list_allowed_directories"))));

        assertEquals("read", policy.getRequiredScope("list_allowed_directories"),
                "unmapped tool uses the server defaultScope");
        assertEquals("filesystem", policy.getServerName("list_allowed_directories"));
        assertTrue(policy.isToolEnabled("list_allowed_directories"));
    }

    @Test
    void explicitConfigToolWithUnknownScopeOverrides() {
        ServerConfig cfg = new ServerConfig("filesystem", null, "sse", "http://localhost:3001/sse",
                null, null, "read", true,
                Map.of("read_file", new ServerConfig.ToolConfig("write", true)));
        ToolScopePolicy policy = apply(List.of(cfg),
                Map.of("filesystem", List.of(discoveredTool("read_file"))));

        assertEquals("write", policy.getRequiredScope("read_file"),
                "an explicit tool scope wins over the server defaultScope");
    }

    @Test
    void legacyServerWithoutConfigsKeepsDefaultScope() {
        ToolScopePolicy policy = apply(List.of(),
                Map.of("legacy", List.of(discoveredTool("read_file"))));

        assertEquals("read", policy.getRequiredScope("read_file"));
        assertEquals("legacy", policy.getServerName("read_file"));
        assertTrue(policy.hasAccess("read_file", Set.of("read")));
        assertFalse(policy.hasAccess("read_file", Set.of()));
    }

    @Test
    void disabledServerIsSkippedEntirely() {
        ServerConfig disabled = new ServerConfig("offline", null, "sse", "http://x:1/sse",
                null, null, "read", false, Map.of("read_file", new ServerConfig.ToolConfig("read", true)));
        ToolScopePolicy policy = apply(List.of(disabled),
                Map.of("offline", List.of(discoveredTool("read_file"))));

        // Only the hardcoded defaults are known; nothing from the disabled server.
        assertEquals("read", policy.getRequiredScope("read_file")); // hardcoded default
        assertNull(policy.getServerName("read_file"), "no routing for a disabled server's tools");
    }
}