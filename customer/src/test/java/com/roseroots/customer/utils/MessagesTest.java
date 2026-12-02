package com.roseroots.customer.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import java.util.Locale;
import javafx.geometry.NodeOrientation;
import javafx.scene.layout.StackPane;
import org.junit.jupiter.api.Test;

class MessagesTest {
    @Test
    void resolvesWelcomeTextForAnUnsupportedLocale() {
        assertEquals("Welcome", new Messages(Locale.forLanguageTag("es")).text("welcome.heading"));
    }

    @Test
    void resolvesArabicAndKeepsJubaArabicFallbackInEnglish() {
        var arabic = new Messages(Locale.forLanguageTag("ar"));
        assertEquals("ar", arabic.language());
        assertEquals("قائمة الطعام", arabic.text("menu.heading"));

        var jubaArabic = new Messages(Locale.forLanguageTag("pga"));
        assertEquals("en", jubaArabic.language());
        assertEquals("Menu", jubaArabic.text("menu.heading"));
    }

    @Test
    void dishDetailsCartActionsUseTranslationsAndArabicDirection() {
        var english = new Messages(Locale.ENGLISH);
        assertEquals("Continue Ordering", english.text("cart.continue"));
        assertEquals("Added to your cart.", english.text("custom.added"));

        for (String language : List.of("am", "ar", "sw")) {
            var messages = new Messages(Locale.forLanguageTag(language));
            assertNotEquals(english.text("cart.continue"), messages.text("cart.continue"));
            assertNotEquals(english.text("custom.added"), messages.text("custom.added"));
            var root = new StackPane();
            var child = new StackPane();
            root.getChildren().add(child);
            messages.applyDirection(root);
            assertEquals("ar".equals(language) ? NodeOrientation.RIGHT_TO_LEFT : NodeOrientation.LEFT_TO_RIGHT,
                    child.getEffectiveNodeOrientation());
        }
    }

    @Test
    void missingLocalizedKeysFallBackToEnglishThenTheStableKey() {
        var arabic = new Messages(Locale.forLanguageTag("ar"));
        assertEquals("missing.untranslated", arabic.text("missing.untranslated"));
    }
}
