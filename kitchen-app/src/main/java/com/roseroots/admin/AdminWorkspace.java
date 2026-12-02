package com.roseroots.admin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Callable;
import java.util.function.BiConsumer;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.util.Duration;

public final class AdminWorkspace {
    private final Stage window = new Stage();
    private final BorderPane root = new BorderPane();
    private final VBox page = new VBox(18);
    private final Label status = label("", "muted");
    private final Button refresh = new Button("Refresh");
    private final Timeline polling = new Timeline(new KeyFrame(Duration.seconds(5), event -> poll()));
    private AdminApi session;
    private final StaffBranding branding;
    private AdminSection section;
    private boolean loading;
    private JsonObject overview;
    private java.util.List<Label> overviewMetrics;
    private TableView<JsonObject> overviewOrders;
    private VBox overviewUnavailable;
    private VBox overviewAlerts;
    private int overviewFailures;
    private long overviewRetryAt;
    private final java.util.Map<AdminSection, ToggleButton> destinationsBySection =
            new java.util.EnumMap<>(AdminSection.class);
    private long lastInteraction;

    public AdminWorkspace(Stage kitchen) {
        window.initOwner(kitchen);
        window.initModality(Modality.WINDOW_MODAL);
        window.getProperties().put(AdminWorkspace.class, true);
        branding = new StaffBranding(window, AdminApi.configuredAddress(
                System.getenv("ROSE_ADMIN_SERVER_URL"), System.getenv("ROSE_BACKEND_URL")), " | Admin Panel");
        window.getIcons().setAll(new javafx.scene.image.Image(java.util.Objects.requireNonNull(
                getClass().getResource("/admin/rose-mark.png")).toExternalForm()));
        window.setMinWidth(760);
        window.setMinHeight(420);
        Scene scene = new Scene(root, 1260, 780);
        scene.getStylesheets().add(getClass().getResource("/admin/admin.css").toExternalForm());
        scene.addEventFilter(KeyEvent.KEY_PRESSED, event -> recordInteraction());
        scene.addEventFilter(MouseEvent.MOUSE_PRESSED, event -> recordInteraction());
        scene.addEventFilter(ScrollEvent.SCROLL, event -> recordInteraction());
        window.setScene(scene);
        polling.setCycleCount(Timeline.INDEFINITE);
        window.setOnCloseRequest(event -> {
            event.consume();
            close();
        });
        window.setOnHidden(event -> terminateSession());
        loginScreen("");
        window.show();
    }

    public static boolean isOpenFor(javafx.stage.Window owner) {
        return javafx.stage.Window.getWindows().stream().anyMatch(window -> window instanceof Stage stage
                && stage.getOwner() == owner && stage.isShowing() && stage.getProperties().containsKey(AdminWorkspace.class));
    }

    private void loginScreen(String message) {
        root.setLeft(null);
        root.setTop(null);
        TextField username = new TextField();
        username.setPromptText("Manager username");
        PasswordField password = new PasswordField();
        password.setPromptText("Password");
        Label usernameLabel = label("Username", "field-label");
        usernameLabel.setLabelFor(username);
        Label passwordLabel = label("Password", "field-label");
        passwordLabel.setLabelFor(password);
        Label feedback = label(message, "feedback");
        Button signIn = new Button("Sign in");
        signIn.setDefaultButton(true);
        Button back = new Button("Back to Kitchen");
        back.getStyleClass().add("secondary");
        back.setOnAction(event -> close());
        var mark = brandMark(38);
        var restaurant = label("", "login-brand");
        branding.bind(restaurant, null, mark);
        HBox identity = new HBox(10, mark, restaurant);
        identity.setAlignment(Pos.CENTER_LEFT);
        VBox box = new VBox(12, identity, label("Manager sign-in", "heading"),
                label("Sign in with your manager account.", "muted"), usernameLabel, username,
                passwordLabel, password, new HBox(10, signIn, back), feedback);
        box.getStyleClass().add("login-card");
        box.setMaxWidth(430);
        box.setMaxHeight(Region.USE_PREF_SIZE);
        feedback.setWrapText(true);
        signIn.setOnAction(event -> {
            String name = username.getText().trim();
            String secret = password.getText();
            if (name.isEmpty() || secret.isEmpty()) {
                feedback.setText("Enter your username and password.");
                return;
            }
            AdminApi attempt;
            try {
                attempt = new AdminApi(AdminApi.configuredAddress(
                        System.getenv("ROSE_ADMIN_SERVER_URL"), System.getenv("ROSE_BACKEND_URL")));
            } catch (IllegalArgumentException error) {
                feedback.setText("The Admin server address is invalid. Use HTTPS for a remote server.");
                return;
            }
            password.clear();
            box.setDisable(true);
            feedback.setText("Signing in…");
            background(() -> {
                attempt.login(name, secret);
                return attempt;
            }, (authenticated, failure) -> {
                if (!window.isShowing()) {
                    if (authenticated != null) {
                        release(authenticated);
                    }
                    return;
                }
                if (failure != null) {
                    box.setDisable(false);
                    feedback.setText(loginFailure(failure));
                    password.requestFocus();
                    return;
                }
                session = authenticated;
                recordInteraction();
                openWorkspace(name);
            });
        });
        root.setCenter(new StackPane(box));
        Platform.runLater(username::requestFocus);
    }

