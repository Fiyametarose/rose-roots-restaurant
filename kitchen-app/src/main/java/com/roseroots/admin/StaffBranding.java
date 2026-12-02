package com.roseroots.admin;

import com.google.gson.JsonObject;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.SimpleObjectProperty;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import javafx.util.Duration;

/** Displays the public branding settings with the packaged identity as the offline fallback. */
public final class StaffBranding {
    private static final String FALLBACK_LOGO = "/admin/rose-mark.png";
    record Identity(String name, String descriptor, String logo) {}
    private final SimpleObjectProperty<Identity> identity = new SimpleObjectProperty<>(new Identity(
            "Rose & Roots", "Restaurant", StaffBranding.class.getResource(FALLBACK_LOGO).toExternalForm()));
    private boolean busy;
    private boolean closed;

    public StaffBranding(Stage stage, String origin, String titleSuffix) {
        identity.addListener((property, previous, current) -> stage.setTitle(current.name() + titleSuffix));
        stage.setTitle(identity.get().name() + titleSuffix);
        AdminApi api;
        try {
            api = new AdminApi(origin);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        var polling = new Timeline(new KeyFrame(Duration.seconds(15), event -> refresh(api)));
        polling.setCycleCount(Timeline.INDEFINITE);
        stage.addEventHandler(WindowEvent.WINDOW_HIDDEN, event -> {
            closed = true;
            polling.stop();
        });
        polling.play();
        refresh(api);
    }

    public void bind(Label name, Label caption, ImageView mark) {
        name.textProperty().bind(javafx.beans.binding.Bindings.createStringBinding(() -> identity.get().name(), identity));
        if (caption != null) caption.textProperty().bind(javafx.beans.binding.Bindings.createStringBinding(
                () -> identity.get().descriptor().toUpperCase(java.util.Locale.ROOT), identity));
        mark.managedProperty().bind(mark.visibleProperty());
        setLogo(mark, identity.get().logo());
        var listener = new javafx.beans.value.ChangeListener<Identity>() {
            @Override public void changed(javafx.beans.value.ObservableValue<? extends Identity> property,
                                          Identity previous, Identity current) {
                if (!java.util.Objects.equals(previous.logo(), current.logo())) setLogo(mark, current.logo());
            }
        };
        // Detached Manager pages must not be kept alive by the poller's property.
        var weak = new javafx.beans.value.WeakChangeListener<>(listener);
        mark.getProperties().put(StaffBranding.class, listener);
        identity.addListener(weak);
    }

    private void refresh(AdminApi api) {
        if (busy || closed) return;
        busy = true;
        api.publicBranding().thenApply(data -> decode(data, api::imageUrl)).whenComplete((brand, failure) ->
                Platform.runLater(() -> {
                    busy = false;
                    if (!closed && failure == null && !identity.get().equals(brand)) identity.set(brand);
                }));
    }

    static Identity decode(JsonObject data, java.util.function.Function<String, String> resolve) {
        String name = data.get("name").getAsString();
        String descriptor = data.get("descriptor").getAsString();
        if (name.isBlank() || descriptor.isBlank()) throw new IllegalArgumentException("Missing public branding");
        var value = data.get("logoReference");
        String reference = value == null || value.isJsonNull() ? null : value.getAsString();
        if (reference == null) return new Identity(name, descriptor, null);
        if (!reference.matches("/api/v1/settings/logo/(default|[a-f0-9-]{36})"))
            throw new IllegalArgumentException("Invalid public logo");
        String logo = resolve.apply(reference);
        if (logo.isBlank()) throw new IllegalArgumentException("Invalid public logo");
        return new Identity(name, descriptor, logo);
    }

    private static void setLogo(ImageView mark, String url) {
        mark.setImage(url == null ? null : new Image(url, url.startsWith("http")));
        mark.setVisible(url != null);
    }
}
