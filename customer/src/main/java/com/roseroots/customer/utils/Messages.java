package com.roseroots.customer.utils;

import java.util.Locale;
import java.util.ResourceBundle;

public final class Messages {
    private final ResourceBundle bundle;
    private final ResourceBundle english;

    public Messages(Locale locale) {
        var selected = ResourceBundle.getBundle("i18n.messages", locale);
        bundle = selected.getLocale().getLanguage().equals(locale.getLanguage())
                ? selected : ResourceBundle.getBundle("i18n.messages", Locale.ROOT);
        english = ResourceBundle.getBundle("i18n.messages", Locale.ROOT);
    }

    public String text(String key) {
        if (bundle.containsKey(key)) {
            String value = bundle.getString(key);
            if (!value.isBlank()) return value;
        }
        if (english.containsKey(key)) {
            String value = english.getString(key);
            if (!value.isBlank()) return value;
        }
        return key;
    }

    public void applyDirection(javafx.scene.Node node) {
        node.setNodeOrientation("ar".equals(language())
                ? javafx.geometry.NodeOrientation.RIGHT_TO_LEFT : javafx.geometry.NodeOrientation.LEFT_TO_RIGHT);
    }

    public String language() {
        return bundle.getLocale().equals(Locale.ROOT) ? "en" : bundle.getLocale().getLanguage();
    }
}
