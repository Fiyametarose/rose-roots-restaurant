package com.roseroots.admin;

import com.roseroots.kitchen.components.StaffDialogs;

import com.google.gson.JsonObject;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import javafx.scene.control.Button;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

final class StaffWorkspace extends VBox {
    private static final DateTimeFormatter CREDENTIAL_TIME = DateTimeFormatter
            .ofPattern("MMM d, uuuu · HH:mm z").withZone(ZoneId.systemDefault());
    private final AdminApi api;
    private final Runnable expired;
    private final VBox accountList = new VBox(6);
    private final VBox archivedList = new VBox(6);
    private final Label status = new Label();
    private final TextField username = new TextField();
    private final PasswordField password = new PasswordField();
    private final ComboBox<String> role = new ComboBox<>();
    private final Button create = new Button("Create account");
    private final Button refresh = new Button("Refresh staff");
    private final VBox workstationRows = new VBox(6);
    private final TextField workstationLabel = new TextField();
    private final Button issueWorkstation = new Button("Issue workstation credential");
    private final Button copyWorkstation = new Button("Copy new workstation credential once");
    private String workstationToken;
    private record StaffData(com.google.gson.JsonArray accounts, com.google.gson.JsonArray devices) {}
    private final ManagerRefresh<StaffData> updates;
    private StaffData displayed;
    private boolean working;

    StaffWorkspace(AdminApi api, Runnable expired) {
        super(10);
        this.api = api;
        this.expired = expired;
        updates = new ManagerRefresh<>(this, expired, this::poll);
        var heading = new Label("Staff & Security");
        heading.getStyleClass().add("heading");
        username.setPromptText("Username");
        password.setPromptText("At least 12 characters");
        role.getItems().addAll("CHEF", "SUPERVISOR", "WAITER", "MANAGER");
        role.getSelectionModel().selectFirst();
        create.setOnAction(event -> create());
        refresh.setOnAction(event -> load());
        var accounts = new TabPane(new Tab("Current accounts", accountList), new Tab("Archived accounts", archivedList));
        accounts.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        var usernameLabel = new Label("Username");
        usernameLabel.setLabelFor(username);
        var roleLabel = new Label("Role");
        roleLabel.setLabelFor(role);
        var passwordLabel = new Label("Initial password");
        passwordLabel.setLabelFor(password);
        var roleSummary = text(roleDescription(role.getValue()));
        role.valueProperty().addListener((observable, old, selected) -> roleSummary.setText(roleDescription(selected)));
        var form = new VBox(8, new Label("Create staff account"),
                new FlowPane(12, 8, new VBox(4, usernameLabel, username), new VBox(4, roleLabel, role),
                        new VBox(4, passwordLabel, password)), roleSummary, create);
        form.getStyleClass().add("staff-panel");
        var accountPanel = new VBox(12, form, accounts);
        var workstationPanel = new VBox(10, new Label("Shared Kitchen workstations"),
                text("A workstation credential connects this device to the shared Kitchen dashboard. Staff sign in personally for preparation, handoff and other actions assigned to their role."),
                text("Customer terminals use their own separate credentials."),
                new FlowPane(8, 5, workstationLabel, issueWorkstation, copyWorkstation), workstationRows);
        var workstationTab = scrollableTab("Kitchen Workstations", workstationPanel);
        var areas = new TabPane(scrollableTab("Staff Accounts", accountPanel), workstationTab);
        areas.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        areas.setMinHeight(0);
        setMinHeight(0);
        VBox.setVgrow(areas, Priority.ALWAYS);
        areas.getSelectionModel().selectedItemProperty().addListener((observable, old, selected) -> {
            if (selected != workstationTab) clearWorkstationToken();
        });
        status.setWrapText(true);
        getChildren().addAll(heading, refresh, status, areas);
        workstationLabel.setPromptText("Workstation label");
        issueWorkstation.setOnAction(event -> {
            clearWorkstationToken();
            String label = workstationLabel.getText();
            run(() -> api.issueWorkstation(label), result -> {
                if (areas.getSelectionModel().getSelectedItem() == workstationTab && getScene() != null) {
                    workstationToken = result.get("bearerToken").getAsString();
                    copyWorkstation.setVisible(true);
                }
                workstationLabel.clear();
                load();
            });
        });
        copyWorkstation.managedProperty().bind(copyWorkstation.visibleProperty());
        clearWorkstationToken();
        copyWorkstation.setOnAction(event -> {
            if (workstationToken == null) return;
            var content = new ClipboardContent();
            content.putString(workstationToken);
            if (Clipboard.getSystemClipboard().setContent(content)) {
                clearWorkstationToken();
                status.setText("Credential copied. Save it to the assigned workstation's protected credential file and clear the clipboard.");
            }
        });
        load();
    }

