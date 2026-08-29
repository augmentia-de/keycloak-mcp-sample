package de.augmentia.lab.mcp.tool;

import io.quarkiverse.mcp.server.Tool;
import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * MCP server tool for listing files and directories.
 */
@ApplicationScoped
@Authenticated
public class ListFilesMcpTool {

    private static final Logger log = Logger.getLogger(ListFilesMcpTool.class);

    @Inject
    SecurityIdentity identity;

    @Inject
    @ConfigProperty(name = "keycloak.mcp.workspace", defaultValue = "/tmp/mcp-workspace")
    String workspaceDir;

    @Tool(description = "Lists files and subdirectories in a directory. Returns names with type indicators (file/directory).")
    @RolesAllowed("read")
    public String listFiles(String path) {
        String user = identity.getPrincipal().getName();
        log.debugf("listFiles: user=%s, path=%s", user, path);

        Path sessionRoot = Path.of(workspaceDir).toAbsolutePath().normalize();

        try {
            Files.createDirectories(sessionRoot);
        } catch (IOException e) {
            return "Error: Cannot create workspace: " + e.getMessage();
        }

        Path targetPath = sessionRoot.resolve(path).normalize();

        if (!targetPath.startsWith(sessionRoot)) {
            return "Error: Access denied — path resolves outside workspace";
        }

        if (!Files.exists(targetPath)) {
            return "Error: Path '" + path + "' does not exist";
        }

        if (!Files.isDirectory(targetPath)) {
            return "Error: Path '" + path + "' is a file, not a directory";
        }

        try (var stream = Files.list(targetPath)) {
            var entries = stream.sorted().toList();

            if (entries.isEmpty()) {
                return "Directory '" + path + "' is empty.";
            }

            StringBuilder sb = new StringBuilder();
            sb.append(String.format("--- Contents of %s (%d entries) ---\n", path, entries.size()));

            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                String type = Files.isDirectory(entry) ? "[DIR] " : "[FILE]";
                long size = Files.isDirectory(entry) ? -1 : Files.size(entry);
                if (size >= 0) {
                    sb.append(String.format("  %s %s (%d bytes)\n", type, name, size));
                } else {
                    sb.append(String.format("  %s %s/\n", type, name));
                }
            }

            return sb.toString();
        } catch (IOException e) {
            return "Error listing directory '" + path + "': " + e.getMessage();
        }
    }
}
