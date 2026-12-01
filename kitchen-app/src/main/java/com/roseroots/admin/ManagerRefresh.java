package com.roseroots.admin;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.util.Duration;

final class ManagerRefresh<T> {
    private final Node owner;
    private final Runnable expired;
    private final Timeline timer = new Timeline();
    private FutureTask<Void> pending;
    private long generation;
    private long retryAt;
    private int failures;
    private boolean disconnected;

    ManagerRefresh(Node owner, Runnable expired, Runnable poll) {
        this.owner = owner;
        this.expired = expired;
        timer.getKeyFrames().add(new KeyFrame(Duration.seconds(5), event -> {
            if (pending == null && System.nanoTime() >= retryAt && visible(owner)) poll.run();
        }));
        timer.setCycleCount(Timeline.INDEFINITE);
        owner.sceneProperty().addListener((changed, old, scene) -> {
            if (scene == null) {
                timer.stop();
                cancel();
            } else {
                timer.playFromStart();
            }
        });
        if (owner.getScene() != null) timer.play();
    }

    void cancel() {
        generation++;
        if (pending != null) pending.cancel(true);
        pending = null;
    }

    void read(Callable<T> request, Consumer<T> received, Consumer<String> connection) {
        if (pending != null) return;
        long revision = ++generation;
        var task = new FutureTask<Void>(() -> {
            T value = null;
            Exception error = null;
            try {
                value = request.call();
            } catch (Exception failure) {
                error = failure;
            }
            T data = value;
            Exception failure = error;
            Platform.runLater(() -> {
                if (revision == generation) complete(data, failure, received, connection);
            });
            return null;
        });
        pending = task;
        Thread.ofVirtual().name("manager-refresh").start(task);
    }

    private void complete(T data, Exception failure, Consumer<T> received, Consumer<String> connection) {
        pending = null;
        if (!visible(owner)) return;
        if (failure instanceof AdminApi.Rejected rejected && (rejected.status == 401 || rejected.status == 403)) {
            expired.run();
        } else if (failure != null) {
            disconnected = true;
            failures = Math.min(failures + 1, 4);
            retryAt = System.nanoTime() + java.time.Duration.ofSeconds(5L << failures).toNanos();
            connection.accept("Could not refresh from the server. Showing the last loaded data. Retrying automatically.");
        } else {
            failures = 0;
            retryAt = 0;
            if (disconnected) connection.accept("Connected to shared services.");
            disconnected = false;
            received.accept(data);
        }
    }

    private static boolean visible(Node node) {
        var scene = node.getScene();
        if (scene == null || scene.getWindow() == null || !scene.getWindow().isShowing()) return false;
        for (Node current = node; current != null; current = current.getParent()) {
            if (!current.isVisible()) return false;
        }
        return true;
    }

    static boolean hasFocus(Node node) {
        if (node.getScene() == null) return false;
        for (Node focus = node.getScene().getFocusOwner(); focus != null; focus = focus.getParent()) {
            if (focus == node) return true;
        }
        return false;
    }

    static boolean modalOpen(Node node) {
        if (node.getScene() == null) return false;
        return javafx.stage.Window.getWindows().stream().anyMatch(window -> window.isShowing()
                && window instanceof javafx.stage.Stage stage && stage.getOwner() == node.getScene().getWindow());
    }

    static java.util.Map<Node, Object> values(Node node) {
        var values = new java.util.IdentityHashMap<Node, Object>();
        collect(node, values);
        return values;
    }

    private static void collect(Node node, java.util.Map<Node, Object> values) {
        switch (node) {
            case null -> {}
            case javafx.scene.control.TextInputControl text when text.isEditable() -> values.put(node, text.getText());
            case javafx.scene.control.CheckBox check -> values.put(node, check.isSelected());
            case javafx.scene.control.ComboBoxBase<?> choice -> values.put(node, choice.getValue());
            case javafx.scene.control.ScrollPane scroll -> collect(scroll.getContent(), values);
            case javafx.scene.control.TabPane tabs -> tabs.getTabs().forEach(tab -> collect(tab.getContent(), values));
            case javafx.scene.layout.Pane pane -> pane.getChildren().forEach(child -> collect(child, values));
            default -> {}
        }
    }

    static boolean edited(Node node, java.util.Map<Node, Object> saved) {
        var displayed = values(node);
        return displayed.size() != saved.size() || displayed.entrySet().stream()
                .anyMatch(entry -> !saved.containsKey(entry.getKey())
                        || !java.util.Objects.equals(entry.getValue(), saved.get(entry.getKey())));
    }

    static boolean confirmReload(Node owner) {
        var dialog = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.CONFIRMATION,
                "Reload the saved server values? Your unsaved entries on this page will be discarded.",
                javafx.scene.control.ButtonType.OK, javafx.scene.control.ButtonType.CANCEL);
        dialog.setHeaderText("Reload latest server values");
        dialog.initOwner(owner.getScene().getWindow());
        ((javafx.scene.control.Button) dialog.getDialogPane().lookupButton(javafx.scene.control.ButtonType.OK))
                .setText("Reload saved values");
        com.roseroots.kitchen.components.StaffDialogs.theme(dialog);
        return dialog.showAndWait().orElse(null) == javafx.scene.control.ButtonType.OK;
    }

    static <R> void updateRows(javafx.scene.control.TableView<R> table, java.util.List<R> rows,
                               java.util.function.Function<R, String> key) {
        var current = table.getItems();
        if (current.equals(rows)) return;
        R selected = table.getSelectionModel().getSelectedItem();
        R focused = table.getFocusModel().getFocusedItem();
        var bars = new java.util.IdentityHashMap<javafx.scene.control.ScrollBar, Double>();
        table.lookupAll(".scroll-bar").forEach(node -> {
            if (node instanceof javafx.scene.control.ScrollBar bar) bars.put(bar, bar.getValue());
        });
        boolean samePositions = current.size() == rows.size() && java.util.stream.IntStream.range(0, current.size())
                .allMatch(index -> key.apply(current.get(index)).equals(key.apply(rows.get(index))));
        if (samePositions) {
            for (int index = 0; index < current.size(); index++) {
                if (!current.get(index).equals(rows.get(index))) current.set(index, rows.get(index));
            }
        } else current.setAll(rows);
        if (!table.getSortOrder().isEmpty()) table.sort();
        for (int index = 0; index < current.size(); index++) {
            String id = key.apply(current.get(index));
            if (selected != null && id.equals(key.apply(selected))) table.getSelectionModel().select(index);
            if (focused != null && id.equals(key.apply(focused))) table.getFocusModel().focus(index);
        }
        table.layout();
        bars.forEach(javafx.scene.control.ScrollBar::setValue);
    }
}