    private static Tab scrollableTab(String title, VBox content) {
        var scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setAccessibleText(title);
        return new Tab(title, scroll);
    }

    private static Label text(String value) {
        var label = new Label(value);
        label.setWrapText(true);
        return label;
    }

    private static String roleDescription(String role) {
        return switch (role) {
            case "CHEF" -> "Chef · Claims and prepares items at assigned stations and makes allergy-review decisions.";
            case "SUPERVISOR" -> "Supervisor · Manages order priority and can reassign preparation and Assistance.";
            case "WAITER" -> "Waiter · Handles assigned Assistance and confirms service or pickup while on duty.";
            case "MANAGER" -> "Manager · Administers the restaurant, manages access and confirms collected cash.";
            case null, default -> "";
        };
    }

    private void create() {
        if (username.getText().isBlank() || password.getText().length() < 12) {
            status.setText("Enter a username and a staff password of at least 12 characters.");
            (username.getText().isBlank() ? username : password).requestFocus();
            return;
        }
        var body = new JsonObject();
        body.addProperty("username", username.getText());
        body.addProperty("role", role.getValue());
        body.addProperty("password", password.getText());
        password.clear();
        run(() -> api.saveStaff(null, body), result -> {
            username.clear();
            load();
        });
    }

    private void load() {
        run(this::readStaff, this::showStaff);
    }

    private StaffData readStaff() throws java.io.IOException, InterruptedException {
        return new StaffData(api.staff(), api.workstations());
    }

    private void poll() {
        if (!working) updates.read(this::readStaff, data -> {
            if (ManagerRefresh.modalOpen(this) || ManagerRefresh.hasFocus(accountList)
                    || ManagerRefresh.hasFocus(archivedList) || ManagerRefresh.hasFocus(workstationRows)) {
                if (!data.equals(displayed)) status.setText("Staff data changed. Review it with Refresh staff.");
            } else {
                showStaff(data);
            }
        }, status::setText);
    }

    private void showStaff(StaffData data) {
        if (displayed == null || !displayed.accounts().equals(data.accounts())) {
            accountList.getChildren().clear();
            archivedList.getChildren().clear();
            data.accounts().forEach(value -> {
                var account = value.getAsJsonObject();
                var destination = "ARCHIVED".equals(account.get("state").getAsString()) ? archivedList : accountList;
                destination.getChildren().add(row(account));
            });
            if (accountList.getChildren().isEmpty()) accountList.getChildren().add(new Label("No current staff accounts."));
            if (archivedList.getChildren().isEmpty()) archivedList.getChildren().add(new Label("No archived staff accounts."));
        }
        if (displayed == null || !displayed.devices().equals(data.devices())) {
            workstationRows.getChildren().setAll(data.devices().asList().stream()
                    .map(value -> workstationRow(value.getAsJsonObject())).toList());
            if (data.devices().isEmpty()) workstationRows.getChildren().add(new Label("No shared workstations have been provisioned."));
        }
        if (!data.equals(displayed)) status.setText("");
        displayed = data;
    }

