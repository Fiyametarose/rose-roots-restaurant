package com.roseroots.customer.screens;

import com.roseroots.customer.components.CustomerShell;
import com.roseroots.customer.components.DishCustomizer;
import com.roseroots.customer.components.FoodCard;
import com.roseroots.customer.components.MenuPhoto;
import com.roseroots.customer.models.AllergyDeclaration;
import com.roseroots.customer.models.AllergyReview;
import com.roseroots.customer.models.ConfiguredDish;
import com.roseroots.customer.models.CartPricing;
import com.roseroots.customer.models.ConfiguredDish;
import com.roseroots.customer.models.MenuItem;
import com.roseroots.customer.models.WaitEstimate;
import com.roseroots.customer.services.RestaurantSettings;
import com.roseroots.customer.services.WaitEstimateService;
import com.roseroots.customer.state.CartDraft;
import com.roseroots.customer.state.CustomerState;
import com.roseroots.customer.state.OrderConfirmation;
import com.roseroots.customer.models.Ordering;
import javafx.scene.control.CheckBox;
import com.roseroots.customer.utils.MenuText;
import com.roseroots.customer.utils.Messages;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

public final class CartScreen extends StackPane {
    private final RestaurantSettings settings;
    private final CustomerState state;
    private final WaitEstimateService estimates;
    private final Messages messages;
    private final CustomerShell shell;
    private final Consumer<UUID> edit;
    private final VBox lines = new VBox(10);
    private final VBox pricing = new VBox(7);
    private final Label waitTime;
    private final Label allergy;
    private final Button clear;
    private final OrderConfirmation confirmation;
    private final Runnable goAccepted;
    private String packagingFocus;
    private java.util.function.BiConsumer<Ordering.Draft, Ordering.Quote> takeawayCheckout;
    private final VBox reviewControls = new VBox(7);
    private final CheckBox reviewed;
    private final PauseTransition quoteExpiry = new PauseTransition();
    private boolean editingVisit;
    private final PauseTransition expiry = new PauseTransition();
    private long estimateRevision;

