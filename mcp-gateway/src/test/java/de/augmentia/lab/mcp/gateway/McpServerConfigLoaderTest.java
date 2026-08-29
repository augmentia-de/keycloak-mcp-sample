package de.augmentia.lab.mcp.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that the gateway reads one JSON config file per MCP server
 * (named after the server) and supports per-tool scope + enable/disable.
 */
class McpServerConfigLoaderTest {

    @TempDir
    Path tmp;

    private void write(String fileName, String content) throws IOException {
        Files.writeString(tmp.resolve(fileName), content);
    }

    @Test
    void loadsOneConfigPerServerFile() throws IOException {
        write("filesystem.json", """
                {
                  "name": "filesystem",
                  "description": "Dateisystem-Zugriff via SSE",
                  "transport": "sse",
                  "url": "http://localhost:3001/sse",
                  "defaultScope": "read",
                  "tools": {
                    "read_file":  { "scope": "read" },
                    "write_file": { "scope": "write" },
                    "delete_file": { "scope": "write", "enabled": false }
                  }
                }
                """);

        McpServerConfigLoader loader = new McpServerConfigLoader(tmp.toString());

        List<ServerConfig> configs = loader.getConfigs();
        assertEquals(1, configs.size(), "one JSON file must yield exactly one server config");

        ServerConfig cfg = configs.get(0);
        assertEquals("filesystem", cfg.name());
        assertEquals("Dateisystem-Zugriff via SSE", cfg.description());
        assertTrue(cfg.isSse(), "transport 'sse' should be detected");
        assertEquals("http://localhost:3001/sse", cfg.url());
        assertTrue(cfg.isEnabled(), "enabled defaults to true");
        assertEquals("read", cfg.defaultScope());

        assertEquals("read", cfg.scopeFor("read_file"));
        assertEquals("write", cfg.scopeFor("write_file"));
        assertTrue(cfg.toolConfig("read_file").isEnabled());
        assertFalse(cfg.toolConfig("delete_file").isEnabled(), "delete_file should be disabled");
        assertEquals("write", cfg.scopeFor("delete_file"));

        assertEquals(1, loader.getSseServers().size());
    }

    @Test
    void usesFileNameAsServerNameWhenAbsent() throws IOException {
        write("filesystem.json", """
                { "transport": "sse", "url": "http://localhost:3001/sse" }
                """);

        McpServerConfigLoader loader = new McpServerConfigLoader(tmp.toString());
        assertEquals("filesystem", loader.getConfigs().get(0).name());
    }

    @Test
    void ignoresDisabledServersForConnection() throws IOException {
        write("maintenance.json", """
                { "name": "maintenance", "transport": "sse", "url": "http://x:1/sse", "enabled": false }
                """);
        McpServerConfigLoader loader = new McpServerConfigLoader(tmp.toString());
        assertEquals(1, loader.getConfigs().size());
        assertFalse(loader.getConfigs().get(0).isEnabled());
        assertTrue(loader.getSseServers().isEmpty(), "disabled servers must not be connected");
    }

    @Test
    void resolvesEnvPlaceholders() throws IOException {
        write("filesystem.json", """
                {
                  "name": "filesystem",
                  "transport": "sse",
                  "url": "${FILESYSTEM_URL:-http://localhost:3001/sse}",
                  "workspace": "${HOME}/mcp-workspace"
                }
                """);
        McpServerConfigLoader loader = new McpServerConfigLoader(tmp.toString());
        ServerConfig cfg = loader.getConfigs().get(0);
        assertEquals("http://localhost:3001/sse", cfg.url(), "default from ${VAR:-default} should be used");
        assertEquals(System.getenv("HOME") + "/mcp-workspace", cfg.workspace());
    }

    @Test
    void reportsInvalidJsonAsError() throws IOException {
        write("broken.json", "{ this is not json }");
        McpServerConfigLoader loader = new McpServerConfigLoader(tmp.toString());
        assertTrue(loader.getConfigs().isEmpty());
        assertFalse(loader.getErrors().isEmpty(), "an invalid config file must be reported");
    }

    @Test
    void emptyOrMissingDirectoryYieldsNoConfigs() {
        McpServerConfigLoader loader = new McpServerConfigLoader("/nonexistent/mcp-servers");
        assertTrue(loader.getConfigs().isEmpty());
        assertTrue(loader.getErrors().isEmpty());
    }
}