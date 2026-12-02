package com.roseroots.kitchen.app;

import com.roseroots.kitchen.components.StaffDialogs;

import com.roseroots.kitchen.model.StaffMember;
import com.roseroots.kitchen.screens.AssistanceView;
import com.roseroots.kitchen.screens.ConnectedAssistanceView;
import com.roseroots.kitchen.screens.ConnectedReviewsView;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import com.roseroots.kitchen.screens.HandoffView;
import com.roseroots.kitchen.screens.LiveBoard;
import com.roseroots.kitchen.screens.HistoryView;
import com.roseroots.kitchen.screens.ReviewsView;
import com.roseroots.kitchen.screens.OrderDetails;
import com.roseroots.kitchen.screens.PriorityQueueView;
import com.roseroots.kitchen.screens.StationsView;
import com.roseroots.kitchen.service.AssistanceService;
import com.roseroots.kitchen.service.KitchenService;
import com.roseroots.kitchen.service.KitchenReviewService;
import com.roseroots.kitchen.service.KitchenSync;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

final class KitchenShell extends BorderPane {
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("EEE, MMM d  •  h:mm a", Locale.ENGLISH);

    private final Label brandName = label("Rose & Roots", "brand-name");
    private final Label brandCaption = label("RESTAURANT", "brand-caption");
    private final javafx.scene.image.ImageView brandMark = new javafx.scene.image.ImageView(
            new javafx.scene.image.Image(KitchenShell.class.getResource("/admin/rose-mark.png").toExternalForm()));
    private final LiveBoard live;
    private final HandoffView handoff;
    private final OrderDetails details;
    private final PriorityQueueView priority;
    private final StationsView stations;
    private final AssistanceView assistance;
    private ToggleButton stationsDestination;
    private ToggleButton handoffDestination;
    private ToggleButton historyDestination;
    private Runnable managerSignIn;
    private ReadyAlerts readyAlerts;
    private Node currentStaffScreen;
    private final Button notificationSettings = new Button("Notification settings");
    private Timeline notificationPoll;
    private boolean readingCash;
    private final Label readyNotice = label("", "ready-note");
    private ConnectedAssistanceView connectedAssistance;
    private ConnectedReviewsView connectedReviews;
    private ToggleButton assistanceButton;
    private ToggleButton cashDestination;
    private ToggleButton liveDestination;
    private ToggleButton priorityDestination;
    private ToggleButton reviewsButtonForStaff;
    private final ReviewsView reviews;
    private final HistoryView history;
    private final KitchenSync sync;
    private final Runnable unsubscribeSync;
    private final Label connection = label("", "connection");
    private final Label staffHint = label("Sign in to use staff-only views and actions.", "connection");
    private Runnable backFromDetails;
    private final Label title = label("Kitchen Display Board", "title");
    private final Label wallClock = label("", "wall-clock");
    private final Timeline timer;
    private final FlowPane staffControls = new FlowPane(5, 3);
    private final Button refreshTickets = new Button("Refresh tickets");

