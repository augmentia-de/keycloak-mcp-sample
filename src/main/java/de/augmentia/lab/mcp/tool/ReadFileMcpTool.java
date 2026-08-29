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
import java.util.List;
import java.util.stream.Stream;

/**
 * MCP server tool that provides file read operations.
 * <p>
 * WorkspaceResolver or CurrentSession — it uses a configurable base directory.
 */
@ApplicationScoped
@Authenticated
public class ReadFileMcpTool {

    private static final Logger log = Logger.getLogger(ReadFileMcpTool.class);

    private static final int DEFAULT_LINE_LIMIT = 500;
    private static final int MAX_LINE_LIMIT = 2000;

    @Inject
    SecurityIdentity identity;

    @Inject
    @ConfigProperty(name = "mcp.workspace", defaultValue = "/tmp/mcp-workspace")
    String workspaceDir;

    @Tool(description = "Reads content from a file. Returns file content with line numbers. Supports pagination via offset and limit.")
    @RolesAllowed("read")
    public String readFile(String path, Integer offset, Integer limit) {
        String user = identity.getPrincipal().getName();
        log.debugf("readFile: user=%s, path=%s, offset=%s, limit=%s", user, path, offset, limit);

        Path sessionRoot = Path.of(workspaceDir).toAbsolutePath().normalize();

        // Ensure workspace exists
        try {
            Files.createDirectories(sessionRoot);
        } catch (IOException e) {
            return "Error: Cannot create workspace directory: " + e.getMessage();
        }

        Path targetPath = sessionRoot.resolve(path).normalize();

        // Security: prevent path traversal
        if (!targetPath.startsWith(sessionRoot)) {
            return "Error: Access denied — path '" + path + "' resolves outside workspace";
        }

        if (!Files.exists(targetPath)) {
            return "Error: File not found at path '" + path + "'";
        }

        if (Files.isDirectory(targetPath)) {
            return "Error: Path '" + path + "' is a directory, not a file. Use a file path.";
        }

        int startLine = (offset == null || offset < 1) ? 1 : offset;
        int lineCount = (limit == null || limit <= 0) ? DEFAULT_LINE_LIMIT : Math.min(limit, MAX_LINE_LIMIT);

        try (Stream<String> lines = Files.lines(targetPath)) {
            List<String> selectedLines = lines
                .skip(startLine - 1)
                .limit(lineCount)
                .toList();

            if (selectedLines.isEmpty()) {
                return "File '" + path + "' is empty or offset " + startLine + " is beyond EOF.";
            }

            StringBuilder sb = new StringBuilder();
            sb.append(String.format("--- File: %s (Lines %d-%d of %d) ---\n",
                path, startLine, startLine + selectedLines.size() - 1, countLines(targetPath)));

            int current = startLine;
            for (String line : selectedLines) {
                sb.append(String.format("%6d | %s\n", current++, line));
            }

            return sb.toString();
        } catch (IOException e) {
            return "Error reading file '" + path + "': " + e.getMessage();
        }
    }

    private long countLines(Path path) {
        try (Stream<String> lines = Files.lines(path)) {
            return lines.count();
        } catch (IOException e) {
            return -1;
        }
    }
}
