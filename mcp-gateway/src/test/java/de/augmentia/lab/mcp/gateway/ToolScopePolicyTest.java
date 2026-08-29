package de.augmentia.lab.mcp.gateway;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class ToolScopePolicyTest {

    @jakarta.inject.Inject
    ToolScopePolicy policy;

    @Test
    void read_fileRequiresReadRole() {
        String scope = policy.getRequiredScope("read_file");
        assertEquals("read", scope);
    }

    @Test
    void write_fileRequiresWriteRole() {
        String scope = policy.getRequiredScope("write_file");
        assertEquals("write", scope);
    }

    @Test
    void edit_fileRequiresWriteRole() {
        String scope = policy.getRequiredScope("edit_file");
        assertEquals("write", scope);
    }

    @Test
    void read_media_fileRequiresAdminRole() {
        String scope = policy.getRequiredScope("read_media_file");
        assertEquals("admin", scope);
    }

    @Test
    void unknownToolDefaultsToRead() {
        String scope = policy.getRequiredScope("someRandomTool");
        assertEquals("read", scope);
    }

    @Test
    void hasAccess_withMatchingRole_returnsTrue() {
        java.util.Set<String> roles = java.util.Set.of("read", "write");
        assertTrue(policy.hasAccess("read_file", roles));
        assertTrue(policy.hasAccess("list_directory", roles));
    }

    @Test
    void hasAccess_withoutMatchingRole_returnsFalse() {
        java.util.Set<String> roles = java.util.Set.of("read");
        assertFalse(policy.hasAccess("write_file", roles));
    }

    @Test
    void hasAccess_adminCanDoEverything() {
        java.util.Set<String> roles = java.util.Set.of("admin");
        assertTrue(policy.hasAccess("read_file", roles));
        assertTrue(policy.hasAccess("write_file", roles));
        assertTrue(policy.hasAccess("read_media_file", roles));
    }

    @Test
    void getRequiredScopesForHeader_returnsSet() {
        java.util.Set<String> scopes = policy.getRequiredScopesForHeader("read_file");
        assertTrue(scopes.contains("read"));
    }

    @Test
    void getAllMappings_returnsManyEntries() {
        java.util.Map<String, String> mappings = policy.getAllMappings();
        // Should have entries from both defaults and config
        assertFalse(mappings.isEmpty());
        assertTrue(mappings.size() > 5, "Should have more than 5 mappings: " + mappings);
    }

    @Test
    void hasAccess_nullRoles_returnsFalse() {
        assertFalse(policy.hasAccess("read_file", null));
        assertFalse(policy.hasAccess("read_file", java.util.Set.of()));
    }

    @Test
    void defaultScopeIsReadable() {
        // Indirectly verify through getRequiredScope
        String scope = policy.getRequiredScope(null);
        assertEquals("read", scope);
    }
}
