package de.augmentia.lab.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration test that connects to the MCP server via SSE transport,
 * authenticates with a Keycloak JWT, and calls the readFile tool.
 *
 * Prerequisites:
 *   docker compose up --build -d
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class McpClientIntegrationTest {

    static final String MCP_SERVER = "http://localhost:6081";
    static final String KEYCLOAK = "http://localhost:6180";
    static final String REALM = "lab";
    static final String CLIENT_ID = "keycloak-mcp-server";
    static final String CLIENT_SECRET = "keycloak-mcp-secret-change-me-in-prod";

    static McpSyncClient mcpClient;
    static String token;

    @BeforeAll
    static void setUp() throws Exception {
        // 1. Check that Docker services are running
        boolean keycloakUp = isKeycloakReady();
        boolean mcpUp = isMcpServerReady();
        if (!keycloakUp || !mcpUp) {
            throw new IllegalStateException(
                "Docker services not running. Start with: docker compose up --build -d\n" +
                "Keycloak: " + (keycloakUp ? "OK" : "NOT REACHABLE") + "\n" +
                "MCP Server: " + (mcpUp ? "OK" : "NOT REACHABLE")
            );
        }

        // 2. Get JWT from Keycloak
        token = getAccessToken("admin", "admin");
        assertNotNull(token, "Failed to obtain access token from Keycloak");

        // 3. Create MCP client with Bearer token
        var requestBuilder = HttpRequest.newBuilder()
            .header("Authorization", "Bearer " + token);

        var transport = HttpClientSseClientTransport
            .builder(MCP_SERVER)
            .sseEndpoint("/mcp/sse")
            .requestBuilder(requestBuilder)
            .build();

        mcpClient = McpClient.sync(transport)
            .requestTimeout(Duration.ofSeconds(10))
            .build();

        // 4. Initialize MCP session (handshake)
        mcpClient.initialize();
    }

    @AfterAll
    static void tearDown() {
        if (mcpClient != null) {
            mcpClient.closeGracefully();
        }
    }

    @Test
    @Order(1)
    void listTools_containsReadFile() {
        ListToolsResult result = mcpClient.listTools();
        assertNotNull(result);
        assertFalse(result.tools().isEmpty(), "Server should expose at least one tool");

        var toolNames = result.tools().stream()
            .map(t -> t.name())
            .toList();

        assertTrue(toolNames.contains("readFile"), "readFile tool not found. Tools: " + toolNames);
        assertTrue(toolNames.contains("listFiles"), "listFiles tool not found");
        assertTrue(toolNames.contains("writeFile"), "writeFile tool not found");

        System.out.println("=== Available Tools ===");
        result.tools().forEach(t ->
            System.out.printf("  %s — %s%n", t.name(), t.description()));
    }

    @Test
    @Order(2)
    void writeFile_thenReadFile_returnsContent() {
        // Create test file via writeFile tool
        CallToolResult writeResult = mcpClient.callTool(
            new CallToolRequest("writeFile", Map.of(
                "path", "test-file.txt",
                "content", "Hello from MCP Test\nLine 2: This is a test file\nLine 3: For the readFile tool\nLine 4: Integration testing with Keycloak\nLine 5: End of file\n"
            ))
        );
        assertNotNull(writeResult);
        String writeText = ((TextContent) writeResult.content().get(0)).text();
        assertTrue(writeText.contains("bytes"), "writeFile should confirm bytes written: " + writeText);

        // Read it back
        CallToolResult result = mcpClient.callTool(
            new CallToolRequest("readFile", Map.of(
                "path", "test-file.txt",
                "offset", 0,
                "limit", 500
            ))
        );

        assertNotNull(result);
        assertFalse(result.content().isEmpty(), "readFile should return content");

        var textContent = result.content().get(0);
        assertTrue(textContent instanceof TextContent, "Expected TextContent");
        String text = ((TextContent) textContent).text();

        assertTrue(text.contains("Hello from MCP Test"), "File content mismatch: " + text);
        assertTrue(text.contains("Line 5: End of file"), "Missing last line: " + text);

        System.out.println("=== readFile Output ===");
        System.out.println(text);
    }

    @Test
    @Order(3)
    void readFile_withPagination() {
        CallToolResult result = mcpClient.callTool(
            new CallToolRequest("readFile", Map.of(
                "path", "test-file.txt",
                "offset", 2,
                "limit", 2
            ))
        );

        assertNotNull(result);
        String text = ((TextContent) result.content().get(0)).text();

        assertTrue(text.contains("Line 2:"), "Should contain line 2: " + text);
        assertTrue(text.contains("Line 3:"), "Should contain line 3: " + text);
        assertFalse(text.contains("Line 1:"), "Should NOT contain line 1 (offset=2): " + text);

        System.out.println("=== readFile (offset=2, limit=2) ===");
        System.out.println(text);
    }

    @Test
    @Order(4)
    void readFile_notFound_returnsError() {
        CallToolResult result = mcpClient.callTool(
            new CallToolRequest("readFile", Map.of(
                "path", "nonexistent.txt",
                "offset", 0,
                "limit", 100
            ))
        );

        assertNotNull(result);
        String text = ((TextContent) result.content().get(0)).text().toLowerCase();
        assertTrue(text.contains("not found") || text.contains("error"),
            "Expected error for nonexistent file: " + text);

        System.out.println("=== readFile (not found) ===");
        System.out.println(text);
    }

    @Test
    @Order(5)
    void readFile_pathTraversal_blocked() {
        CallToolResult result = mcpClient.callTool(
            new CallToolRequest("readFile", Map.of(
                "path", "../../etc/passwd",
                "offset", 0,
                "limit", 100
            ))
        );

        assertNotNull(result);
        String text = ((TextContent) result.content().get(0)).text().toLowerCase();
        assertTrue(text.contains("access denied") || text.contains("denied"),
            "Path traversal should be blocked: " + text);

        System.out.println("=== readFile (path traversal) ===");
        System.out.println(text);
    }

    @Test
    @Order(6)
    void listFiles_showsWorkspace() {
        CallToolResult result = mcpClient.callTool(
            new CallToolRequest("listFiles", Map.of("path", "."))
        );

        assertNotNull(result);
        String text = ((TextContent) result.content().get(0)).text();
        assertTrue(text.contains("test-file.txt"), "Workspace should contain test-file.txt: " + text);

        System.out.println("=== listFiles ===");
        System.out.println(text);
    }

    @Test
    @Order(7)
    void accessWithWrongToken_isRejected() {
        var requestBuilder = HttpRequest.newBuilder()
            .header("Authorization", "Bearer invalid.token.value");

        var transport = HttpClientSseClientTransport
            .builder(MCP_SERVER)
            .sseEndpoint("/mcp/sse")
            .requestBuilder(requestBuilder)
            .build();

        McpSyncClient badClient = McpClient.sync(transport)
            .requestTimeout(Duration.ofSeconds(10))
            .build();

        assertThrows(Exception.class, () -> badClient.initialize(),
            "MCP client with invalid token should fail to initialize");

        System.out.println("=== Wrong token rejected ===");
        System.out.println("Initialization correctly threw exception");
    }

    // --- Helpers ---

    static boolean isKeycloakReady() {
        try {
            var client = HttpClient.newHttpClient();
            var req = HttpRequest.newBuilder().uri(URI.create(KEYCLOAK + "/realms/lab")).build();
            var resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isMcpServerReady() {
        try {
            var client = HttpClient.newHttpClient();
            var req = HttpRequest.newBuilder().uri(URI.create(MCP_SERVER + "/mcp/sse")).build();
            var resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            // 401 = server is up but requires auth (expected)
            return resp.statusCode() == 401 || resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    static String getAccessToken(String username, String password) throws Exception {
        var client = HttpClient.newHttpClient();
        var body = "grant_type=password"
            + "&client_id=" + CLIENT_ID
            + "&client_secret=" + CLIENT_SECRET
            + "&username=" + username
            + "&password=" + password
            + "&scope=openid";

        var req = HttpRequest.newBuilder()
            .uri(URI.create(KEYCLOAK + "/realms/" + REALM + "/protocol/openid-connect/token"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();

        var resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode(), "Keycloak token request failed: " + resp.body());

        // Extract access_token from JSON (avoid jackson dependency in test)
        String json = resp.body();
        int idx = json.indexOf("\"access_token\":\"");
        if (idx < 0) throw new RuntimeException("access_token not found in response");
        int start = idx + "\"access_token\":\"".length();
        int end = json.indexOf("\"", start);
        return json.substring(start, end);
    }
}
