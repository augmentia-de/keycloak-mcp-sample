package de.augmentia.lab.mcp;

import de.augmentia.lab.mcp.tool.ReadFileMcpTool;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestSecurity(user = "testuser", roles = {"admin", "read", "write"})
class ReadFileMcpToolTest {

    @Inject
    ReadFileMcpTool tool;

    static Path testFile;

    @BeforeAll
    static void setup() throws IOException {
        testFile = Path.of("/tmp/mcp-workspace/test-readme.txt");
        Files.createDirectories(testFile.getParent());
        Files.writeString(testFile, "Line 1\nLine 2\nLine 3\nLine 4\nLine 5\n");
    }

    @Test
    void readFile_full() {
        String result = tool.readFile("test-readme.txt", null, null);
        assertTrue(result.contains("Line 1"));
        assertTrue(result.contains("Line 5"));
        assertTrue(result.contains("--- File: test-readme.txt"));
    }

    @Test
    void readFile_withOffset() {
        String result = tool.readFile("test-readme.txt", 3, 2);
        assertTrue(result.contains("Line 3"));
        assertTrue(result.contains("Line 4"));
        assertFalse(result.contains("Line 1"));
    }

    @Test
    void readFile_notFound() {
        String result = tool.readFile("nonexistent.txt", null, null);
        assertTrue(result.contains("Error"));
        assertTrue(result.contains("not found"));
    }

    @Test
    void readFile_pathTraversal() {
        String result = tool.readFile("../../etc/passwd", null, null);
        assertTrue(result.contains("Access denied"));
    }
}
