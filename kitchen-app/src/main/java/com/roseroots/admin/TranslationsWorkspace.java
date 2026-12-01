package com.roseroots.admin;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;

final class TranslationsWorkspace extends VBox {
    private record ContentField(String key, String label, String source) {}
    private record Entry(String type, String id, String name, String description, List<ContentField> contentFields) {
        @Override public String toString() { return (type.equals("DISH") ? "Dish · " : "Category · ") + name; }
    }
    private record Language(String code, String name) {
        @Override public String toString() { return name; }
    }
    private record Data(List<Entry> entries, List<JsonObject> translations) {}

    private final AdminApi api;
    private final Runnable expired;
    private final ComboBox<Entry> entry = new ComboBox<>();
    private final ComboBox<Language> language = new ComboBox<>();
    private final Label source = new Label();
    private final Label status = new Label();
    private final TextField name = new TextField();
    private final TextArea description = new TextArea();
    private final Label contentHeading = new Label("Ingredient and customization translations");
    private final VBox contentFields = new VBox(8);
    private final ScrollPane contentScroll = new ScrollPane(contentFields);
    private final Map<String, TextField> contentEditors = new LinkedHashMap<>();
    private final Button save = new Button("Save translation");
    private final Button refresh = new Button("Refresh translations");
    private final VBox form;
    private List<JsonObject> records = List.of();
    private final ManagerRefresh<Data> updates;
    private Data displayed;
    private String savedName = "";
    private String savedDescription = "";
    private Map<String, String> savedContent = Map.of();
    private Entry savedEntry;
    private Language savedLanguage;
    private boolean updatingSelection;
    private boolean working;

    TranslationsWorkspace(AdminApi api, Runnable expired) {
        super(12);
        this.api = api;
        this.expired = expired;
        updates = new ManagerRefresh<>(this, expired, this::poll);
        status.setWrapText(true);
        var heading = new Label("Translations");
        heading.getStyleClass().add("heading");
        entry.setPromptText("Catalog entry");
        language.getItems().setAll(new Language("am", "Amharic"), new Language("ar", "Arabic"), new Language("sw", "Kiswahili"));
        language.getSelectionModel().selectFirst();
        entry.setOnAction(event -> selectionChanged());
        language.setOnAction(event -> selectionChanged());
        name.setPromptText("Translated name");
        description.setPromptText("Translated description");
        description.setWrapText(true);
        description.setPrefRowCount(4);
        contentScroll.setFitToWidth(true);
        contentScroll.setPrefViewportHeight(220);
        contentScroll.setMaxHeight(280);
        contentScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        source.setWrapText(true);
        save.disableProperty().bind(entry.valueProperty().isNull());
        save.setOnAction(event -> save());
        refresh.setOnAction(event -> {
            if (!hasEdits() || ManagerRefresh.confirmReload(this)) load();
        });
        form = new VBox(8, new FlowPane(8,5,entry,language), source, name, description,
                contentHeading, contentScroll, save);
        getChildren().addAll(heading, new Label("Blank translations use the catalog's base text."), refresh, status, form);
        load();
    }

    private void load() {
        run(this::readTranslations, this::show);
    }

    private void poll() {
        if (!working) updates.read(this::readTranslations, data -> {
            if (data.equals(displayed)) return;
            if (ManagerRefresh.hasFocus(form) || hasEdits()) {
                status.setText("Translations changed on the server. Your entries are preserved. Use Refresh translations to review.");
            } else show(data);
        }, status::setText);
    }

    private boolean hasEdits() {
        return hasEdits(name.getText(), savedName, description.getText(), savedDescription,
                contentValues(), savedContent);
    }

    static boolean hasEdits(String displayedName, String savedName, String displayedDescription,
                            String savedDescription, Map<String, String> displayedContent,
                            Map<String, String> savedContent) {
        return !displayedName.equals(savedName) || !displayedDescription.equals(savedDescription)
                || !displayedContent.equals(savedContent);
    }

    private Map<String, String> contentValues() {
        var values = new LinkedHashMap<String, String>();
        contentEditors.forEach((key, editor) -> values.put(key, editor.getText()));
        return Map.copyOf(values);
    }

    private void selectionChanged() {
        if (updatingSelection) return;
        if (hasEdits() && !ManagerRefresh.confirmReload(this)) {
            updatingSelection = true;
            try {
                entry.setValue(savedEntry);
                language.setValue(savedLanguage);
            } finally {
                updatingSelection = false;
            }
            return;
        }
        fill();
    }