    private void openWorkspace(String username) {
        Button signOut = new Button("Sign out");
        signOut.setOnAction(event -> signOut());
        var controls = new javafx.scene.layout.FlowPane(6, 3, label(username + " | Manager", "muted"), signOut);
        controls.setAlignment(Pos.CENTER_RIGHT);
        controls.setMinWidth(0);
        HBox header = new HBox(8, label("Admin Panel", "header-title"), spacer(), controls);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("admin-header");
        root.setTop(header);

        var mark = brandMark(44);
        var restaurant = label("", "brand");
        restaurant.setWrapText(true);
        var descriptor = label("", "brand-caption");
        branding.bind(restaurant, descriptor, mark);
        VBox identity = new VBox(5, mark, restaurant, descriptor);
        identity.setAlignment(Pos.CENTER);
        VBox sidebar = new VBox(5, identity);
        sidebar.getStyleClass().addAll("admin-sidebar", "rr-sidebar");
        ToggleGroup destinations = new ToggleGroup();
        destinationsBySection.clear();
        for (AdminSection destination : AdminSection.navigation()) {
            ToggleButton button = new ToggleButton(destination.label);
            button.getStyleClass().add("rr-sidebar-item");
            button.setMaxWidth(Double.MAX_VALUE);
            button.setToggleGroup(destinations);
            button.setSelected(destination == AdminSection.DASHBOARD);
            button.setOnAction(event -> {
                button.setSelected(true);
                navigate(destination);
            });
            sidebar.getChildren().add(button);
            destinationsBySection.put(destination, button);
        }
        ScrollPane navigation = scroll(sidebar);
        navigation.getStyleClass().add("rr-sidebar-scroll");
        navigation.setPrefWidth(220);
        root.setLeft(navigation);
        page.getStyleClass().add("admin-page");
        ScrollPane workspaceScroll = scroll(page);
        workspaceScroll.getStyleClass().add("admin-workspace-scroll");
        root.setCenter(workspaceScroll);
        refresh.setOnAction(event -> load(true));
        navigate(AdminSection.DASHBOARD);
        polling.play();
    }

    private void navigate(AdminSection destination) {
        navigate(destination, null);
    }

