package com.roseroots.kitchen.app;

import com.google.gson.JsonObject;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.stream.Collectors;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.layout.FlowPane;
import javafx.util.Duration;

final class StaffDutyControls extends FlowPane {
    private final SpringBootKitchenService service;
    private final Label status = new Label();
    private final ComboBox<Integer> hours = new ComboBox<>();
    private final Button change = new Button("Start Shift");
    private final Timeline poll = new Timeline(new KeyFrame(Duration.seconds(3), event -> refresh()));
    private SpringBootKitchenService.StaffSession session;
    private JsonObject state;
    private boolean busy;

    StaffDutyControls(SpringBootKitchenService service) {
        super(4, 2);
        setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        this.service = service;
        getStyleClass().add("staff-duty");
        change.getStyleClass().add("staff-navigation-button");
        status.setWrapText(true);
        status.setMaxWidth(270);
        hours.setPrefWidth(63);
        hours.getItems().setAll(4, 8, 12);
        hours.setValue(8);
        hours.setAccessibleText("Shift duration in hours");
        change.setOnAction(event -> update());
        var durationLabel = new Label("Hours");
        durationLabel.setLabelFor(hours);
        durationLabel.visibleProperty().bind(hours.visibleProperty());
        durationLabel.managedProperty().bind(hours.managedProperty());
        getChildren().setAll(status, durationLabel, hours, change);
        poll.setCycleCount(Timeline.INDEFINITE);
        sceneProperty().addListener((observable, previous, current) -> {
            if (current == null) poll.stop();
            else poll.play();
        });
    }

    void reflect(SpringBootKitchenService.StaffSession staff) {
        if (staff != null && !staff.role().equals("CHEF") && !staff.role().equals("WAITER")) staff = null;
        if (session != staff) {
            session = staff;
            state = null;
            busy = false;
            render();
            refresh();
        }
        setVisible(staff != null);
        setManaged(staff != null);
    }

    private void refresh() {
        if (session == null || busy) return;
        var actor = session;
        busy = true;
        change.setDisable(true);
        service.staffDuty().whenComplete((data, failure) -> Platform.runLater(() -> received(actor, data, failure)));
    }

    private void update() {
        if (busy || state == null) return;
        var actor = session;
        busy = true;
        change.setDisable(true);
        status.setText("Saving duty status…");
        service.changeDuty(state.get("onDuty").getAsBoolean() ? 0 : hours.getValue(), state.get("version").getAsLong())
                .whenComplete((data, failure) -> Platform.runLater(() -> received(actor, data, failure)));
    }

    private void received(SpringBootKitchenService.StaffSession actor, JsonObject data, Throwable failure) {
        if (session != actor) return;
        busy = false;
        state = failure == null ? data : null;
        var codes = state == null ? null : state.getAsJsonArray("stationCodes");
        var stations = codes == null ? java.util.Set.<String>of() : codes.asList().stream()
                .map(com.google.gson.JsonElement::getAsString).collect(Collectors.toUnmodifiableSet());
        service.displayDuty(actor, state != null && state.get("onDuty").getAsBoolean(), stations);
        render();
        if (failure != null) status.setText("Duty status unavailable. Reconnecting…");
    }

    private void render() {
        change.setDisable(state == null);
        hours.setDisable(state == null);
        if (state == null) {
            status.setText("Checking duty status");
            return;
        }
        boolean on = state.get("onDuty").getAsBoolean();
        var assignment = state.getAsJsonArray(session.role().equals("CHEF") ? "stations" : "tables");
        String area = assignment.asList().stream().map(com.google.gson.JsonElement::getAsString)
                .collect(Collectors.joining(", "));
        if (session.role().equals("WAITER")) {
            area = state.has("allTables") && state.get("allTables").getAsBoolean() ? "All dine-in tables"
                    : area.isEmpty() ? "No dine-in tables" : "Tables " + area;
            if (state.has("takeawayAllowed") && state.get("takeawayAllowed").getAsBoolean()) area += " | Takeaway";
        } else if (area.isEmpty()) area = "No station assigned";
        status.setText((on ? "On Duty" : "Off Duty") + " | " + area + time("shiftStartedAt", "Start")
                + time("availableUntil", on ? "Ends" : "Last end"));
        change.setText(on ? "End Shift" : "Start Shift");
        hours.setDisable(on);
        hours.setVisible(!on);
        hours.setManaged(!on);
    }

    private String time(String field, String label) {
        if (!state.has(field) || state.get(field).isJsonNull()) return "";
        var time = OffsetDateTime.parse(state.get(field).getAsString()).atZoneSameInstant(ZoneId.systemDefault());
        return " | " + label + " " + DateTimeFormatter.ofPattern("MMM d HH:mm").format(time);
    }
}
