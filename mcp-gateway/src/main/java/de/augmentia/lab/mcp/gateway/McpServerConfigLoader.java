package de.augmentia.lab.mcp.gateway;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Loads one JSON configuration file per MCP server from a config directory
 * (default {@code config/mcp-servers}). The file name is used as the server
 * name when the {@code name} field is absent; a mismatch is only logged.
 *
 * The directory is resolved from the MicroProfile config property
 * {@code mcp.gateway.config.dir}, which in turn is satisfied by the
 * {@code MCP_GATEWAY_CONFIG_DIR} environment variable.
 */
@ApplicationScoped
public class McpServerConfigLoader {

    private static final Logger log = Logger.getLogger(McpServerConfigLoader.class);
    private static final String DEFAULT_CONFIG_DIR = "config/mcp-servers";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final List<ServerConfig> configs = new ArrayList<>();
    private final Map<String, ServerConfig> byName = new LinkedHashMap<>();
    private final List<String> errors = new ArrayList<>();

    public McpServerConfigLoader() {
        this(resolveConfigDir());
    }

    public McpServerConfigLoader(String configDir) {
        load(resolveConfigDirOrGiven(configDir));
    }

    private String resolveConfigDirOrGiven(String configDir) {
        if (configDir != null && !configDir.isBlank()) {
            return configDir;
        }
        return resolveConfigDir();
    }

    private static String resolveConfigDir() {
        try {
            return ConfigProvider.getConfig().getValue("mcp.gateway.config.dir", String.class);
        } catch (Exception e) {
            return DEFAULT_CONFIG_DIR;
        }
    }

    private void load(String configDir) {
        Path dir = Paths.get(configDir);
        log.infof("Looking for MCP server configs in: %s", dir.toAbsolutePath());
        if (!Files.isDirectory(dir)) {
            log.infof("Config directory %s not found - no server configs loaded", dir.toAbsolutePath());
            return;
        }

        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".json"))
                    .sorted()
                    .forEach(this::loadFile);
        } catch (IOException e) {
            log.errorf(e, "Failed to list config directory %s", dir);
        }

        log.infof("Loaded %d MCP server config(s)" + (errors.isEmpty() ? "" : ", %d error(s)"), configs.size(), errors.size());
    }

    private void loadFile(Path file) {
        String fileName = file.getFileName().toString();
        String fileBase = fileName.substring(0, fileName.length() - ".json".length());
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            ServerConfig cfg = MAPPER.readValue(raw, ServerConfig.class);
            String name = (cfg.name() == null || cfg.name().isBlank()) ? fileBase : cfg.name().trim();

            if (!fileBase.equalsIgnoreCase(name)) {
                log.warnf("Config file %s declares name '%s' - keep the file name in sync with the server name", fileName, name);
            }

            ServerConfig resolved = new ServerConfig(
                    name,
                    ServerConfig.resolveEnv(cfg.description()),
                    ServerConfig.resolveEnv(cfg.transport()),
                    ServerConfig.resolveEnv(cfg.url()),
                    ServerConfig.resolveEnv(cfg.command()),
                    ServerConfig.resolveEnv(cfg.workspace()),
                    ServerConfig.resolveEnv(cfg.defaultScope()),
                    cfg.enabled(),
                    cfg.tools());

            register(resolved, fileBase);
        } catch (Exception e) {
            errors.add(fileName + ": " + e.getMessage());
            log.errorf(e, "Failed to load MCP server config from %s", fileName);
        }
    }

    private void register(ServerConfig cfg, String fileBase) {
        if (byName.putIfAbsent(cfg.name(), cfg) != null) {
            errors.add("Duplicate server name '" + cfg.name() + "' (file " + fileBase + ".json)");
            log.errorf("Duplicate MCP server name '%s' - skipping file %s.json", cfg.name(), fileBase);
            return;
        }
        configs.add(cfg);
        log.infof("Loaded MCP server config: name='%s' transport='%s' url='%s' enabled=%s tools=%d",
                cfg.name(), cfg.isSse() ? "sse" : cfg.isStdio() ? "stdio" : cfg.transport(),
                cfg.url() != null ? cfg.url() : "-", cfg.isEnabled(),
                cfg.tools() == null ? 0 : cfg.tools().size());
    }

    /** All loaded server configs in the order they were found. */
    public List<ServerConfig> getConfigs() {
        return Collections.unmodifiableList(configs);
    }

    /** Look up a single server config by name. */
    public Optional<ServerConfig> get(String name) {
        return Optional.ofNullable(byName.get(name));
    }

    /** Enabled SSE servers, i.e. the ones the SseServerManager should connect to. */
    public List<ServerConfig> getSseServers() {
        return configs.stream().filter(ServerConfig::isSse).filter(ServerConfig::isEnabled).toList();
    }

    /** Enabled stdio servers that should be registered with the StdioServerManager. */
    public List<ServerConfig> getStdioServers() {
        return configs.stream().filter(ServerConfig::isStdio).filter(ServerConfig::isEnabled).toList();
    }

    /** Config files that could not be parsed, for diagnostics. */
    public List<String> getErrors() {
        return Collections.unmodifiableList(errors);
    }

    /** Convenience map name -> config for route lookups. */
    public Map<String, ServerConfig> asMap() {
        return Collections.unmodifiableMap(byName);
    }
}