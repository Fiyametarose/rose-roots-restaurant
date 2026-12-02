package com.roseroots.customer.services.api;

import com.roseroots.customer.models.Payment;
import com.roseroots.customer.utils.Messages;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VisitReviewInvitationTest {
    private final UUID session = UUID.randomUUID();
    private final UUID payment = UUID.randomUUID();

    @Test
    void onlyOffersReviewForCompletedAndFullySettledVisits() {
        assertTrue(allowed(0, null, payment, "SESSION_NOT_OPEN", "ALREADY_SETTLED"));
        assertFalse(allowed(0, null, payment, "ALREADY_SETTLED"));
        assertTrue(RestPaymentClient.readyForReviewInvitation(new Payment.Balance(
                session, 2, 100, 100, 0, Set.of("ALREADY_SETTLED"), null, payment, true, true)));
        assertFalse(allowed(0, null, null, "SESSION_NOT_OPEN"));
        assertFalse(allowed(5, null, payment, "SESSION_NOT_OPEN"));
        assertFalse(allowed(0, UUID.randomUUID(), payment, "SESSION_NOT_OPEN"));
    }

    @Test
    void invitationActionsAreAvailableInFourLanguages() {
        for (String name : new String[]{"en", "am", "ar", "sw"}) {
            var locale = Locale.forLanguageTag(name);
            var bundle = java.util.ResourceBundle.getBundle("i18n.messages", locale);
            var messages = new Messages(locale);
            for (String key : new String[]{"review.submitFinish", "review.finishWithout", "session.newCustomer", "session.resetRetry"}) {
                assertTrue(bundle.containsKey(key));
                assertFalse(messages.text(key).isBlank());
            }
        }
    }

    private boolean allowed(long outstanding, UUID pending, UUID settled, String... reasons) {
        return RestPaymentClient.readyForReviewInvitation(new Payment.Balance(
                session, 2, 100, 100 - outstanding, outstanding, Set.of(reasons), pending, settled, true));
    }
}
