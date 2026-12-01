package com.roseroots.admin;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TranslationsWorkspaceTest {
    @Test
    void ingredientOnlyTranslationChangesAreDirty() {
        assertTrue(TranslationsWorkspace.hasEdits("", "", "", "",
                Map.of("ingredient/teff", "የጤፍ"), Map.of("ingredient/teff", "")));
    }

    @Test
    void customizationOnlyTranslationChangesAreDirty() {
        assertTrue(TranslationsWorkspace.hasEdits("", "", "", "",
                Map.of("customization/portion", "Small", "choice/portion/large", "Large"),
                Map.of("customization/portion", "", "choice/portion/large", "")));
    }

    @Test
    void unchangedContentMatchesItsSavedBaseline() {
        var content = Map.of("ingredient/teff", "Teff", "customization/portion", "Portion");
        assertFalse(TranslationsWorkspace.hasEdits("", "", "", "", content, content));
    }
}
