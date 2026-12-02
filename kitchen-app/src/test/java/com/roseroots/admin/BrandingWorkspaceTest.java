package com.roseroots.admin;

import com.google.gson.JsonParser;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BrandingWorkspaceTest {
    @Test
    void removalAndDefaultAreDifferentVersionedUpdatesUsingSavedSettings() {
        var saved = JsonParser.parseString("""
                {"version":7,"brand":{"name":"Rose & Roots","tagline":"Saved",
                "logoReference":"/api/v1/settings/logo/custom","theme":{"preset":"FOREST"}}}
                """).getAsJsonObject();
        var request = BrandingWorkspace.logoUpdate(saved, Set.of("name", "tagline"), "");
        assertEquals(7, request.get("version").getAsLong());
        assertEquals("Saved", request.get("tagline").getAsString());
        assertEquals("FOREST", request.get("theme").getAsString());
        assertTrue(request.get("logoReference").isJsonNull());
        var builtin = BrandingWorkspace.logoUpdate(saved, Set.of("name"), "/api/v1/settings/logo/default");
        assertEquals("/api/v1/settings/logo/default", builtin.get("logoReference").getAsString());
        assertEquals("/api/v1/settings/logo/custom", saved.getAsJsonObject("brand").get("logoReference").getAsString());
    }
    @Test
    void staffIdentityPreservesExplicitLogoRemovalAndLaterReplacement() {
        var settings = JsonParser.parseString("""
                {"name":"New Name","descriptor":"Restaurant","logoReference":null}
                """).getAsJsonObject();
        var removed = StaffBranding.decode(settings, path -> fail("Removed logos have no URL"));
        assertEquals("New Name", removed.name());
        assertNull(removed.logo());
        settings.addProperty("logoReference", "/api/v1/settings/logo/default");
        assertEquals("https://example.test/api/v1/settings/logo/default",
                StaffBranding.decode(settings, path -> "https://example.test" + path).logo());
    }
}
