package com.roseroots.customer.components;

import com.roseroots.customer.state.CustomerState;
import com.roseroots.customer.state.ReviewState;
import java.util.function.BooleanSupplier;
import javafx.stage.Window;

/** Opens the existing visit review in completion mode after verified settlement. */
public final class VisitReviewInvitation {
    private final Window owner;
    private final CustomerState customer;
    private final BooleanSupplier current;
    private final Runnable finish;

    public VisitReviewInvitation(Window owner, CustomerState customer, BooleanSupplier current, Runnable finish) {
        this.owner = owner;
        this.customer = customer;
        this.current = current;
        this.finish = finish;
    }

    public void show() {
        if (!current.getAsBoolean()) return;
        if (customer.reviews().visit(customer.terminalSession()).phase() == ReviewState.Phase.ACCEPTED) {
            finish.run();
            return;
        }
        new ReviewDialog(owner, customer, () -> {
            if (current.getAsBoolean()) finish.run();
        }).show();
    }
}