    private void navigate(AdminSection destination, JsonObject dish) {
        section = destination;
        destinationsBySection.get(destination == AdminSection.DISH ? AdminSection.MENU : destination).setSelected(true);
        boolean catalog = destination == AdminSection.MENU || destination == AdminSection.CATEGORIES
                || destination == AdminSection.DISH || destination == AdminSection.PRICES;
        if (root.getCenter() instanceof ScrollPane scroll) {
            scroll.setFitToHeight(destination == AdminSection.DISH || (!catalog
                    && destination != AdminSection.ORDERS && destination != AdminSection.REVIEWS
                    && destination != AdminSection.BRANDING));
            scroll.setVvalue(0);
        }
        if (destination == AdminSection.DASHBOARD) {
            overview = null;
            overviewMetrics = null;
            render(null, "Loading restaurant overview…", true);
            load(true);
        } else if (catalog) {
            AdminApi active = session;
            var workspace = new CatalogWorkspace(active, destination, dish,
                    item -> navigate(AdminSection.DISH, item), () -> navigate(AdminSection.MENU),
                    () -> expired(active));
            if (destination == AdminSection.DISH) {
                VBox.setVgrow(workspace, javafx.scene.layout.Priority.ALWAYS);
                workspace.setMinHeight(0);
            }
            page.getChildren().setAll(workspace);
        } else if (destination == AdminSection.ORDERS) {
            AdminApi active = session;
            var history = new OperationsWorkspace(active, () -> expired(active),
                    () -> ((ScrollPane) root.getCenter()).setVvalue(0));
            var operations = new javafx.scene.control.TabPane(new javafx.scene.control.Tab("Orders and history", history),
                    new javafx.scene.control.Tab("Cash collection & review", new CashPaymentsWorkspace(active, () -> expired(active))));
            operations.getStyleClass().add("operations-tabs");
            operations.setTabClosingPolicy(javafx.scene.control.TabPane.TabClosingPolicy.UNAVAILABLE);
            page.getChildren().setAll(operations);
        } else if (destination == AdminSection.REVIEWS) {
            AdminApi active = session;
            page.getChildren().setAll(new ReviewsWorkspace(active, () -> expired(active),
                    () -> ((ScrollPane) root.getCenter()).setVvalue(0)));
        } else if (destination == AdminSection.STAFF) {
            AdminApi active = session;
            var staff = new StaffWorkspace(active, () -> expired(active));
            VBox.setVgrow(staff, javafx.scene.layout.Priority.ALWAYS);
            page.getChildren().setAll(staff);
        } else if (destination == AdminSection.KITCHEN) {
            AdminApi active = session;
            var configuration = new KitchenConfigurationWorkspace(active, () -> expired(active));
            VBox.setVgrow(configuration, javafx.scene.layout.Priority.ALWAYS);
            page.getChildren().setAll(configuration);
        } else if (destination == AdminSection.TABLES) {
            AdminApi active = session;
            page.getChildren().setAll(new VisitsWorkspace(active, () -> expired(active)));
        } else if (destination == AdminSection.TRANSLATIONS) {
            AdminApi active = session;
            page.getChildren().setAll(new TranslationsWorkspace(active, () -> expired(active)));
        } else if (destination == AdminSection.BRANDING) {
            AdminApi active = session;
            page.getChildren().setAll(new BrandingWorkspace(active, () -> expired(active)));
        } else {
            page.getChildren().setAll(label(destination.heading, "heading"),
                    panel("Planned section", label("This section will be available in a later phase.", "muted")));
        }
    }

    private void load(boolean foreground) {
        if (section != AdminSection.DASHBOARD || session == null || loading
                || !foreground && System.nanoTime() < overviewRetryAt) {
            return;
        }
        AdminApi active = session;
        loading = true;
        if (foreground) {
            refresh.setDisable(true);
            status.setText("Loading restaurant overview…");
        }
        background(active::dashboard, (data, failure) -> {
            if (session != active) {
                return;
            }
            loading = false;
            refresh.setDisable(false);
            if (failure instanceof AdminApi.Rejected rejected && (rejected.status == 401 || rejected.status == 403)) {
                expired(active);
                return;
            }
            if (section != AdminSection.DASHBOARD) {
                return;
            }
            if (failure != null) {
                boolean disconnected = failure instanceof IOException && !(failure instanceof AdminApi.Rejected);
                overviewFailures = Math.min(overviewFailures + 1, 4);
                overviewRetryAt = System.nanoTime() + java.time.Duration.ofSeconds(5L << overviewFailures).toNanos();
                String explanation = disconnected ? "Disconnected — showing the last loaded overview."
                        : "Could not refresh the overview. Retrying automatically.";
                if (overview == null) render(null, explanation, false);
                else status.setText(explanation);
                return;
            }
            overviewFailures = 0;
            overviewRetryAt = 0;
            String connection = hasData(data) ? "Connected" : "Connected — operational data sources unavailable.";
            if (overviewMetrics == null) {
                render(data, connection, false);
            } else if (!data.equals(overview)) {
                updateOverview(data);
            }
            status.setText(connection);
            overview = data;
        });
    }

    private void expired(AdminApi active) {
        if (session == active) {
            clearSession();
            release(active);
            loginScreen("Your manager session ended. Sign in again.");
        }
    }

    private void recordInteraction() {
        lastInteraction = System.nanoTime();
    }

    private void poll() {
        if (System.nanoTime() - lastInteraction >= java.time.Duration.ofMinutes(15).toNanos()) {
            signOut();
        } else {
            load(false);
        }
    }

