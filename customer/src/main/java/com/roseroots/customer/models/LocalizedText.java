package com.roseroots.customer.models;

import java.util.Locale;
import java.util.Map;

public record LocalizedText(String english, Map<String, String> translations) {
    public LocalizedText {
        translations = Map.copyOf(translations);
    }

    public LocalizedText(String english) {
        this(english, Map.of());
    }

    public String in(Locale locale) {
        String exact = translations.get(locale.toLanguageTag());
        if (exact != null && !exact.isBlank()) return exact;
        String language = translations.get(locale.getLanguage());
        if (language != null && !language.isBlank()) return language;
        return english == null || english.isBlank() ? "" : english;
    }
}