    private VBox workstationRow(JsonObject workstation) {
        boolean revoked = workstation.has("revokedAt") && !workstation.get("revokedAt").isJsonNull();
        var expiry = OffsetDateTime.parse(workstation.get("expiresAt").getAsString());
        String state = revoked ? "Revoked" : expiry.isAfter(OffsetDateTime.now()) ? "Active" : "Expired";
        String name = workstation.get("label").getAsString();
        var revoke = new Button("Revoke credential");
        revoke.setAccessibleText("Revoke credential for " + name);
        revoke.setDisable(revoked);
        revoke.setOnAction(event -> {
            var confirmation = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.CONFIRMATION,
                    "Revoke the credential for " + name + "? The device will lose shared Kitchen access.");
            confirmation.initOwner(getScene().getWindow());
            StaffDialogs.theme(confirmation);
            StaffDialogs.destructive(confirmation, javafx.scene.control.ButtonType.OK);
            if (confirmation.showAndWait().orElse(null) != javafx.scene.control.ButtonType.OK) return;
            clearWorkstationToken();
            run(() -> {
                api.revokeWorkstation(workstation.get("id").getAsString());
                return null;
            }, result -> load());
        });
        var row = new VBox(5, text(name), text("Credential " + state), text("Expiry " + CREDENTIAL_TIME.format(expiry)));
        if (revoked) row.getChildren().add(text("Revoked " + CREDENTIAL_TIME.format(
                OffsetDateTime.parse(workstation.get("revokedAt").getAsString()))));
        row.getChildren().add(revoke);
        row.getStyleClass().add("staff-panel");
        return row;
    }

    private void clearWorkstationToken() {
        workstationToken = null;
        copyWorkstation.setVisible(false);
    }

    private VBox row(JsonObject account) {
        String state = account.get("state").getAsString();
        String label = switch (state) {
            case "ACTIVE" -> account.get("needsPasswordSetup").getAsBoolean() ? "Active · Password setup required" : "Active";
            case "ARCHIVED" -> "Archived";
            default -> "Deactivated";
        };
        var controls = new FlowPane(8, 5);
        var card = new VBox(6, text(account.get("username").getAsString() + " · " + label),
                text(roleDescription(account.get("role").getAsString())), controls);
        card.getStyleClass().add("staff-panel");
        if ("ARCHIVED".equals(state)) {
            controls.getChildren().add(transition(account, "Restore", "DEACTIVATED",
                    "Restore the account to the current list? It will remain deactivated until a new password is set."));
            return card;
        }
        boolean active = "ACTIVE".equals(state);
        var passwordAction = new Button(active ? "Set staff password" : "Activate with new password");
        passwordAction.setOnAction(event -> setPassword(account, active));
        controls.getChildren().add(passwordAction);
        if (active) controls.getChildren().add(transition(account, "Deactivate", "DEACTIVATED",
                "Deactivate this account and revoke its access?"));
        controls.getChildren().add(transition(account, "Archive", "ARCHIVED",
                "Archive this account and revoke its access? Historical activity will be retained."));
        return card;
    }

    private Button transition(JsonObject account, String action, String state, String message) {
        var button = new Button(action);
        button.setOnAction(event -> {
            var confirmation = new Alert(Alert.AlertType.CONFIRMATION, message);
            confirmation.initOwner(getScene().getWindow());
            confirmation.setHeaderText(account.get("username").getAsString());
            StaffDialogs.theme(confirmation);
            if (!"ACTIVE".equals(state)) StaffDialogs.destructive(confirmation, ButtonType.OK);
            if (confirmation.showAndWait().orElse(null) == ButtonType.OK) save(account, state, null);
        });
        return button;
    }

    private void setPassword(JsonObject account, boolean active) {
        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(getScene().getWindow());
        dialog.setTitle(active ? "Set staff password" : "Activate staff account");
        var secret = new PasswordField();
        secret.setPromptText("New password (12 characters minimum)");
        dialog.getDialogPane().setContent(new VBox(6, text(roleDescription(account.get("role").getAsString())),
                text("This ends existing sessions and retires the previous bearer credential."), secret));
        var confirm = new ButtonType(active ? "Set password" : "Activate", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(confirm, ButtonType.CANCEL);
        dialog.getDialogPane().lookupButton(confirm).disableProperty().bind(secret.textProperty().length().lessThan(12));
        StaffDialogs.theme(dialog);
        if (dialog.showAndWait().orElse(null) == confirm) {
            save(account, "ACTIVE", secret.getText());
        }
        secret.clear();
    }

    private void save(JsonObject account, String state, String password) {
        var changes = new JsonObject();
        changes.addProperty("expectedVersion", account.get("version").getAsLong());
        changes.addProperty("state", state);
        if (password != null) changes.addProperty("password", password);
        run(() -> api.saveStaff(account.get("id").getAsString(), changes), result -> load());
    }

    private <T> void run(Callable<T> task, Consumer<T> done) {
        updates.cancel();
        working = true;
        create.setDisable(true);
        refresh.setDisable(true);
        accountList.setDisable(true);
        archivedList.setDisable(true);
        workstationRows.setDisable(true);
        issueWorkstation.setDisable(true);
        status.setText("Contacting the staff service…");
        AdminWorkspace.background(task, (result, error) -> {
            working = false;
            create.setDisable(false);
            refresh.setDisable(false);
            accountList.setDisable(false);
            archivedList.setDisable(false);
            workstationRows.setDisable(false);
            issueWorkstation.setDisable(false);
            if (error == null) {
                status.setText("");
                done.accept(result);
            } else if (error instanceof AdminApi.Rejected rejected && (rejected.status == 401 || rejected.status == 403)) {
                clearWorkstationToken();
                expired.run();
            } else {
                status.setText(error instanceof AdminApi.Rejected rejected && !rejected.detail.isBlank()
                        ? rejected.detail : error instanceof AdminApi.Rejected rejected && rejected.status == 409
                        ? "The change could not be saved. Refresh staff and check the account or restaurant setup."
                        : "The request failed. Check the fields or refresh staff before retrying.");
            }
        });
    }
}