    private Data readTranslations() throws java.io.IOException, InterruptedException {
        var catalog = api.catalog();
        var entries = new ArrayList<Entry>();
        catalog.getAsJsonArray("categories").forEach(value -> {
            var row = value.getAsJsonObject();
            entries.add(new Entry("CATEGORY", value(row,"id"), value(row,"name"), "", List.of()));
        });
        catalog.getAsJsonArray("items").forEach(value -> {
            var row = value.getAsJsonObject();
            var fields = new ArrayList<ContentField>();
            if (row.has("ingredients") && row.get("ingredients").isJsonArray()) {
                row.getAsJsonArray("ingredients").forEach(ingredient -> {
                    String sourceText = ingredient.getAsString();
                    fields.add(new ContentField("ingredient/" + sourceText, "Ingredient", sourceText));
                });
            }
            if (row.has("customizationGroups") && row.get("customizationGroups").isJsonArray()) {
                row.getAsJsonArray("customizationGroups").forEach(groupValue -> {
                    var group = groupValue.getAsJsonObject();
                    String groupId = value(group, "id");
                    fields.add(new ContentField("customization/" + groupId, "Customization",
                            value(group, "name")));
                    if (group.has("choices") && group.get("choices").isJsonArray()) {
                        group.getAsJsonArray("choices").forEach(choiceValue -> {
                            var choice = choiceValue.getAsJsonObject();
                            fields.add(new ContentField("choice/" + groupId + "/" + value(choice, "id"),
                                    "Option", value(choice, "name")));
                        });
                    }
                });
            }
            entries.add(new Entry("DISH", value(row,"id"), value(row,"name"), value(row,"description"), fields));
        });
        return new Data(entries, api.adminRows("translations").asList().stream().map(row -> row.getAsJsonObject()).toList());
    }

    private void show(Data data) {
        var selected = entry.getValue();
        updatingSelection = true;
        try {
            records = data.translations();
            entry.getItems().setAll(data.entries());
            if (selected != null) entry.setValue(data.entries().stream().filter(row -> row.id().equals(selected.id())
                    && row.type().equals(selected.type())).findFirst().orElse(null));
            fill();
            displayed = data;
            status.setText("");
        } finally {
            updatingSelection = false;
        }
    }

    private void fill() {
        var selected = entry.getValue();
        var current = current();
        source.setText(selected == null ? "" : selected.name() + (selected.description().isBlank() ? "" : "\n" + selected.description()));
        name.setText(current == null ? "" : value(current,"name"));
        description.setText(current == null ? "" : value(current,"description"));
        contentFields.getChildren().clear();
        contentEditors.clear();
        var savedContent = current != null && current.get("content") instanceof JsonObject content
                ? content : new JsonObject();
        if (selected != null) {
            for (var field : selected.contentFields()) {
                var input = new TextField(savedContent.has(field.key())
                        ? savedContent.get(field.key()).getAsString() : "");
                input.setPromptText("Translated text");
                input.setAccessibleText(field.label() + ": " + field.source());
                var label = new Label(field.label() + ": " + field.source());
                label.setWrapText(true);
                contentFields.getChildren().addAll(label, input);
                contentEditors.put(field.key(), input);
            }
        }
        contentHeading.setVisible(!contentEditors.isEmpty());
        contentHeading.setManaged(contentHeading.isVisible());
        contentScroll.setVisible(!contentEditors.isEmpty());
        contentScroll.setManaged(contentScroll.isVisible());
        savedName = name.getText();
        savedDescription = description.getText();
        this.savedContent = contentValues();
        savedEntry = selected;
        savedLanguage = language.getValue();
        description.setDisable(selected == null || !selected.type().equals("DISH"));
    }

    private void save() {
        var selected = entry.getValue();
        var previous = current();
        var body = new JsonObject();
        body.addProperty("targetType", selected.type());
        body.addProperty("targetId", selected.id());
        body.addProperty("locale", language.getValue().code());
        body.addProperty("name", name.getText());
        body.addProperty("description", selected.type().equals("DISH") ? description.getText() : "");
        body.addProperty("expectedVersion", previous == null ? 0 : previous.get("version").getAsLong());
        var translatedContent = new JsonObject();
        body.add("content", translatedContent);
        contentEditors.forEach((key, editor) -> translatedContent.addProperty(key, editor.getText().strip()));
        run(() -> api.adminWrite("translations", "PATCH", body, 200), saved -> {
            acceptSavedTranslation(saved);
            load();
        });
    }

    private void acceptSavedTranslation(JsonObject translation) {
        var updated = new ArrayList<JsonObject>(records);
        updated.removeIf(row -> value(row, "targetType").equals(value(translation, "targetType"))
                && value(row, "targetId").equals(value(translation, "targetId"))
                && value(row, "locale").equals(value(translation, "locale")));
        updated.add(translation);
        records = List.copyOf(updated);
        name.setText(value(translation, "name"));
        description.setText(value(translation, "description"));
        var translatedContent = translation.getAsJsonObject("content");
        contentEditors.forEach((key, editor) -> editor.setText(translatedContent.has(key)
                ? translatedContent.get(key).getAsString() : ""));
        savedName = name.getText();
        savedDescription = description.getText();
        savedContent = contentValues();
    }

    private JsonObject current() {
        var selected = entry.getValue();
        return selected == null ? null : records.stream().filter(row -> selected.type().equals(value(row,"targetType"))
                && selected.id().equals(value(row,"targetId")) && language.getValue().code().equals(value(row,"locale")))
                .findFirst().orElse(null);
    }

    private <T> void run(Callable<T> task, Consumer<T> done) {
        updates.cancel();
        working = true;
        form.setDisable(true);
        refresh.setDisable(true);
        status.setText("Contacting the translation service…");
        AdminWorkspace.background(task, (result, error) -> {
            working = false;
            form.setDisable(false);
            refresh.setDisable(false);
            if (error == null) { status.setText(""); done.accept(result); }
            else if (error instanceof AdminApi.Rejected rejected && (rejected.status == 401 || rejected.status == 403)) expired.run();
            else status.setText("Could not save or read translations. Check the fields and refresh before retrying.");
        });
    }

    private static String value(JsonObject row, String key) { return row.get(key).getAsString(); }
}
