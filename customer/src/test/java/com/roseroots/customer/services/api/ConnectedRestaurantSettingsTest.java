package com.roseroots.customer.services.api;

import com.google.gson.JsonParser;
import java.net.URI;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConnectedRestaurantSettingsTest {
    @Test
    void acceptsAndComparesAnExplicitlyRemovedLogoWithoutRestoringTheFallback() {
        var address = new BackendAddress(URI.create("https://restaurant.example"));
        var json = JsonParser.parseString("""
                {"name":"Updated Name","descriptor":"Restaurant","logoReference":null,"tagline":"Welcome",
                 "theme":{"primary":"#001100","background":"#FFFFFF","accent":"#CCAA00"}}
                """).getAsJsonObject();
        var removed = ConnectedRestaurantSettings.parsed(json, address);
        assertNull(removed.brand().logo());
        assertEquals("Updated Name", removed.brand().name());
        assertEquals("Welcome", removed.tagline());
        assertTrue(ConnectedRestaurantSettings.same(removed, ConnectedRestaurantSettings.parsed(json, address)));
        json.addProperty("logoReference", "/api/v1/settings/logo/default");
        var restored = ConnectedRestaurantSettings.parsed(json, address);
        assertEquals("https://restaurant.example/api/v1/settings/logo/default", restored.brand().logo().toExternalForm());
        assertFalse(ConnectedRestaurantSettings.same(restored, removed));
    }
}