    KitchenShell(KitchenService service, AssistanceService assistanceService, KitchenReviewService reviewService,
                 KitchenSync sync, List<StaffMember> staff, Consumer<String> selectProfile, Clock clock,
                 Runnable toggleFullScreen, Runnable openAdmin) {
        this.sync = sync;
        getStyleClass().add("board");
        VBox workspace = new VBox(10);
        details = new OrderDetails(service, clock, () -> backFromDetails.run());
        live = new LiveBoard(service, clock, ticketId ->
                openDetails(workspace, ticketId, "Live Orders", () -> showLive(workspace)));
        stations = new StationsView(service, clock, ticketId ->
                openDetails(workspace, ticketId, "Stations", () -> showStations(workspace)));
        assistance = new AssistanceView(assistanceService);
        reviews = new ReviewsView(reviewService);
        history = new HistoryView(service, sync, ticket -> openHistoricalDetails(workspace, ticket));
        handoff = new HandoffView(service);
        priority = new PriorityQueueView(service, staff, selectProfile, clock);
        workspace.getStyleClass().add("workspace");
        FlowPane header = new FlowPane(9, 3, title, wallClock);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("header");
        Label requestStatus = label("", "customer-note");
        requestStatus.setWrapText(true);
        requestStatus.managedProperty().bind(requestStatus.textProperty().isNotEmpty());
        requestStatus.visibleProperty().bind(requestStatus.managedProperty());
        VBox heading = new VBox(3, header, requestStatus);
        if (!service.local()) {
            refreshTickets.getStyleClass().add("filter");
            refreshTickets.setOnAction(event -> sync.refresh());
            staffControls.setAlignment(Pos.CENTER_LEFT);
            staffControls.getStyleClass().add("staff-tools");
            staffControls.getChildren().add(refreshTickets);
            heading.getChildren().add(1, staffControls);
        }
        readyNotice.visibleProperty().bind(readyNotice.textProperty().isNotEmpty());
        readyNotice.managedProperty().bind(readyNotice.visibleProperty());
        heading.getChildren().add(readyNotice);
        workspace.getChildren().addAll(heading, live);
        VBox.setVgrow(live, Priority.ALWAYS);
        setCenter(workspace);
        var navigation = new javafx.scene.control.ScrollPane(navigation(workspace, toggleFullScreen, openAdmin, service.local()));
        navigation.getStyleClass().addAll("sidebar-scroll", "rr-sidebar-scroll");
        navigation.setFitToHeight(true);
        navigation.setFitToWidth(true);
        navigation.setHbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.NEVER);
        setLeft(navigation);
        connection.setText(sync.status().label);
        unsubscribeSync = sync.onOrdersChanged(() -> {
            connection.setText(sync.status().label);
            requestStatus.setText(sync.message());
            refreshTickets.setDisable(sync.busy());
            live.redraw();
            Node visible = workspace.getChildren().get(1);
            if (visible == history) {
                history.refresh();
            } else if (visible == details) {
                details.refresh();
            } else if (visible == handoff) {
                handoff.refresh();
            } else if (visible == stations) {
                stations.refresh();
            } else if (visible == priority) {
                priority.tick();
            }
        });
        wallClock.setText(CLOCK.format(LocalDateTime.now(clock)));
        timer = new Timeline(new KeyFrame(Duration.seconds(1), event -> {
            wallClock.setText(CLOCK.format(LocalDateTime.now(clock)));
            connection.setText(sync.status().label);
            Node visible = workspace.getChildren().get(1);
            if (visible == details) {
                details.tick();
            } else if (visible == priority) {
                priority.tick();
            } else if (visible == stations) {
                stations.refresh();
            } else if (visible == assistance) {
                assistance.refresh();
            } else if (visible == history) {
                history.refreshConnection();
            }
        }));
        timer.setCycleCount(Timeline.INDEFINITE);
        timer.play();
    }

    void bindBranding(com.roseroots.admin.StaffBranding branding) {
        branding.bind(brandName, brandCaption, brandMark);
    }

    private VBox navigation(VBox workspace, Runnable toggleFullScreen, Runnable openAdmin, boolean local) {
        brandName.setWrapText(true);
        brandMark.setFitWidth(90);
        brandMark.setFitHeight(38);
        brandMark.setPreserveRatio(true);
        VBox brand = new VBox(2, brandMark, brandName, brandCaption);
        brand.getStyleClass().add("brand");
        brand.setAlignment(Pos.CENTER);
        ToggleGroup group = new ToggleGroup();
        ToggleButton liveButton = destination("Live Orders", group, () -> showLive(workspace));
        liveButton.setSelected(true);
        liveDestination = liveButton;
        managerSignIn = () -> {
            openAdmin.run();
        };
        ToggleButton priorityButton = destination("Priority Queue", group, () -> {
            priority.tick();
            show(workspace, priority, "Priority Management");
        });
        priorityDestination = priorityButton;
        ToggleButton stationsButton = destination("Stations", group, () -> showStations(workspace));
        assistanceButton = destination("Assistance", group, () -> {
            if (local) {
                assistance.refresh();
                show(workspace, assistance, "Assistance Requests");
            } else if (connectedAssistance != null) {
                show(workspace, connectedAssistance, "Assistance Requests");
            } else {
                show(workspace, label("Customer assistance is unavailable from the connected server.", "empty"),
                        "Assistance Requests");
            }
        });
        ToggleButton handoffButton = destination("Handoff", group, () -> {
            handoff.refresh();
            show(workspace, handoff, local ? "Service & Pickup Handoff" : "Waiter Live Orders");
        });
        ToggleButton reviewsButton = destination("Reviews", group, () -> {
            if (local) {
                reviews.refresh();
                show(workspace, reviews, "Kitchen Feedback & Reviews");
            } else if (connectedReviews != null) {
                connectedReviews.refresh();
                show(workspace, connectedReviews, "Kitchen Feedback & Reviews");
            } else {
                show(workspace, label("Customer reviews are unavailable from the connected server.", "empty"),
                        "Kitchen Feedback & Reviews");
            }
        });
        ToggleButton historyButton = destination("History & Sync", group, () -> {
            history.refresh();
            history.loadHistory();
            show(workspace, history, "History & Sync");
        });
        cashDestination = destination("Cash payments", group, () -> {
            if (sync instanceof SpringBootKitchenService remote && remote.signedInStaff() != null) {
                show(workspace, new com.roseroots.kitchen.screens.StaffCashWorkspace(remote, list -> observeCash(remote, list, true)), "Cash payments");
            }
        });
        visible(cashDestination, false);
        stationsDestination = stationsButton;
        handoffDestination = handoffButton;
        historyDestination = historyButton;
        reviewsButtonForStaff = reviewsButton;
        Region spring = new Region();
        VBox.setVgrow(spring, Priority.ALWAYS);
        connection.setWrapText(true);
        staffHint.setWrapText(true);
        Button fullScreen = new Button("Toggle full screen");
        fullScreen.getStyleClass().add("rr-sidebar-item");
        fullScreen.setMaxWidth(Double.MAX_VALUE);
        fullScreen.setOnAction(event -> toggleFullScreen.run());
        Button admin = new Button("Manager sign-in");
        admin.getStyleClass().add("rr-sidebar-item");
        admin.setMaxWidth(Double.MAX_VALUE);
        admin.setOnAction(event -> openAdmin.run());
        notificationSettings.getStyleClass().add("rr-sidebar-item");
        notificationSettings.setMaxWidth(Double.MAX_VALUE);
        notificationSettings.setVisible(false);
        notificationSettings.managedProperty().bind(notificationSettings.visibleProperty());
        VBox menu = new VBox(5, brand, liveButton, priorityButton, stationsButton,
                assistanceButton, cashDestination, reviewsButton, handoffButton, historyButton,
                spring, connection, staffHint, notificationSettings, fullScreen);
        if (local) menu.getChildren().add(admin);
        staffHint.setVisible(false);
        staffHint.managedProperty().bind(staffHint.visibleProperty());
        menu.getStyleClass().addAll("sidebar", "rr-sidebar");
        menu.setMinWidth(145);
        menu.setPrefWidth(174);
        return menu;
    }

    private void openDetails(VBox workspace, long ticketId, String origin, Runnable back) {
        backFromDetails = back;
        details.open(ticketId, origin);
        show(workspace, details, "Kitchen Order Details");
    }

    private void openHistoricalDetails(VBox workspace, com.roseroots.kitchen.model.Ticket ticket) {
        backFromDetails = () -> show(workspace, history, "History & Sync");
        details.openHistorical(ticket);
        show(workspace, details, "Kitchen Order Details");
    }

    private void showStations(VBox workspace) {
        stations.refresh();
        show(workspace, stations, "Kitchen Station Queues");
        if (sync instanceof SpringBootKitchenService remote) {
            var actor = remote.signedInStaff();
            if (actor != null && "SUPERVISOR".equals(actor.role())) {
                stations.showChefCoverage("Checking Chef availability...");
                remote.chefCoverage().whenComplete((response, failure) -> javafx.application.Platform.runLater(() -> {
                    if (actor != remote.signedInStaff()) return;
                    if (failure != null) {
                        stations.showChefCoverage("Chef availability could not be loaded.");
                        return;
                    }
                    var lines = new java.util.ArrayList<String>();
                    response.getAsJsonArray("coverage").forEach(value -> {
                        var row = value.getAsJsonObject();
                        lines.add(row.get("chef").getAsString() + " | "
                                + (row.get("onDuty").getAsBoolean() ? "On Duty" : "Off Duty") + " | "
                                + (row.get("station").isJsonNull() ? "Unassigned" : row.get("station").getAsString()));
                    });
                    stations.showChefCoverage(lines.isEmpty() ? "No active Chefs" : String.join("  /  ", lines));
                }));
            }
        }
    }

    private void showLive(VBox workspace) {
        live.redraw();
        show(workspace, live, readyAlerts == null ? "Kitchen Display Board" : liveTitle());
    }

    private void show(VBox workspace, Node screen, String heading) {
        if (workspace.getChildren().get(1) != screen) {
            workspace.getChildren().set(1, screen);
        }
        VBox.setVgrow(screen, Priority.ALWAYS);
        title.setText(heading);
        currentStaffScreen = screen;
        if (readyAlerts != null && sync.status() == KitchenSync.Status.CONNECTED) {
            var role = sync instanceof SpringBootKitchenService remote ? remote.signedInStaff() : null;
            if (role != null && "CHEF".equals(role.role()) && viewing(live))
                readyAlerts.viewed(ReadyAlerts.Section.CHEF_ORDERS);
            if (role != null && "WAITER".equals(role.role()) && viewing(handoff))
                readyAlerts.viewed(ReadyAlerts.Section.WAITER_ORDERS);
        }
    }

    private static ToggleButton destination(String text, ToggleGroup group, Runnable action) {
        ToggleButton button = new ToggleButton(text);
        button.getStyleClass().add("rr-sidebar-item");
        button.setMaxWidth(Double.MAX_VALUE);
        button.setToggleGroup(group);
        button.setOnAction(event -> {
            button.setSelected(true);
            action.run();
        });
        return button;
    }

    void stop() {
        if (notificationPoll != null) notificationPoll.stop();
        if (readyAlerts != null) readyAlerts.close();
        unsubscribeSync.run();
        if (connectedAssistance != null) connectedAssistance.stop();
        if (connectedReviews != null) connectedReviews.stop();
        sync.stop();
        live.stop();
        timer.stop();
    }

    void connectStaffWorkspaces(SpringBootKitchenService service) {
        var signIn = new Button("Staff sign-in");
        var lock = new Button("Lock / switch staff");
        signIn.getStyleClass().add("staff-navigation-button");
        lock.getStyleClass().add("staff-navigation-button");
        var duty = new StaffDutyControls(service);
        var signedIn = label("", "staff-identity");
        readyAlerts = new ReadyAlerts(service.notificationProfile(), this::staffBadge);
        notificationSettings.setOnAction(event -> readyAlerts.settings(getScene().getWindow()));
        staffControls.getChildren().setAll(refreshTickets, signIn, signedIn, duty, lock);
        var previous = new SpringBootKitchenService.StaffSession[1];
        boolean[] initialized = {false};
        Runnable showStaff = () -> {
            var staff = service.signedInStaff();
            staffHint.setVisible(staff == null && service.workstation());
            duty.reflect(staff);
            signIn.setVisible(staff == null);
            signIn.setManaged(staff == null);
            lock.setVisible(staff != null);
            lock.setManaged(staff != null);
            signedIn.setVisible(staff != null);
            signedIn.setManaged(staff != null);
            notificationSettings.setVisible(staff != null);
            if (staff != null) signedIn.setText(staff.username() + " | " + staff.role());
            if (previous[0] == staff && initialized[0]) {
                if (service.status() == KitchenSync.Status.CONNECTED) {
                    readyAlerts.observe(service.activeTickets(), service.boardAsOf(), (staff == null || !"CHEF".equals(staff.role()))
                                    && (staff == null || !"WAITER".equals(staff.role()) || service.waiterOnDuty())
                                    && getScene() != null
                                    && !com.roseroots.admin.AdminWorkspace.isOpenFor(getScene().getWindow()),
                            staff != null && "WAITER".equals(staff.role()), readyNotice, viewing(handoff));
                    if (staff != null && "WAITER".equals(staff.role()) && viewing(handoff))
                        readyAlerts.viewed(ReadyAlerts.Section.WAITER_ORDERS);
                    if (staff != null && "CHEF".equals(staff.role())) {
                        readyAlerts.chefWork(service.activeTickets(), service.boardAsOf(), staffWindowVisible(),
                                item -> item.actionable() && service.qualifiedForPreparation(item)
                                        && (item.server().chefId() == null || staff.id().equals(item.server().chefId()))
                                        && (item.server().quantityProgress() == null || item.server().quantityProgress().available() > 0),
                                viewing(live));
                        if (viewing(live)) readyAlerts.viewed(ReadyAlerts.Section.CHEF_ORDERS);
                    }
                }
                return;
            }
            readyAlerts.switchWorkspace();
            readyNotice.setText("");
            cashDestination.setText("Cash payments");
            assistanceButton.setText("Assistance");
            history.clearWorkspace();
            stations.showChefCoverage("");
            if (connectedAssistance != null) connectedAssistance.clearWorkspace();
            if (connectedReviews != null) connectedReviews.clearWorkspace();
            initialized[0] = true;
            previous[0] = staff;
            String role = staff == null ? "" : staff.role();
            boolean shared = staff == null;
            boolean chef = role.equals("CHEF");
            boolean waiter = role.equals("WAITER");
            boolean supervisor = role.equals("SUPERVISOR");
            live.sharedOverview(shared);
            liveDestination.setText(shared ? "Operations Dashboard" : supervisor ? "Kitchen Overview" : "Live Orders");
            handoffDestination.setText("Waiter Live Orders");
            stationsDestination.setText(supervisor ? "Station Workload" : "Stations");
            visible(liveDestination, !waiter);
            visible(stationsDestination, chef || supervisor);
            visible(handoffDestination, waiter);
            visible(assistanceButton, shared || waiter || supervisor);
            visible(cashDestination, waiter || supervisor);
            visible(priorityDestination, supervisor);
            visible(reviewsButtonForStaff, supervisor);
            visible(historyDestination, waiter || supervisor);
            if (waiter) handoffDestination.fire(); else liveDestination.fire();
        };
        showStaff.run();
        service.onOrdersChanged(showStaff);
        lock.setOnAction(event -> service.lockStaff());
        signIn.setOnAction(event -> showStaffSignIn(service));
        connectedAssistance = new ConnectedAssistanceView(service, requests -> {
            var actor = service.signedInStaff();
            if (actor == null) return;
            boolean supervisor = "SUPERVISOR".equals(actor.role());
            if (supervisor || "WAITER".equals(actor.role())) {
                boolean open = viewing(connectedAssistance);
                readyAlerts.assistance(requests, supervisor, service.waiterOnDuty(), actor.id(), open, staffWindowVisible());
                if (open) readyAlerts.viewed(ReadyAlerts.Section.ASSISTANCE);
            }
        });
        notificationPoll = new Timeline(new KeyFrame(Duration.seconds(5), event -> readNotificationCash(service)));
        notificationPoll.setCycleCount(Timeline.INDEFINITE);
        notificationPoll.play();
        connectedReviews = new ConnectedReviewsView(service);
    }

    private void readNotificationCash(SpringBootKitchenService service) {
        var actor = service.signedInStaff();
        if (readingCash || actor == null || cashDestination.isSelected()
                || !("SUPERVISOR".equals(actor.role()) || "WAITER".equals(actor.role()))) return;
        readingCash = true;
        service.cashRequests().whenComplete((list, failure) -> Platform.runLater(() -> {
            readingCash = false;
            if (failure == null && actor == service.signedInStaff()) observeCash(service, list, false);
        }));
    }

    private void observeCash(SpringBootKitchenService service, com.google.gson.JsonArray list, boolean fromScreen) {
        var actor = service.signedInStaff();
        if (actor == null) return;
        boolean open = fromScreen && currentStaffScreen instanceof com.roseroots.kitchen.screens.StaffCashWorkspace
                && viewing(currentStaffScreen);
        readyAlerts.cash(list, staffWindowVisible() && ("SUPERVISOR".equals(actor.role()) || service.waiterOnDuty()), open);
        if (open) readyAlerts.viewed(ReadyAlerts.Section.CASH);
    }

    private boolean viewing(Node screen) {
        return currentStaffScreen == screen && screen != null && screen.isVisible() && staffWindowVisible();
    }

    private boolean staffWindowVisible() {
        return getScene() != null && getScene().getWindow() != null && getScene().getWindow().isShowing()
                && !com.roseroots.admin.AdminWorkspace.isOpenFor(getScene().getWindow());
    }

    private String liveTitle() {
        var staff = sync instanceof SpringBootKitchenService remote ? remote.signedInStaff() : null;
        return staff == null ? "Operations Dashboard"
                : "SUPERVISOR".equals(staff.role()) ? "Kitchen Overview" : "Live Orders";
    }

    private void staffBadge(ReadyAlerts.Section section, int count) {
        ToggleButton item = switch (section) {
            case CHEF_ORDERS -> liveDestination;
            case WAITER_ORDERS -> handoffDestination;
            case ASSISTANCE -> assistanceButton;
            case CASH -> cashDestination;
        };
        String label = switch (section) {
            case CHEF_ORDERS -> liveTitle();
            case WAITER_ORDERS -> "Waiter Live Orders";
            case ASSISTANCE -> "Assistance";
            case CASH -> "Cash payments";
        };
        item.setText(count > 0 ? label + "  (" + count + ")" : label);
        item.setAccessibleText(count > 0 ? label + ", " + count + " unread" : label);
    }

    private static void visible(Node node, boolean visible) {
        node.setVisible(visible);
        node.setManaged(visible);
    }

    private void showStaffSignIn(SpringBootKitchenService service) {
        var dialog = new javafx.scene.control.Dialog<javafx.scene.control.ButtonType>();
        dialog.initOwner(getScene().getWindow());
        dialog.setTitle("Kitchen staff sign-in");
        dialog.setHeaderText("Sign in to your staff account");
        var username = new javafx.scene.control.TextField();
        username.setPromptText("Staff username");
        var usernameLabel = label("Username", "staff-field");
        usernameLabel.setLabelFor(username);
        var password = new javafx.scene.control.PasswordField();
        password.setPromptText("Staff password");
        var revealed = new javafx.scene.control.TextField();
        revealed.textProperty().bindBidirectional(password.textProperty());
        var show = new javafx.scene.control.CheckBox("Show password");
        var passwordLabel = label("Password", "staff-field");
        passwordLabel.setLabelFor(password);
        show.selectedProperty().addListener((observable, old, selected) -> {
            passwordLabel.setLabelFor(selected ? revealed : password);
            (selected ? revealed : password).requestFocus();
        });
        revealed.visibleProperty().bind(show.selectedProperty());
        revealed.managedProperty().bind(revealed.visibleProperty());
        password.visibleProperty().bind(show.selectedProperty().not());
        password.managedProperty().bind(password.visibleProperty());
        var error = label("", "staff-error");
        error.setWrapText(true);
        Button manager = new Button("Manager sign-in");
        manager.setOnAction(event -> {
            dialog.close();
            managerSignIn.run();
        });
        var form = new VBox(8, usernameLabel, username, passwordLabel, password, revealed, show, error, manager);
        form.setPrefWidth(340);
        dialog.getDialogPane().setContent(form);
        var submit = new javafx.scene.control.ButtonType("Sign in", javafx.scene.control.ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(submit, javafx.scene.control.ButtonType.CANCEL);
        StaffDialogs.theme(dialog);
        var button = dialog.getDialogPane().lookupButton(submit);
        dialog.setOnShown(event -> username.requestFocus());
        dialog.setOnHidden(event -> password.clear());
        button.addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            event.consume();
            if (username.getText().isBlank() || password.getText().isEmpty()) {
                error.setText("Enter your username and password.");
                (username.getText().isBlank() ? username : passwordLabel.getLabelFor()).requestFocus();
                return;
            }
            form.setDisable(true);
            button.setDisable(true);
            dialog.getDialogPane().lookupButton(javafx.scene.control.ButtonType.CANCEL).setDisable(true);
            dialog.setOnCloseRequest(close -> close.consume());
            error.setText("");
            service.signIn(username.getText().strip(), password.getText()).whenComplete((session, failure) ->
                    javafx.application.Platform.runLater(() -> {
                        dialog.setOnCloseRequest(null);
                        dialog.getDialogPane().lookupButton(javafx.scene.control.ButtonType.CANCEL).setDisable(false);
                        if (failure == null) {
                            dialog.close();
                        } else {
                            form.setDisable(false);
                            button.setDisable(false);
                            password.clear();
                            error.setText("Sign-in failed. Check your credentials and connection, then try again.");
                            passwordLabel.getLabelFor().requestFocus();
                        }
                    }));
        });
        dialog.show();
    }

    private static Label label(String text, String style) {
        Label label = new Label(text);
        label.getStyleClass().add(style);
        return label;
    }
}
