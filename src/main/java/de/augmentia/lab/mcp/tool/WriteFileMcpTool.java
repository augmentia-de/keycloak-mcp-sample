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
import java.nio.file.StandardOpenOption;

/**
 * MCP server tool for writing content to files.
 */
@ApplicationScoped
@Authenticated
public class WriteFileMcpTool {

    private static final Logger log = Logger.getLogger(WriteFileMcpTool.class);

    @Inject
    SecurityIdentity identity;

    @Inject
    @ConfigProperty(name = "mcp.workspace", defaultValue = "/tmp/mcp-workspace")
    String workspaceDir;

    @Tool(description = "Writes content to a file within the workspace. Creates parent directories if needed. Overwrites existing files.")
    @RolesAllowed("write")
    public String writeFile(String path, String content) {
        String user = identity.getPrincipal().getName();
        log.debugf("writeFile: user=%s, path=%s, contentLength=%d", user, path, content != null ? content.length() : 0);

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

        try {
            Files.createDirectories(targetPath.getParent());
            Files.writeString(targetPath, content != null ? content : "",
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            return "Written " + (content != null ? content.length() : 0) + " bytes to '" + path + "'";
        } catch (IOException e) {
            return "Error writing file '" + path + "': " + e.getMessage();
        }
    }
}
