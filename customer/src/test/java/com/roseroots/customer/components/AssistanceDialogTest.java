package com.roseroots.customer.components;

import javafx.geometry.NodeOrientation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AssistanceDialogTest {
    @Test
    void messageDirectionFollowsTheReplyRatherThanTheInterfaceLanguage() {
        assertEquals(NodeOrientation.LEFT_TO_RIGHT,
                AssistanceDialog.messageOrientation("Order #1042 is ready."));
        assertEquals(NodeOrientation.RIGHT_TO_LEFT,
                AssistanceDialog.messageOrientation("#1042 \u0627\u0644\u0637\u0644\u0628 (pickup)."));
        assertEquals(NodeOrientation.LEFT_TO_RIGHT,
                AssistanceDialog.messageOrientation("#1042."));
    }
    @Test
    void isolatesOrderNumbersInDisplayedTextWithoutChangingTheMessage() {
        String message = "Order #1042 is ready.";
        assertEquals("Order \u200E#1042\u200E is ready.", AssistanceDialog.isolateOrderNumbers(message));
        assertEquals("Order #1042 is ready.", message);
    }
}
