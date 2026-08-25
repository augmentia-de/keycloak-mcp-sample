package de.augmentia.lab.mcp.gateway;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages external MCP server processes started via stdio.
 * Each server is identified by a name (e.g., "filesystem") and runs as a child process.
 * 
 * The adapter:
 * - Starts the server process on demand or at startup
 * - Forwards JSON-RPC messages via stdin
 * - Reads responses from stdout using newline-delimited framing
 */
@ApplicationScoped
public class StdioServerManager {

    private static final Logger log = Logger.getLogger(StdioServerManager.class);

    /**
     * Configuration for a single MCP server.
     */
    public record ServerConfig(String name, String[] command, String workspace) {}

    private final ConcurrentHashMap<String, ManagedServer> servers = new ConcurrentHashMap<>();

    @Inject
    ToolScopePolicy toolScopePolicy;

    /**
     * Get env var with fallback logic (Java System.getenv has no default parameter).
     */
    private String getEnvOrDefault(String key, String defaultValue) {
        String value = System.getenv(key);
        return value != null && !value.isBlank() ? value : defaultValue;
    }

    /**
     * Initialize registered servers based on environment/configuration.
     * Currently expects environment variables:
     *   MCP_GATEWAY_SERVER_0_NAME=filesystem
     *   MCP_GATEWAY_SERVER_0_COMMAND=npx,@modelcontextprotocol/server-filesystem,/data/workspace
     *   MCP_GATEWAY_SERVER_1_NAME=readings
     *   MCP_GATEWAY_SERVER_1_COMMAND=npx,...
     */
    @PostConstruct
    void init() {
        // Discover server configurations from environment
        int index = 0;
        while (true) {
            String prefix = "MCP_GATEWAY_SERVER_" + index + "_";
            
            String name = System.getenv(prefix + "NAME");
            if (name == null) break;

            String commandEnv = System.getenv(prefix + "COMMAND");
            String workspace = getEnvOrDefault(prefix + "WORKSPACE", "");

            if (commandEnv == null || commandEnv.isBlank()) {
                log.warnf("Server '%s' configured but no command found, skipping.", name);
                index++;
                continue;
            }

            String[] parts = commandEnv.split(",");
            ServerConfig config = new ServerConfig(name.trim(), parts, workspace.trim());
            log.infof("Found server config: %s (command: %s)", name, String.join(",", parts));

            try {
                startServer(config);
                log.infof("Successfully started server: %s", name);
            } catch (Exception e) {
                log.errorf(e, "Failed to start server '%s'. It will be started on-demand when needed.", name);
            }

            index++;
        }

        log.infof("MCP Gateway initialized with %d server(s)", servers.size());
    }

    /**
     * Start a managed server process.
     */
    public ManagedServer startServer(ServerConfig config) throws Exception {
        if (servers.containsKey(config.name())) {
            return servers.get(config.name());
        }

        log.infof("Starting MCP server process: %s with command: %s",
            config.name(), String.join(" ", config.command()));

        ProcessBuilder pb = new ProcessBuilder(config.command());
        
        // Set working directory
        String workspace = config.workspace();
        if (workspace == null || workspace.isEmpty()) {
            workspace = System.getProperty("user.dir");
        }
        pb.directory(new java.io.File(workspace));

        pb.redirectError(ProcessBuilder.Redirect.DISCARD);

        Process process = pb.start();

        PrintWriter stdin = new PrintWriter(process.getOutputStream(), true);
        BufferedReader stdout = new BufferedReader(new InputStreamReader(process.getInputStream()));

        log.infof("Server %s started with PID: %d", config.name(), process.pid());

        ManagedServer managed = new ManagedServer(config.name(), process, stdin, stdout);
        servers.put(config.name(), managed);
        return managed;
    }

    /**
     * Get an existing server or start it on-demand.
     */
    public ManagedServer getOrStartServer(String name) throws Exception {
        ManagedServer existing = servers.get(name);
        if (existing != null) {
            return existing;
        }

        // Try to discover config for this server from environment
        for (int i = 0; i < 50; i++) {
            String prefix = "MCP_GATEWAY_SERVER_" + i + "_";
            String envName = System.getenv(prefix + "NAME");
            if (envName != null && envName.equalsIgnoreCase(name)) {
                String cmd = System.getenv(prefix + "COMMAND");
                String ws = getEnvOrDefault(prefix + "WORKSPACE", "");
                
                if (cmd != null && !cmd.isEmpty()) {
                    String[] parts = cmd.split(",");
                    ServerConfig config = new ServerConfig(name, parts, ws);
                    return startServer(config);
                }
            }
        }

        throw new IllegalArgumentException("No server configuration found for name: " + name);
    }

    /**
     * Check if a specific server is running.
     */
    public boolean isServerRunning(String name) {
        ManagedServer server = servers.get(name);
        if (server == null) return false;
        return server.process().isAlive();
    }

    /**
     * Shutdown all servers gracefully.
     */
    @PreDestroy
    void shutdown() {
        log.info("Shutting down all MCP server processes...");
        for (ManagedServer server : servers.values()) {
            try {
                server.process().destroyForcibly();
                log.infof("Killed server process: %s (PID: %d)", server.name(), server.process().pid());
            } catch (Exception e) {
                log.errorf(e, "Error shutting down server %s", server.name());
            }
        }
        servers.clear();
    }

    /**
     * Wrapper around a running MCP server process.
     */
    public record ManagedServer(
        String name,
        Process process,
        PrintWriter stdin,
        BufferedReader stdout
    ) {
        public boolean isAlive() {
            return process.isAlive();
        }
    }
}