    private void render(JsonObject data, String message, boolean initialLoad) {
        status.setText(message);
        HBox heading = new HBox(12, label("Restaurant Overview", "heading"), spacer(), refresh);
        heading.setAlignment(Pos.CENTER_LEFT);
        if (initialLoad) {
            ProgressIndicator progress = new ProgressIndicator();
            progress.setMaxSize(28, 28);
            page.getChildren().setAll(heading, status, progress);
            return;
        }
        var cardViews = java.util.List.of(
                metric("Today’s Orders", value(data, "ordersToday")),
                metric("Active Dining Sessions", value(data, "activeDiningSessions")),
                metric("Today’s Sales", value(data, "salesToday")),
                metric("Average Review Rating", value(data, "averageRating")));
        FlowPane cards = new FlowPane(12, 12);
        cards.getChildren().setAll(cardViews);
        overviewMetrics = cardViews.stream().map(card -> (Label) card.getChildren().getLast()).toList();

        overviewOrders = recentOrders(list(data, "recentOrders"));
        VBox orders = panel("Recent Orders (Today)", overviewOrders);
        overviewUnavailable = listContent(list(data, "soldOutItems"), "No sold-out items.");
        overviewAlerts = listContent(list(data, "serviceAlerts"), "No active service alerts.");
        VBox secondary = new VBox(14,
                panel("Sold-Out Items", overviewUnavailable),
                panel("Service Alerts", overviewAlerts));
        GridPane operations = new GridPane();
        operations.setHgap(14);
        operations.setVgap(14);
        operations.add(orders, 0, 0);
        operations.add(secondary, 0, 1);
        GridPane.setHgrow(orders, Priority.ALWAYS);
        GridPane.setValignment(orders, javafx.geometry.VPos.TOP);
        operations.widthProperty().addListener((observable, before, after) -> {
            double width = after.doubleValue();
            boolean wide = width >= 820;
            GridPane.setConstraints(secondary, wide ? 1 : 0, wide ? 0 : 1);
            secondary.setPrefWidth(wide ? width * 0.31 : width);
        });
        page.getChildren().setAll(heading, status, cards, operations);
    }

    private void updateOverview(JsonObject data) {
        var keys = java.util.List.of("ordersToday", "activeDiningSessions", "salesToday", "averageRating");
        for (int index = 0; index < keys.size(); index++) {
            overviewMetrics.get(index).setText(value(data, keys.get(index)));
        }
        var recent = list(data, "recentOrders");
        if (!java.util.Objects.equals(recent, list(overview, "recentOrders"))) {
            fillRecentOrders(overviewOrders, recent);
        }
        var soldOut = list(data, "soldOutItems");
        if (!java.util.Objects.equals(soldOut, list(overview, "soldOutItems"))) {
            fillList(overviewUnavailable, soldOut, "No sold-out items.");
        }
        var alerts = list(data, "serviceAlerts");
        if (!java.util.Objects.equals(alerts, list(overview, "serviceAlerts"))) {
            fillList(overviewAlerts, alerts, "No active service alerts.");
        }
    }

    private static TableView<JsonObject> recentOrders(JsonArray orders) {
        TableView<JsonObject> table = new TableView<>();
        table.setColumnResizePolicy(TableView.UNCONSTRAINED_RESIZE_POLICY);
        table.setMinWidth(0);
        table.getColumns().setAll(java.util.List.of(
                column("Time", "time", 80), column("Order #", "number", 90),
                column("Table / Type", "tableOrType", 115), column("Items", "items", 65),
                column("Amount", "amount", 150), column("Status", "status", 145)));
        fillRecentOrders(table, orders);
        return table;
    }

    private static void fillRecentOrders(TableView<JsonObject> table, JsonArray orders) {
        table.setPlaceholder(label(orders == null ? "Order data is unavailable." : "No orders today.", "muted"));
        var incoming = new java.util.ArrayList<JsonObject>();
        if (orders != null) {
            for (JsonElement item : orders) {
                if (item.isJsonObject()) {
                    incoming.add(item.getAsJsonObject());
                }
            }
        }
        ManagerRefresh.updateRows(table, incoming, row -> value(row, "number"));
        table.setPrefHeight(Math.clamp(52 + 42 * table.getItems().size(), 180, 330));
    }

