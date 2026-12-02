package com.roseroots.kitchen.screens;

import com.roseroots.kitchen.components.StaffDialogs;

import com.roseroots.kitchen.service.http.ConnectedAssistanceRequest;
import com.roseroots.kitchen.service.http.ConnectedAssistanceRequest.State;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

public final class ConnectedAssistanceView extends VBox {
    private final SpringBootKitchenService rest;
    private final ScrollPane scroll;
    private final IntConsumer activeCount;
    private final java.util.function.Consumer<List<ConnectedAssistanceRequest>> observed;
    private final PauseTransition next = new PauseTransition();
    private final Label status = label("Loading assistance requests…", "connection-state");
    private final VBox rows = new VBox(8);
    private List<ConnectedAssistanceRequest> snapshot = List.of();
    private ConnectedAssistanceRequest queued;
    private boolean fetching;
    private boolean stopped;
    private int failures;
    private SpringBootKitchenService.StaffSession shownStaff;
    private boolean shownDuty;
    private record DraftKey(UUID requestId, String action) {}
    private record ResponseDraft(String text, int anchor, int caret, long expectedVersion) {}
    private final Map<DraftKey, ResponseDraft> responseDrafts = new java.util.HashMap<>();
    private record Waiter(UUID id, String username) {
        @Override public String toString() { return username; }
    }

    private void chooseWaiter(ConnectedAssistanceRequest row, SpringBootKitchenService.StaffSession actor) {
        rest.eligibleWaiters(row).whenComplete((values, failure) -> Platform.runLater(() -> {
            if (stopped || rest.signedInStaff() != actor || getScene() == null) return;
            if (failure != null || values.isEmpty()) {
                status.setText(failure == null
                        ? "No eligible on-duty Waiter is available for this request."
                        : "Could not load eligible Waiters. Check the connection and select Reassign to try again.");
                return;
            }
            var dialog = new javafx.scene.control.Dialog<javafx.scene.control.ButtonType>();
            dialog.initOwner(getScene().getWindow());
            dialog.setTitle("Reassign assistance");
            dialog.setHeaderText("Choose an on-duty Waiter and record the reason");
            var waiters = new javafx.scene.control.ComboBox<Waiter>();
            values.forEach(value -> {
                var record = value.getAsJsonObject();
                waiters.getItems().add(new Waiter(UUID.fromString(record.get("id").getAsString()), record.get("username").getAsString()));
            });
            waiters.getSelectionModel().selectFirst();
            var reason = new javafx.scene.control.TextField();
            reason.setPromptText("Reassignment reason");
            reason.setAccessibleText("Reassignment reason");
            waiters.setAccessibleText("On-duty Waiter");
            dialog.getDialogPane().setContent(new VBox(8, new Label("On-duty Waiter"), waiters, reason));
            var ok = javafx.scene.control.ButtonType.OK;
            dialog.getDialogPane().getButtonTypes().setAll(ok, javafx.scene.control.ButtonType.CANCEL);
            var reassign = (Button) dialog.getDialogPane().lookupButton(ok);
            reassign.setText("Reassign");
            reassign.disableProperty().bind(javafx.beans.binding.Bindings.createBooleanBinding(() -> {
                String text = reason.getText().strip();
                return text.isEmpty() || text.codePointCount(0, text.length()) > 240;
            }, reason.textProperty()));
            StaffDialogs.theme(dialog);
            if (dialog.showAndWait().orElse(null) == ok && rest.signedInStaff() == actor) {
                rest.reassignAssistance(row, waiters.getValue().id(), reason.getText().strip())
                        .whenComplete((ignored, error) -> Platform.runLater(() -> {
                            if (stopped) return;
                            status.setText(error == null ? "Assistance reassigned." : "Could not reassign. Check the latest status.");
                            if (!fetching) { next.stop(); read(); }
                        }));
            }
        }));
    }

