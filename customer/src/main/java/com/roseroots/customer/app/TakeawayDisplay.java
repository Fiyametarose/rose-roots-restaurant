package com.roseroots.customer.app;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.roseroots.customer.services.api.BackendAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.TilePane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

final class TakeawayDisplay {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final PauseTransition refresh = new PauseTransition();
    private final Label connection = label("Connecting to pickup orders...", "pickup-connection");
    private final TilePane submitted = tiles();
    private final TilePane preparing = tiles();
    private final TilePane ready = tiles();
    private HttpRequest request;
    private CompletableFuture<Snapshot> fetching;
    private Snapshot shown;
    private int failures;
    private boolean closed;

    static void show(Stage stage, String configuredOrigin, boolean fullscreen) {
        new TakeawayDisplay().open(stage, configuredOrigin, fullscreen);
    }

    private void open(Stage stage, String configuredOrigin, boolean fullscreen) {
        var heading = new VBox(6, label("Takeaway pickup", "pickup-title"), connection);
        heading.setAlignment(Pos.CENTER);
        heading.getStyleClass().add("pickup-header");

        var columns = new GridPane(16, 16);
        columns.setPadding(new Insets(18));
        var waiting = section("SUBMITTED", submitted, "pickup-submitted");
        var cooking = section("PREPARING", preparing, "pickup-preparing");
        var pickup = section("READY TO COLLECT", ready, "pickup-ready");
        var sections = List.of(waiting, cooking, pickup);
        for (int i = 0; i < sections.size(); i++) {
            var section = sections.get(i);
            columns.add(section, 0, i);
            GridPane.setHgrow(section, Priority.ALWAYS);
            GridPane.setValignment(section, javafx.geometry.VPos.TOP);
        }

        var scroller = new ScrollPane(columns);
        scroller.setFitToWidth(true);
        scroller.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroller.viewportBoundsProperty().addListener((property, before, after) -> {
            boolean wide = after.getWidth() >= 780;
            for (int i = 0; i < sections.size(); i++) {
                var section = sections.get(i);
                GridPane.setColumnIndex(section, wide ? i : 0);
                GridPane.setRowIndex(section, wide ? 0 : i);
                section.setPrefWidth(Math.max(0, (after.getWidth() - (wide ? 68 : 36)) / (wide ? 3 : 1)));
            }
        });

        var shell = new BorderPane(scroller);
        shell.setTop(heading);
        var scene = new Scene(shell, 1060, 680);
        scene.getStylesheets().addAll(getClass().getResource("/styles/theme.css").toExternalForm(),
                getClass().getResource("/styles/takeaway-display.css").toExternalForm());
        stage.setScene(scene);
        stage.setTitle("Takeaway pickup");
        stage.setMinWidth(380);
        stage.setMinHeight(320);
        stage.setFullScreen(fullscreen);
        stage.setOnHidden(event -> {
            closed = true;
            refresh.stop();
            if (fetching != null) fetching.cancel(true);
            client.shutdownNow();
        });
        stage.show();
        try {
            URI api = BackendAddress.configured(configuredOrigin).orElseThrow().api();
            request = HttpRequest.newBuilder(api.resolve("takeaway-display")).timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json").GET().build();
            refresh.setOnFinished(event -> load());
            load();
        } catch (IllegalArgumentException | java.util.NoSuchElementException invalid) {
            connection.setText("Set the trusted HTTPS backend in " + BackendAddress.ENVIRONMENT_VARIABLE + ".");
        }
    }

    private void load() {
        if (closed || fetching != null) return;
        fetching = client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            if (response.statusCode() != 200) throw new IllegalStateException("Pickup status unavailable");
            return Snapshot.read(response.body());
        });
        fetching.whenComplete((snapshot, failure) -> Platform.runLater(() -> {
            if (closed) return;
            fetching = null;
            if (failure == null) {
                failures = 0;
                connection.setText("Watch for your pickup number");
                if (!snapshot.equals(shown)) {
                    render(submitted, snapshot.submitted(), "No orders awaiting preparation");
                    render(preparing, snapshot.preparing(), "No orders preparing");
                    render(ready, snapshot.ready(), "No orders ready for pickup");
                    shown = snapshot;
                }
            } else {
                failures = Math.min(failures + 1, 4);
                connection.setText("Pickup status unavailable. Reconnecting...");
                shown = null;
                submitted.getChildren().clear();
                preparing.getChildren().clear();
                ready.getChildren().clear();
            }
            refresh.setDuration(javafx.util.Duration.seconds(3L << failures));
            refresh.playFromStart();
        }));
    }

    private static VBox section(String title, TilePane numbers, String style) {
        var heading = label(title, "pickup-section-title");
        heading.setMaxWidth(Double.MAX_VALUE);
        var section = new VBox(12, heading, numbers);
        section.getStyleClass().addAll("pickup-section", style);
        section.setMinWidth(0);
        return section;
    }

    private static TilePane tiles() {
        var tile = new TilePane(10, 10);
        tile.setPrefColumns(1);
        tile.setTileAlignment(Pos.CENTER);
        return tile;
    }

    private static void render(TilePane tiles, List<String> references, String empty) {
        tiles.getChildren().setAll(references.isEmpty() ? List.of(label(empty, "pickup-empty"))
                : references.stream().map(reference -> label(reference, "pickup-number")).toList());
    }

    private static Label label(String text, String style) {
        var label = new Label(text);
        label.setWrapText(true);
        label.setAlignment(Pos.CENTER);
        label.getStyleClass().add(style);
        return label;
    }

    record Snapshot(List<String> submitted, List<String> preparing, List<String> ready) {
        static Snapshot read(String body) {
            var json = JsonParser.parseString(body).getAsJsonObject();
            if (!json.keySet().equals(Set.of("submitted", "preparing", "ready"))) {
                throw new IllegalArgumentException("Unexpected fields in pickup display");
            }
            var seen = new HashSet<String>();
            return new Snapshot(references(json.getAsJsonArray("submitted"), seen),
                    references(json.getAsJsonArray("preparing"), seen),
                    references(json.getAsJsonArray("ready"), seen));
        }

        private static List<String> references(JsonArray entries, Set<String> seen) {
            return entries.asList().stream().map(entry -> {
                if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("Expected a pickup reference");
                }
                String code = entry.getAsString();
                if (!code.matches("P-[0-9]{3,19}") || !seen.add(code)) {
                    throw new IllegalArgumentException("Invalid or duplicate pickup reference");
                }
                return code;
            }).toList();
        }
    }
}
