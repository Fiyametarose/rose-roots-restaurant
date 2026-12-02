package com.roseroots.admin;

import com.google.gson.JsonParser;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BrandingWorkspaceTest {
    @Test
    void removalWritesDefaultLogoUsingOnlySavedSettingsAndVersion() {
        var saved = JsonParser.parseString("""
                {"version":7,"brand":{"name":"Rose & Roots","tagline":"Saved",
                "logoReference":"/api/v1/settings/logo/custom","theme":{"preset":"FOREST"}}}
                """).getAsJsonObject();
        var request = BrandingWorkspace.defaultLogoUpdate(saved, Set.of("name", "tagline"));
        assertEquals(7, request.get("version").getAsLong());
        assertEquals("Saved", request.get("tagline").getAsString());
        assertEquals("FOREST", request.get("theme").getAsString());
        assertEquals("/api/v1/settings/logo/default", request.get("logoReference").getAsString());
        assertEquals("/api/v1/settings/logo/custom", saved.getAsJsonObject("brand").get("logoReference").getAsString());
    }
}