    public ConnectedAssistanceView(SpringBootKitchenService rest, IntConsumer activeCount,
                                   java.util.function.Consumer<List<ConnectedAssistanceRequest>> observed) {
        this.rest = rest;
        this.activeCount = activeCount;
        this.observed = observed;
        setSpacing(8);
        rows.getStyleClass().add("ticket-list");
        scroll = new ScrollPane(rows);
        scroll.setFitToWidth(true);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        getChildren().addAll(status, scroll);
        next.setOnFinished(event -> read());
        read();
    }

    public void focusRequest(UUID id) {
        Platform.runLater(() -> {
            var card = rows.getChildren().stream().filter(node -> id.equals(node.getUserData())).findFirst();
            if (card.isEmpty() || getScene() == null) return;
            applyCss();
            layout();
            double scrollable = rows.getBoundsInLocal().getHeight() - scroll.getViewportBounds().getHeight();
            scroll.setVvalue(scrollable > 0 ? Math.clamp(card.get().getBoundsInParent().getMinY() / scrollable, 0, 1) : 0);
            card.get().requestFocus();
        });
    }

    public void clearWorkspace() {
        responseDrafts.clear();
        queued = null;
        snapshot = List.of();
        render();
    }

    public void stop() {
        stopped = true;
        next.stop();
        queued = null;
    }

    private void read() {
        if (stopped) return;
        fetching = true;
        var actor = rest.signedInStaff();
        rest.assistanceRequests().whenComplete((requests, failure) ->
                Platform.runLater(() -> {
                    if (stopped) return;
                    if (actor != rest.signedInStaff()) {
                        queued = null;
                        snapshot = List.of();
                        render();
                        read();
                        return;
                    }
                    received(requests, failure);
                }));
    }

    private void received(List<ConnectedAssistanceRequest> requests, Throwable failure) {
        if (stopped) return;
        fetching = false;
        var action = queued;
        queued = null;
        Map<UUID, Long> versions = snapshot.stream().collect(Collectors.toMap(
                ConnectedAssistanceRequest::id, ConnectedAssistanceRequest::version));
        if (failure != null || requests.stream().anyMatch(row -> row.version() < versions.getOrDefault(row.id(), 0L))) {
            failures = Math.min(failures + 1, 4);
            snapshot = List.of();
            status.setText(action == null ? "Assistance could not synchronize. Retrying."
                    : "The queued action was not sent. Assistance is reconnecting.");
            render();
        } else {
            boolean changed = failures > 0 || !snapshot.equals(requests) || rows.getChildren().isEmpty()
                    || shownStaff != rest.signedInStaff() || shownDuty != rest.waiterOnDuty();
            failures = 0;
            snapshot = requests;
            observed.accept(requests);
            boolean recovered = false;
            for (var request : requests) recovered |= reconcileDrafts(request);
            if (recovered) status.setText("Response confirmed in the request history.");
            if (action != null) {
                if (snapshot.contains(action)) {
                    write(action);
                    return;
                }
                status.setText("This request changed before the action was sent. Review the latest status.");
                changed = true;
            } else if (status.getText().startsWith("Loading") || status.getText().contains("reconnect")
                    || status.getText().contains("Retrying")) {
                status.setText("Assistance synchronizes automatically.");
            }
            if (changed) render();
        }
        next.setDuration(Duration.seconds(Math.min(30, 3L << failures)));
        next.playFromStart();
    }

    private boolean reconcileDrafts(ConnectedAssistanceRequest request) {
        return responseDrafts.entrySet().removeIf(entry -> entry.getKey().requestId().equals(request.id())
                && request.recorded(entry.getKey().action(), entry.getValue().text().strip(),
                        entry.getValue().expectedVersion()));
    }

    private void advance(ConnectedAssistanceRequest request) {
        if (fetching) {
            if (queued == null) {
                queued = request;
                status.setText("Checking the current request version…");
                render();
            }
        } else {
            write(request);
        }
    }

    private void write(ConnectedAssistanceRequest request) {
        save(rest.advanceAssistance(request));
    }