    public CartScreen(RestaurantSettings settings, CustomerState state, WaitEstimateService estimates,
                      Consumer<Locale> language, Runnable home, Runnable menu, Consumer<UUID> edit,
                      Consumer<String> category, Runnable destination, OrderConfirmation confirmation, Runnable goOrders, Runnable goAccepted) {
        this.settings = settings;
        this.state = state;
        this.estimates = estimates;
        this.edit = edit;
        this.confirmation = confirmation;
        this.goAccepted = goAccepted;
        messages = new Messages(state.locale());
        var overlay = new StackPane();
        overlay.setVisible(false);
        overlay.getStyleClass().add("filter-overlay");
        shell = new CustomerShell(settings, state, messages, language, home, null);
        shell.showOrdersAccess(goOrders, false);
        overlay.visibleProperty().addListener((property, before, visible) -> shell.setDisable(visible));
        shell.displayCategories(state.menu().catalog(), state.locale(), category);

        var title = FoodCard.label(messages.text(confirmation == null ? "cart.title" : "confirm.title"), "catalog-heading");
        if (confirmation != null) title.getStyleClass().add("confirmation-heading");
        var back = CustomerShell.action(messages.text(confirmation == null ? "cart.continue" : "confirm.back"),
                false, confirmation == null ? menu : destination);
        back.setId(confirmation == null ? "cart-continue" : "confirmation-back");
        clear = CustomerShell.action(messages.text("cart.clear"), false, () -> confirmClear(overlay));
        clear.setId("clear-cart");

        var left = scroller(lines);
        waitTime = FoodCard.label("", "cart-wait");
        waitTime.setId("cart-wait-estimate");
        allergy = FoodCard.label("", "dish-description");

        reviewed = new CheckBox(messages.text("confirm.reviewed"));
        reviewed.setWrapText(true);
        reviewed.setId("confirm-allergies-reviewed");
        if (confirmation == null) {
            var review = CustomerShell.action(messages.text("confirm.open"), true, destination);
            review.setMaxWidth(Double.MAX_VALUE);
            review.setId("review-order");
            reviewControls.getChildren().add(review);
        }
        var order = new VBox(11, FoodCard.label(messages.text("cart.orderDetails"), "cart-summary-heading"),
                valueRow(messages.text("cart.service"), messages.text(state.serviceMode()
                        == com.roseroots.customer.models.ServiceMode.DINE_IN ? "service.dineIn" : "service.takeaway"), null),
                FoodCard.label(CustomerShell.sessionContext(state, messages), "catalog-muted"),
                pricing, FoodCard.label(messages.text("cart.waitTitle"), "dish-section-heading"), waitTime,
                FoodCard.label(messages.text("custom.visitAllergies"), "dish-section-heading"), allergy, reviewControls);
        order.getStyleClass().add("dish-information");
        var right = scroller(order);
        var columns = new HBox(13, left, right);
        columns.setFillHeight(true);
        HBox.setHgrow(left, Priority.ALWAYS);
        HBox.setHgrow(right, Priority.ALWAYS);
        left.prefWidthProperty().bind(columns.widthProperty().subtract(13).multiply(.62));
        right.prefWidthProperty().bind(columns.widthProperty().subtract(13).multiply(.38));
        var split = new StackPane(columns);
        split.setMinHeight(0);
        split.widthProperty().addListener((property, previous, next) -> {
            if (next.doubleValue() < 650 && split.getChildren().contains(columns)) {
                left.setContent(null);
                right.setContent(null);
                columns.getChildren().clear();
                var vertical = new VBox(12, lines, order);
                split.getChildren().setAll(scroller(vertical));
            } else if (next.doubleValue() >= 650 && !split.getChildren().contains(columns)) {
                var old = (ScrollPane) split.getChildren().getFirst();
                ((VBox) old.getContent()).getChildren().clear();
                left.setContent(lines);
                right.setContent(order);
                columns.getChildren().setAll(left, right);
                split.getChildren().setAll(columns);
            }
        });
        Region heading;
        if (confirmation == null) {
            heading = new FlowPane(14, 6, title, new FlowPane(7, 5, back, clear));
        } else {
            back.setMinWidth(Region.USE_PREF_SIZE);
            var reviewHeading = new HBox(14, title, back);
            reviewHeading.setAlignment(Pos.CENTER_LEFT);
            heading = reviewHeading;
        }
        var body = new VBox(10, heading, split);
        body.getStyleClass().add("catalog-content");
        VBox.setVgrow(split, Priority.ALWAYS);
        shell.showContent(body, confirmation == null);
        getChildren().addAll(shell, overlay);
        sceneProperty().addListener((property, old, current) -> {
            if (current == null) {
                estimateRevision++;
                expiry.stop();
                quoteExpiry.stop();
            } else {
                if (confirmation != null) Platform.runLater(this::initialQuote);
                refreshEstimate();
            }
        });
        refresh();
    }

    private static ScrollPane scroller(Region content) {
        var scroll = new ScrollPane(content);
        scroll.setMinWidth(0);
        scroll.setMinHeight(0);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("catalog-scroll");
        return scroll;
    }

