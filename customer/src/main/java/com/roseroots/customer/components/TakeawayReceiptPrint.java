package com.roseroots.customer.components;

import com.roseroots.customer.models.Payment;
import com.roseroots.customer.utils.Messages;
import java.util.Locale;
import javafx.print.Printer;
import javafx.print.PrinterJob;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;

/** Exports only to the Windows PDF printer, which prompts for a local file. */
final class TakeawayReceiptPrint {
    private TakeawayReceiptPrint() {}

    static boolean save(Payment.Receipt receipt, String restaurant, Messages messages, Locale locale, String proof) {
        var printer = Printer.getAllPrinters().stream()
                .filter(candidate -> "Microsoft Print to PDF".equalsIgnoreCase(candidate.getName()))
                .findFirst().orElse(null);
        if (printer == null) return false;
        var job = PrinterJob.createPrinterJob(printer);
        if (job == null) return false;
        try {
            var document = new VBox();
            PaymentDialog.renderReceipt(document, receipt, messages, locale);
            document.getChildren().addFirst(new Label(restaurant));
            document.getChildren().add(FoodCard.label(messages.text("takeaway.receiptProof") + " " + proof,
                    "dish-description"));
            document.getChildren().add(FoodCard.label(messages.text("takeaway.keepProof"), "dish-description"));
            document.getChildren().add(FoodCard.label(messages.text("takeaway.paymentRef") + " " + receipt.paymentId(),
                    "dish-description"));
            var layout = job.getJobSettings().getPageLayout();
            var page = new VBox(7);
            messages.applyDirection(page);
            new Scene(page, layout.getPrintableWidth(), layout.getPrintableHeight());
            for (var row : java.util.List.copyOf(document.getChildren())) {
                document.getChildren().remove(row);
                if (row instanceof Label label) {
                    label.setWrapText(true);
                    label.setMaxWidth(layout.getPrintableWidth());
                }
                page.getChildren().add(row);
                page.applyCss();
                if (page.prefHeight(layout.getPrintableWidth()) > layout.getPrintableHeight()) {
                    page.getChildren().remove(row);
                    if (page.getChildren().isEmpty() || !job.printPage(layout, page)) return false;
                    page.getChildren().setAll(row);
                }
            }
            return job.printPage(layout, page) && job.endJob();
        } catch (RuntimeException failure) {
            return false;
        } finally {
            if (job.getJobStatus() == PrinterJob.JobStatus.NOT_STARTED
                    || job.getJobStatus() == PrinterJob.JobStatus.PRINTING) job.cancelJob();
        }
    }
}