    private void save(java.util.concurrent.CompletionStage<ConnectedAssistanceRequest> change) {
        save(change, () -> {});
    }

    private void save(java.util.concurrent.CompletionStage<ConnectedAssistanceRequest> change, Runnable onSuccess) {
        next.stop();
        rows.setDisable(true);
        status.setText("Saving assistance status…");
        var actor = rest.signedInStaff();
        change.whenComplete((updated, failure) -> Platform.runLater(() -> {
            if (stopped) return;
            if (actor != rest.signedInStaff()) {
                snapshot = List.of();
                rows.setDisable(false);
                render();
                read();
                return;
            }
            if (failure == null) {
                onSuccess.run();
                snapshot = snapshot.stream().map(row -> row.id().equals(updated.id()) ? updated : row).toList();
                status.setText("Assistance status saved.");
            } else {
                status.setText("The change could not be confirmed. Checking the latest requests.");
            }
            rows.setDisable(false);
            render();
            if (!fetching) read();
        }));
    }

    private Button concernAction(ConnectedAssistanceRequest request, String title, String action, boolean textRequired) {
        var button = new Button(title);
        button.setOnAction(event -> {
            var actor = rest.signedInStaff();
            if (!textRequired) {
                save(rest.updateConcern(request, action, null));
                return;
            }
            var key = new DraftKey(request.id(), action);
            var saved = responseDrafts.getOrDefault(key, new ResponseDraft("", 0, 0, 0));
            var dialog = new javafx.scene.control.TextInputDialog(saved.text());
            dialog.getEditor().setAccessibleText("Message to Customer");
            dialog.setOnShown(ignored -> javafx.application.Platform.runLater(() ->
                    dialog.getEditor().selectRange(saved.anchor(), saved.caret())));
            dialog.initOwner(getScene().getWindow());
            dialog.setTitle(title);
            dialog.setHeaderText(title + " · " + request.orderNumber());
            dialog.setContentText("Customer-visible message (1–240 characters)");
            var confirm = dialog.getDialogPane().lookupButton(javafx.scene.control.ButtonType.OK);
            confirm.disableProperty().bind(javafx.beans.binding.Bindings.createBooleanBinding(
                    () -> dialog.getEditor().getText().isBlank() || dialog.getEditor().getText().strip().length() > 240,
                    dialog.getEditor().textProperty()));
            StaffDialogs.theme(dialog);
            var result = dialog.showAndWait();
            if (rest.signedInStaff() != actor) return;
            result.ifPresent(text -> {
                responseDrafts.put(key, new ResponseDraft(text, dialog.getEditor().getAnchor(), dialog.getEditor().getCaretPosition(), request.version()));
                save(rest.updateConcern(request, action, text.strip()), () -> responseDrafts.remove(key));
            });
        });
        return button;
    }

