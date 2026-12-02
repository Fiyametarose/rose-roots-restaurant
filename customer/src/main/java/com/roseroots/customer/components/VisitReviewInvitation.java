package com.roseroots.customer.components;

import com.roseroots.customer.state.CustomerState;
import com.roseroots.customer.state.ReviewState;
import com.roseroots.customer.utils.Messages;
import java.util.function.BooleanSupplier;
import javafx.animation.PauseTransition;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar.ButtonData;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.input.InputEvent;
import javafx.stage.Window;
import javafx.util.Duration;

/** Offers the existing review after the server has completed a paid visit. */
public final class VisitReviewInvitation {
    private final Window owner;
    private final CustomerState customer;
    private final Messages messages;
    private final BooleanSupplier current;
    private final Runnable finish;
    private boolean completing;

    public VisitReviewInvitation(Window owner, CustomerState customer, BooleanSupplier current, Runnable finish) {
        this.owner = owner;
        this.customer = customer;
        this.messages = new Messages(customer.locale());
        this.current = current;
        this.finish = finish;
    }

    public void show() {
        if (!current.getAsBoolean() || completing) return;
        if (customer.reviews().visit(customer.terminalSession()).phase() == ReviewState.Phase.ACCEPTED) {
            finish();
            return;
        }
        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(owner);
        dialog.setTitle(messages.text("review.title"));
        var review = new ButtonType(messages.text("review.inviteReview"), ButtonData.OTHER);
        var skip = new ButtonType(messages.text("review.inviteSkip"), ButtonData.CANCEL_CLOSE);
        var done = new ButtonType(messages.text("orders.finishVisit"), ButtonData.FINISH);
        var pane = dialog.getDialogPane();
        pane.getStylesheets().add(getClass().getResource("/styles/theme.css").toExternalForm());
        pane.getStyleClass().add("assistance-dialog");
        messages.applyDirection(pane);
        if ("am".equals(messages.language())) pane.getStyleClass().add("ethiopic");
        var text = FoodCard.label(messages.text("review.optional"), "dish-description");
        text.setWrapText(true);
        pane.setContent(text);
        pane.getButtonTypes().setAll(review, skip, done);
        ((Button) pane.lookupButton(review)).getStyleClass().addAll("catalog-action", "action-primary");
        ((Button) pane.lookupButton(skip)).getStyleClass().addAll("catalog-action", "action-secondary");
        ((Button) pane.lookupButton(done)).getStyleClass().addAll("catalog-action", "action-secondary");

        var timeout = inactivity(dialog, () -> {
            dialog.setResult(done);
            dialog.close();
        });
        dialog.setOnHidden(event -> {
            timeout.stop();
            if (!current.getAsBoolean()) return;
            if (dialog.getResult() == review) openReview();
            else finish();
        });
        dialog.show();
        timeout.playFromStart();
    }

    private void openReview() {
        var dialog = new ReviewDialog(owner, customer, () -> finish());
        var timeout = new PauseTransition(Duration.seconds(90));
        timeout.setOnFinished(event -> {
            if (dialog.submitting()) timeout.playFromStart();
            else {
                finish();
                dialog.close();
            }
        });
        dialog.getDialogPane().addEventFilter(InputEvent.ANY, event -> timeout.playFromStart());
        var original = dialog.getOnHidden();
        dialog.setOnHidden(event -> {
            timeout.stop();
            if (original != null) original.handle(event);
            if (!completing) show();
        });
        dialog.show();
        timeout.playFromStart();
    }

    private static PauseTransition inactivity(Dialog<?> dialog, Runnable elapsed) {
        var timeout = new PauseTransition(Duration.seconds(90));
        timeout.setOnFinished(event -> elapsed.run());
        dialog.getDialogPane().addEventFilter(InputEvent.ANY, event -> timeout.playFromStart());
        return timeout;
    }

    private void finish() {
        if (completing || !current.getAsBoolean()) return;
        completing = true;
        finish.run();
    }
}