    private void confirmClear(StackPane overlay) {
        Runnable dismiss = () -> {
            overlay.setVisible(false);
            overlay.getChildren().clear();
            clear.requestFocus();
        };
        var cancel = CustomerShell.action(messages.text("catalog.cancelFilters"), false, dismiss);
        cancel.setId("cancel-clear-cart");
        var confirm = CustomerShell.action(messages.text("cart.clear"), true, () -> {
            state.clearDraft(true);
            dismiss.run();
            refresh();
        });
        confirm.setId("confirm-clear-cart");
        var panel = new VBox(12, FoodCard.label(messages.text("cart.clearTitle"), "dish-panel-title"),
                FoodCard.label(messages.text("cart.clearPrompt"), "dish-description"),
                new FlowPane(8, 5, cancel, confirm));
        panel.getStyleClass().add("advanced-filter-panel");
        panel.setMaxWidth(435);
        panel.setMaxHeight(Region.USE_PREF_SIZE);
        panel.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ESCAPE) {
                dismiss.run();
                event.consume();
            }
        });
        overlay.getChildren().setAll(panel);
        overlay.setVisible(true);
        cancel.requestFocus();
    }

    private void refresh() {
        var items = state.cart().lines();
        lines.getChildren().setAll(items.stream().map(this::itemRow).toList());
        if (items.isEmpty()) {
            lines.getChildren().add(FoodCard.label(messages.text("custom.emptyCart"), "cart-empty"));
        }

        var amounts = CartPricing.calculate(state.cart().total(), settings.cartCharges(), settings.currency());
        pricing.getChildren().setAll(valueRow(messages.text("cart.subtotal"), money(amounts.subtotal()), null));
        amounts.charges().forEach(charge -> pricing.getChildren().add(valueRow(
                messages.text(charge.rule().labelKey()) + " (" + charge.rule().percent().stripTrailingZeros().toPlainString()
                        + "%)", money(charge.amount()), null)));
        var finalAmount = FoodCard.label(messages.text("cart.total") + "  " + money(amounts.total()), "cart-final-total");
        finalAmount.setId("cart-screen-total");
        finalAmount.setMaxWidth(Double.MAX_VALUE);
        pricing.getChildren().add(finalAmount);
        clear.setDisable(items.isEmpty());
        if (confirmation == null) {
            reviewControls.getChildren().getFirst().setDisable(items.isEmpty());
        } else {
            var quote = confirmation.quote();
            if (quote != null) renderServerTotals(quote.totals());
            else pricing.getChildren().add(FoodCard.label(messages.text("confirm.preview"), "catalog-muted"));
            if (showsPackaging() && !items.isEmpty()) {
                int packed = items.stream().mapToInt(CartDraft.Line::packagedQuantity).sum();
                pricing.getChildren().add(FoodCard.label(messages.text("packaging.summary") + "\n"
                        + MenuText.packaging(messages, state.locale(), state.cart().count(), packed), "dish-description"));
            }
            renderConfirmation();
            if (packagingFocus != null && !confirmation.busy()) {
                var focus = lookup("#" + packagingFocus);
                packagingFocus = null;
                if (focus != null && !focus.isDisabled()) Platform.runLater(focus::requestFocus);
            }
        }
        allergy.setText(MenuText.allergyDisclosure(state.sessionAllergy(), messages));
        shell.refreshCart();
        refreshEstimate();
    }

    private HBox itemRow(CartDraft.Line line) {
        var dish = line.dish();
        var photo = new MenuPhoto(line.item().image(), messages.text("catalog.noPhoto"), 110);
        photo.setMinWidth(104);
        photo.setPrefWidth(125);
        photo.setMaxWidth(145);
        var quote = confirmation == null || confirmation.hasIngredientConflict() ? null : confirmation.quote();
        var price = quote == null ? null : quote.lines().stream()
                .filter(value -> value.clientLineId().equals(line.id())).findFirst().orElse(null);
        var details = new VBox(5, valueRow(line.item().name().in(state.locale()),
                price == null ? money(dish.total()) : minor(price.extendedMinor()), "cart-line-heading"),
                valueRow(messages.text("cart.baseUnit"),
                        price == null ? money(line.item().price()) : minor(price.baseUnitMinor()), null));
        if (confirmation != null) {
            details.getChildren().add(valueRow(messages.text("confirm.quantity"), Integer.toString(line.quantity()), null));
            if (showsPackaging()) details.getChildren().add(packagingControls(line));
        }
        HBox.setHgrow(details, Priority.ALWAYS);
        for (var group : line.item().customizationGroups()) {
            for (var option : group.choices()) {
                if (dish.selections().getOrDefault(group.id(), java.util.Set.of()).contains(option.id())) {
                    var adjustment = price == null ? option.priceAdjustment() : price.options().stream()
                            .filter(value -> value.groupId().toString().equals(group.id())
                                    && value.optionId().toString().equals(option.id()))
                            .map(value -> BigDecimal.valueOf(value.unitAdjustmentMinor(), 2)).findFirst().orElseThrow();
                    if (adjustment.signum() == 0
                            && com.roseroots.customer.models.ConfiguredDish.defaults(line.item())
                                    .getOrDefault(group.id(), java.util.Set.of()).contains(option.id())) continue;
                    details.getChildren().add(valueRow(group.name().in(state.locale()) + ": " + option.name().in(state.locale()),
                            (adjustment.signum() > 0 ? "+ " : "") + money(adjustment), null));
                }
            }
        }
        if (dish.allergy().disclosed() || dish.allergy().none()) {
            details.getChildren().add(FoodCard.label(messages.text("custom.itemAllergies") + ": "
                    + MenuText.allergyDisclosure(dish.allergy(), messages), "dish-description"));
        }
        if (!dish.instructions().isBlank()) {
            details.getChildren().add(FoodCard.label(messages.text("cart.preparationNotes") + ": " + dish.instructions(), "dish-description"));
        }
        var status = dish.item().safety().status();
        if (status != null) details.getChildren().add(FoodCard.label(
                messages.text("catalog.safety." + status.name()), "dish-description"));
        var review = review(line);
        var safety = reviewWarning(dish, review);
        if (!safety.isBlank()) details.getChildren().add(FoodCard.label(safety, "customization-warning"));
        if (confirmation == null) addEditActions(details, line);
        var row = new HBox(10, photo, details);
        row.setAlignment(Pos.TOP_LEFT);
        row.getStyleClass().addAll("dish-information", "cart-line");
        return row;
    }

    private boolean showsPackaging() {
        return confirmation != null && state.serviceMode() == com.roseroots.customer.models.ServiceMode.DINE_IN;
    }

    private VBox packagingControls(CartDraft.Line line) {
        int packed = line.packagedQuantity();
        var counts = FoodCard.label(MenuText.packaging(messages, state.locale(), line.quantity(), packed), "dish-description");
        var minus = CustomerShell.action("−", false, () -> adjustPackaging(line, -1));
        var plus = CustomerShell.action("+", false, () -> adjustPackaging(line, 1));
        minus.setId("pack-minus-" + line.id());
        plus.setId("pack-plus-" + line.id());
        minus.setAccessibleText(messages.text("packaging.remove") + " " + line.item().name().in(state.locale()));
        plus.setAccessibleText(messages.text("packaging.add") + " " + line.item().name().in(state.locale()));
        for (var button : java.util.List.of(minus, plus)) button.getStyleClass().add("packaging-step");
        minus.setDisable(packed == 0 || confirmation.unresolved());
        plus.setDisable(packed == line.quantity() || confirmation.unresolved());
        return new VBox(3, counts, new FlowPane(7, 4, minus, plus));
    }

    private void adjustPackaging(CartDraft.Line line, int change) {
        int packed = line.packagedQuantity() + change;
        if (confirmation.busy() || confirmation.unresolved() || state.cart().line(line.id()) != line
                || packed < 0 || packed > line.quantity()) return;
        state.cart().setPackagedQuantity(line.id(), packed);
        boolean focusPlus = packed == 0 || packed < line.quantity() && change > 0;
        packagingFocus = (focusPlus ? "pack-plus-" : "pack-minus-") + line.id();
        refreshQuote();
    }

    private void addEditActions(VBox details, CartDraft.Line line) {
        var minus = CustomerShell.action("−", false, () -> {
            state.changeQuantity(line.id(), line.quantity() - 1);
            refresh();
        });
        minus.setAccessibleText(messages.text("custom.less"));
        minus.setDisable(line.quantity() == 1);
        var plus = CustomerShell.action("+", false, () -> {
            state.changeQuantity(line.id(), line.quantity() + 1);
            refresh();
        });
        plus.setId("cart-increase");
        plus.setAccessibleText(messages.text("custom.more"));
        plus.setDisable(line.quantity() == ConfiguredDish.MAX_QUANTITY);
        var editButton = CustomerShell.action(messages.text("custom.edit"), false, () -> edit.accept(line.id()));
        editButton.setId("edit-cart-line");
        var remove = CustomerShell.action(messages.text("custom.remove"), false, () -> {
            state.removeDish(line.id());
            refresh();
        });
        remove.setId("cart-remove");
        details.getChildren().add(new FlowPane(7, 5, editButton, remove, minus,
                FoodCard.label(Integer.toString(line.quantity()), "dish-section-heading"), plus));
    }

    private void initialQuote() {
        if (getScene() == null) return;
        if (confirmation.quote() == null && confirmation.canQuote()) refreshQuote();
        else refresh();
    }

    private void refreshQuote() {
        reviewed.setSelected(false);
        if (confirmation.canQuote()) confirmation.requestQuote(this::refresh);
        else refresh();
    }

    public CartScreen withTakeawayCheckout(java.util.function.BiConsumer<Ordering.Draft, Ordering.Quote> checkout) {
        this.takeawayCheckout = checkout;
        return this;
    }

    private void submit(boolean acknowledged) {
        var session = state.terminalSession();
        if (session != null && session.takeawayPaymentFirst()) {
            if (takeawayCheckout != null && confirmation.quote() != null && !confirmation.hasIngredientConflict()
                    && (!confirmation.requiresAllergyAcknowledgement() || acknowledged)) {
                takeawayCheckout.accept(OrderConfirmation.draftForEstimate(state), confirmation.quote());
            }
            return;
        }
        confirmation.submit(acknowledged, () -> {
            if (getScene() == null) return;
            if (confirmation.phase() == OrderConfirmation.Phase.ACCEPTED && confirmation.accepted() != null) goAccepted.run();
            else refresh();
        });
    }

    private void renderConfirmation() {
        quoteExpiry.stop();
        reviewControls.getChildren().clear();
        shell.setDisable(confirmation.busy());
        if (state.cart().lines().isEmpty() && !confirmation.unresolved()) return;
        if (!confirmation.active()) {
            reviewControls.getChildren().add(FoodCard.label(messages.text("confirm.draft"), "catalog-muted"));
            var place = confirmationAction("cart.placeUnavailable", () -> {});
            place.setDisable(true);
            reviewControls.getChildren().addAll(place, FoodCard.label(messages.text("cart.connectionRequired"), "catalog-muted"));
            return;
        }
        if (confirmation.busy()) {
            var progress = new javafx.scene.control.ProgressIndicator();
            progress.setPrefSize(25, 25);
            reviewControls.getChildren().add(new HBox(9, progress,
                    FoodCard.label(messages.text(confirmation.phase() == OrderConfirmation.Phase.SENDING
                            ? "confirm.sending" : "confirm.quoting"), "dish-description")));
            return;
        }
        if (confirmation.unresolved() || !confirmation.problem().isEmpty()) {
            String message = confirmation.unresolved() ? "confirm.uncertain" : switch (confirmation.problem()) {
                case "QUOTE_EXPIRED", "PRICE_CHANGED" -> "confirm.requote";
                case "INVALID_SELECTION", "ITEM_UNAVAILABLE", "BAD_REQUEST" -> "confirm.invalid";
                case "IDEMPOTENCY_CONFLICT" -> "confirm.conflict";
                case "INVALID_ALLERGY_DECLARATION" -> "confirm.invalidAllergy";
                case "ALLERGEN_CONFLICT" -> "confirm.allergyBlocked";
                case "SESSION_CLOSED", "SESSION_EXPIRED", "UNAUTHENTICATED" -> "confirm.session";
                case "CONNECTION_INTERRUPTED", "SERVICE_UNAVAILABLE" -> "confirm.connection";
                case "PAYMENT_PENDING", "ALREADY_SETTLED" -> "confirm.paymentLocked";
                case "REVIEW_REQUIRED" -> "confirm.reviewRequired";
                default -> "confirm.failure";
            };
            reviewControls.getChildren().add(FoodCard.label(messages.text(message), "customization-warning"));
            confirmation.diagnostics().stream().filter(detail -> !detail.isBlank()).forEach(detail ->
                    reviewControls.getChildren().add(FoodCard.label(detail, "dish-description")));
        }
        if (confirmation.unresolved()) {
            var retry = confirmationAction("confirm.retry", () -> submit(false));
            retry.setDisable(!confirmation.retryPossible());
            reviewControls.getChildren().add(retry);
            return;
        }
        if (editingVisit) {
            var prior = state.sessionAllergy();
            var none = CustomerShell.action(messages.text("custom.none"), false, () -> {
                state.rememberAllergy(new AllergyDeclaration(true, java.util.Set.of(), ""));
                editingVisit = false;
                refreshQuote();
            });
            none.setWrapText(true);
            var other = new javafx.scene.control.TextArea(prior.other());
            other.setPromptText(messages.text("custom.other"));
            other.setPrefRowCount(2);
            other.setWrapText(true);
            var choices = new FlowPane(9, 7);
            var allergens = new java.util.EnumMap<AllergyDeclaration.Allergen, CheckBox>(AllergyDeclaration.Allergen.class);
            for (var allergen : AllergyDeclaration.Allergen.values()) {
                var check = new CheckBox(DishCustomizer.allergenLabel(messages, allergen));
                check.setSelected(prior.allergens().contains(allergen));
                choices.getChildren().add(check);
                allergens.put(allergen, check);
            }
            var save = CustomerShell.action(messages.text("confirm.saveAllergies"), false, () -> {
                var selected = java.util.EnumSet.noneOf(AllergyDeclaration.Allergen.class);
                allergens.forEach((allergen, check) -> {
                    if (check.isSelected()) selected.add(allergen);
                });
                state.rememberAllergy(new AllergyDeclaration(false, selected, other.getText()));
                editingVisit = false;
                refreshQuote();
            });
            Runnable validate = () -> {
                boolean selected = allergens.values().stream().anyMatch(CheckBox::isSelected);
                save.setDisable(other.getText().length() > 240 || (!selected && other.getText().isBlank()));
                none.setDisable(selected || !other.getText().isBlank());
            };
            other.textProperty().addListener((property, previous, next) -> validate.run());
            allergens.values().forEach(check -> check.selectedProperty().addListener((property, previous, next) -> validate.run()));
            validate.run();
            var cancel = CustomerShell.action(messages.text("catalog.cancelFilters"), false, () -> {
                editingVisit = false;
                refresh();
            });
            var buttons = new FlowPane(7, 6, none, save);
            buttons.getChildren().add(cancel);
            reviewControls.getChildren().addAll(choices, other, buttons);
            return;
        }
        var editVisit = CustomerShell.action(messages.text("confirm.editAllergies"), false, () -> {
            editingVisit = true;
            refresh();
        });
        reviewControls.getChildren().add(editVisit);
        if (confirmation.hasIngredientConflict()) {
            reviewControls.getChildren().add(FoodCard.label(messages.text("confirm.allergyBlocked"), "dish-description"));
            return;
        }
        var quote = confirmation.quote();
        if (quote == null) {
            var getQuote = confirmationAction("confirm.quote", this::refreshQuote);
            getQuote.setDisable(!confirmation.canQuote());
            reviewControls.getChildren().add(getQuote);
            return;
        }
        reviewControls.getChildren().add(FoodCard.label(messages.text("confirm.quoted"), "catalog-muted"));
        var place = confirmationAction("confirm.place", () -> submit(reviewed.isSelected()));
        if (confirmation.requiresAllergyAcknowledgement()) {
            place.disableProperty().bind(reviewed.selectedProperty().not());
            reviewControls.getChildren().add(reviewed);
        }
        reviewControls.getChildren().add(place);
        quoteExpiry.setDuration(javafx.util.Duration.millis(Math.max(1,
                java.time.Duration.between(Instant.now(), quote.expiresAt()).toMillis())));
        quoteExpiry.setOnFinished(event -> {
            refreshQuote();
        });
        quoteExpiry.playFromStart();
    }

    private Button confirmationAction(String key, Runnable action) {
        var button = CustomerShell.action(messages.text(key), true, action);
        button.setMaxWidth(Double.MAX_VALUE);
        button.setId("place-order");
        return button;
    }

    private void renderServerTotals(Ordering.Totals totals) {
        pricing.getChildren().setAll(valueRow(messages.text("cart.subtotal"), minor(totals.subtotalMinor()), null));
        if (totals.serviceMinor() != 0) pricing.getChildren().add(valueRow(messages.text("confirm.serviceCharge"), minor(totals.serviceMinor()), null));
        if (totals.taxMinor() != 0) pricing.getChildren().add(valueRow(messages.text("confirm.tax"), minor(totals.taxMinor()), null));
        var amount = FoodCard.label(messages.text("cart.total") + "  " + minor(totals.totalMinor()), "cart-final-total");
        amount.setMaxWidth(Double.MAX_VALUE);
        pricing.getChildren().add(amount);
    }

    private String minor(long amount) {
        return MenuText.price(BigDecimal.valueOf(amount, 2), java.util.Currency.getInstance("KES"), state.locale());
    }

    private AllergyReview review(CartDraft.Line line) {
        return AllergyReview.forDish(line.dish(), state.sessionAllergy());
    }



    private String reviewWarning(ConfiguredDish dish, AllergyReview review) {
        return Stream.of(
                scopedRisk("custom.visitAllergies", dish, review.visitRisks(), review.visitDeclaration().disclosed()),
                scopedRisk("custom.itemAllergies", dish, review.itemRisks(), review.itemDeclaration().disclosed()))
                .filter(text -> !text.isBlank()).collect(Collectors.joining("\n"));
    }

    private String scopedRisk(String scope, ConfiguredDish dish, ConfiguredDish.Review risks, boolean disclosed) {
        if (!risks.requiresReview()) return disclosed
                ? messages.text(scope) + " · " + messages.text("confirm.chefSafetyReview") : "";
        var direct = dish.item().safety().contains().stream().filter(risks.ingredients()::contains).collect(Collectors.toSet());
        var options = dish.choices().stream().map(choice -> {
            var matching = choice.contains().stream().filter(risks.ingredients()::contains).collect(Collectors.toSet());
            return matching.isEmpty() ? "" : choice.name().in(state.locale()) + " · "
                    + messages.text("confirm.catalogConflict") + " " + riskNames(matching);
        });
        var contact = riskNames(risks.crossContact());
        return Stream.concat(options, Stream.of(
                direct.isEmpty() ? "" : messages.text("confirm.catalogConflict") + " " + riskNames(direct),
                contact.isBlank() ? "" : messages.text("confirm.possibleContact") + " " + contact,
                risks.uncertain() ? messages.text("confirm.incompleteSafety") : ""))
                .map(text -> text.isBlank() ? "" : messages.text(scope) + " · " + text)
                .filter(text -> !text.isBlank()).collect(Collectors.joining("\n"));
    }

    private String riskNames(java.util.Set<MenuItem.Allergen> allergens) {
        return allergens.stream().sorted()
                .map(value -> MenuText.label(messages, value)).collect(Collectors.joining(", "));
    }

    private static HBox valueRow(String label, String value, String style) {
        var start = FoodCard.label(label, style == null ? "dish-description" : style);
        var end = FoodCard.label(value, style == null ? "cart-amount" : style);
        end.setMinWidth(Region.USE_PREF_SIZE);
        end.setWrapText(false);
        start.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(start, Priority.ALWAYS);
        var row = new HBox(7, start, end);
        row.setAlignment(Pos.BASELINE_LEFT);
        return row;
    }

    private String money(BigDecimal amount) {
        return MenuText.price(amount, settings.currency(), state.locale());
    }

    private void refreshEstimateAfter(long milliseconds) {
        expiry.setDuration(javafx.util.Duration.millis(milliseconds));
        expiry.setOnFinished(event -> refreshEstimate());
        expiry.playFromStart();
    }

    private void refreshEstimate() {
        long requested = ++estimateRevision;
        expiry.stop();
        waitTime.setText(messages.text("cart.waitUnavailable"));
        var session = state.terminalSession();
        if (getScene() == null || session == null || !session.canSubmitOrders() || state.cart().lines().isEmpty()) return;
        var visit = state.sessionAllergy();
        java.util.concurrent.CompletableFuture.completedFuture(state)
                .thenApply(OrderConfirmation::draftForEstimate).thenCompose(estimates::estimate)
                .whenComplete((result, error) -> Platform.runLater(() -> {
                    if (requested != estimateRevision || getScene() == null || state.terminalSession() != session
                            || !state.sessionAllergy().equals(visit)) return;
                    var now = Instant.now();
                    var current = error == null && result != null
                            ? WaitEstimateService.current(result, now) : java.util.Optional.<WaitEstimate>empty();
                    current.ifPresentOrElse(value -> {
                        waitTime.setText(MenuText.waitRange(value, state.locale(), messages)
                                + " · " + messages.text("cart.waitNotGuaranteed"));
                        refreshEstimateAfter(Math.max(1, java.time.Duration.between(now, value.validUntil()).toMillis()));
                    }, () -> {
                        if (estimates.live()) refreshEstimateAfter(15_000);
                    });
                }));
    }


}