    private void concernCard(VBox card, ConnectedAssistanceRequest request) {
        long elapsed = Math.max(0, java.time.Duration.between(request.orderAcceptedAt(), java.time.Instant.now()).toMinutes());
        String orderState = request.orderStatus().replace('_', ' ').toLowerCase(java.util.Locale.ENGLISH);
        card.getChildren().add(label(request.orderNumber() + " · " + orderState + " · " + elapsed + " min since ordering"
                + (request.rush() ? " · Rush" : "") + (request.delayed() ? " · Delayed" : ""), "metadata"));
        for (var event : request.events()) {
            var action = switch (event.action()) {
                case "ACKNOWLEDGE" -> "Acknowledged";
                case "ESCALATE" -> "Escalated to a Supervisor";
                case "RESPOND" -> "Staff response";
                case "RESOLVE" -> "Resolution";
                default -> "Update";
            };
            var stamp = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(event.at());
            card.getChildren().add(label(action + " · " + stamp + (event.message().isEmpty() ? "" : "\n" + event.message()), "customer-note"));
        }
        var actor = shownStaff;
        if (actor == null || request.status() == State.COMPLETED) return;
        boolean assigned = shownDuty && actor.id().equals(request.ownerStaffId());
        boolean supervisor = "SUPERVISOR".equals(actor.role());
        var actions = new javafx.scene.layout.FlowPane(8, 5);
        if (shownDuty && request.status() == State.SUBMITTED && (request.ownerStaffId() == null || assigned)) {
            actions.getChildren().add(concernAction(request, "Acknowledge", "ACKNOWLEDGE", false));
        }
        if (assigned && request.status() == State.ACKNOWLEDGED
                || (assigned || supervisor) && request.status() == State.ESCALATED) {
            actions.getChildren().addAll(concernAction(request, "Respond", "RESPOND", true),
                    concernAction(request, "Resolve", "RESOLVE", true));
        }
        if (assigned && request.status() == State.ACKNOWLEDGED) {
            actions.getChildren().add(concernAction(request, "Escalate", "ESCALATE", false));
        }
        if (supervisor && request.status() == State.ESCALATED) {
            card.getChildren().add(label("Check station workload in Kitchen Overview. Apply Rush there only if warranted.", "metadata"));
        }
        if (!actions.getChildren().isEmpty()) card.getChildren().add(actions);
    }

    private void render() {
        rows.getChildren().clear();
        shownStaff = rest.signedInStaff();
        shownDuty = rest.waiterOnDuty();
        activeCount.accept((int) snapshot.stream().filter(row -> row.status() != State.COMPLETED).count());
        snapshot.stream().sorted(Comparator.comparing((ConnectedAssistanceRequest row) -> row.status() == State.COMPLETED)
                .thenComparing(ConnectedAssistanceRequest::updatedAt, Comparator.reverseOrder()))
                .forEach(request -> {
                    var header = new javafx.scene.layout.FlowPane(8, 4, label(request.destination(), "destination"),
                            label(request.type().label, "item-name"), label(request.concern() && request.status() == State.COMPLETED
                                    ? "Resolved" : request.concern() && request.status() == State.SUBMITTED ? "Received"
                                    : request.status().label, "normal"));
                    var card = new VBox(5, header,
                            label(DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
                                    .format(request.submittedAt()), "metadata"));
                    card.getStyleClass().addAll("ticket", "assistance-card");
                    card.setUserData(request.id());
                    if (!request.note().isBlank()) card.getChildren().add(label(request.note(), "customer-note"));
                    if (!request.concern()) card.getChildren().add(label(request.id().toString(), "metadata"));
                    if (request.concern()) concernCard(card, request);
                    else if (request.status() != State.COMPLETED && shownStaff != null
                            && shownDuty
                            && (shownStaff.id().equals(request.ownerStaffId())
                               || request.ownerStaffId() == null && request.status() == State.SUBMITTED)) {
                        var action = new Button(request.status().action);
                        action.setId("assistance-action-" + request.id());
                        action.setDisable(queued != null);
                        action.setOnAction(event -> advance(request));
                        card.getChildren().add(action);
                    }
                    if (request.status() != State.COMPLETED && shownStaff != null && "SUPERVISOR".equals(shownStaff.role())) {
                        var reassign = new Button("Reassign");
                        var actor = shownStaff;
                        reassign.setOnAction(event -> chooseWaiter(request, actor));
                        card.getChildren().add(reassign);
                    }
                    if (request.status() != State.COMPLETED && request.ownerStaffId() != null) {
                        card.getChildren().add(label(shownStaff != null && shownStaff.id().equals(request.ownerStaffId())
                                ? "Assigned to you" : "Assigned to a Waiter", "metadata"));
                    }
                    rows.getChildren().add(card);
                });
        if (snapshot.isEmpty() && failures == 0) rows.getChildren().add(label("No assistance requests.", "empty"));
    }

    private static Label label(String text, String style) {
        var label = new Label(text);
        label.getStyleClass().add(style);
        label.setWrapText(true);
        return label;
    }
}