    private static TableColumn<JsonObject, String> column(String heading, String key, double width) {
        TableColumn<JsonObject, String> column = new TableColumn<>(heading);
        column.setCellValueFactory(row -> new ReadOnlyStringWrapper("status".equals(key)
                ? OperationsPresentation.state(CatalogControls.text(row.getValue(), key)) : value(row.getValue(), key)));
        column.setPrefWidth(width);
        return column;
    }

    private static VBox listContent(JsonArray entries, String empty) {
        VBox content = new VBox(8);
        content.getStyleClass().add("panel-message");
        fillList(content, entries, empty);
        return content;
    }

    private static void fillList(VBox content, JsonArray entries, String empty) {
        content.getChildren().clear();
        if (entries == null || entries.isEmpty()) {
            content.getChildren().add(label(entries == null ? "Data unavailable." : empty, "muted"));
        } else {
            for (JsonElement entry : entries) {
                if (entry.isJsonPrimitive()) {
                    Label item = label(entry.getAsString(), "list-item");
                    item.setWrapText(true);
                    content.getChildren().add(item);
                }
            }
        }
    }

    private static VBox metric(String title, String value) {
        VBox card = new VBox(8, label(title, "field-label"), label(value, "metric-value"));
        card.getStyleClass().add("metric");
        card.setPrefWidth(208);
        return card;
    }

    private static VBox panel(String title, Node content) {
        Label header = label(title, "panel-title");
        header.setMaxWidth(Double.MAX_VALUE);
        VBox panel = new VBox(header, content);
        panel.getStyleClass().add("panel");
        return panel;
    }

    private static JsonArray list(JsonObject data, String key) {
        return data != null && data.has(key) && data.get(key).isJsonArray() ? data.getAsJsonArray(key) : null;
    }

    private static String value(JsonObject data, String key) {
        return data != null && data.has(key) && data.get(key).isJsonPrimitive()
                ? data.get(key).getAsString() : "Unavailable";
    }

    private static boolean hasData(JsonObject data) {
        return data.entrySet().stream().anyMatch(entry -> !entry.getValue().isJsonNull());
    }

    private void signOut() {
        AdminApi active = clearSession();
        root.setLeft(null);
        root.setTop(null);
        root.setCenter(new StackPane(label("Signing out…", "heading")));
        background(() -> {
            active.logout();
            return null;
        }, (ignored, failure) -> {
            if (window.isShowing()) {
                loginScreen(failure == null ? "Signed out."
                        : "Signed out on this device. The server could not confirm sign-out.");
            }
        });
    }

    private AdminApi clearSession() {
        polling.stop();
        AdminApi active = session;
        session = null;
        section = null;
        loading = false;
        overview = null;
        overviewFailures = 0;
        overviewRetryAt = 0;
        page.getChildren().clear();
        return active;
    }

    private void close() {
        window.hide();
    }

    private void terminateSession() {
        AdminApi active = clearSession();
        if (active != null) {
            release(active);
        }
    }

    private static void release(AdminApi active) {
        background(() -> {
            active.logout();
            return null;
        }, (ignored, failure) -> {});
    }

    private static String loginFailure(Exception failure) {
        if (failure instanceof AdminApi.Rejected rejected) {
            return switch (rejected.status) {
                case 401 -> "The username or password was incorrect.";
                case 403 -> "Manager access was denied.";
                default -> "The server could not sign you in. Try again.";
            };
        }
        return "Could not reach the Admin server. Check the connection and try again.";
    }

    static <T> void background(Callable<T> work, BiConsumer<T, Exception> result) {
        CompletableFuture.runAsync(() -> {
            try {
                T value = work.call();
                Platform.runLater(() -> result.accept(value, null));
            } catch (Exception failure) {
                Platform.runLater(() -> result.accept(null, failure));
            }
        });
    }

    private static ScrollPane scroll(Node content) {
        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setFitToHeight(true);
        return scroll;
    }

    private static Label label(String text, String style) {
        Label label = new Label(text);
        label.getStyleClass().add(style);
        return label;
    }

    private ImageView brandMark(int size) {
        var mark = new ImageView();
        mark.setFitWidth(size * 1.7);
        mark.setFitHeight(size);
        mark.setPreserveRatio(true);
        return mark;
    }

    private static Region spacer() {
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        return spacer;
    }
}
