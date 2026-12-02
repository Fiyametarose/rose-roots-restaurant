package com.roseroots.kitchen.app;

import com.roseroots.kitchen.model.Ticket;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.prefs.Preferences;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.Slider;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

final class ReadyAlerts implements AutoCloseable {
    private final Preferences settings;
    enum Section { CHEF_ORDERS, WAITER_ORDERS, ASSISTANCE, CASH }
    private final Unread unread = new Unread();
    private final java.util.function.BiConsumer<Section, Integer> badge;
    private final Arrivals chefArrivals = new Arrivals();
    private final Arrivals assistanceArrivals = new Arrivals();
    private final Arrivals cashArrivals = new Arrivals();
    private final ReadyTransitions transitions = new ReadyTransitions();
    private final ThreadPoolExecutor audio = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(24), Thread.ofVirtual().name("ready-chime").factory(),
            new ThreadPoolExecutor.DiscardPolicy());
    private volatile long generation;
    private volatile boolean enabled;
    private volatile boolean sound;
    private final boolean windowsSpeech = System.getProperty("os.name", "").startsWith("Windows");
    private volatile boolean voice;
    private volatile double volume;

    ReadyAlerts(String profile, java.util.function.BiConsumer<Section, Integer> badge) {
        this.badge = badge;
        settings = Preferences.userNodeForPackage(ReadyAlerts.class).node("ready-alerts").node(profile);
        enabled = settings.getBoolean("enabled", true);
        sound = settings.getBoolean("sound", true);
        voice = settings.getBoolean("voice", true);
        volume = Math.clamp(settings.getDouble("volume", 0.6), 0, 1);
    }

    void switchWorkspace() {
        generation++;
        audio.getQueue().clear();
        transitions.reset();
        chefArrivals.reset();
        assistanceArrivals.reset();
        cashArrivals.reset();
        unread.reset();
        for (var section : Section.values()) badge.accept(section, 0);
    }

    void observe(List<Ticket> tickets, java.time.Instant asOf, boolean eligible, boolean waiter, Label notice, boolean viewing) {
        var changed = transitions.observe(tickets, asOf).stream()
                .filter(change -> waiter || change.ticket().status() == Ticket.Status.READY).toList();
        if (!eligible || !enabled || changed.isEmpty()) return;
        notice.setText(changed.stream().map(ReadyChange::message)
                .collect(java.util.stream.Collectors.joining("\n")));
        for (var change : changed) {
            if (waiter) arrived(Section.WAITER_ORDERS, viewing, change.speech());
            else if (sound) enqueue(null, null);
        }
    }

    void viewed(Section section) {
        unread.viewed(section);
        badge.accept(section, 0);
    }

    private void arrived(Section section, boolean viewing, String speech) {
        if (!enabled) return;
        badge.accept(section, unread.arrive(section, viewing));
        if (voice || sound) enqueue(null, speech);
    }

    void chefWork(List<Ticket> tickets, java.time.Instant asOf, boolean eligible,
                  java.util.function.Predicate<Ticket.Item> canClaim, boolean viewing) {
        // Track line identities even when a line is held or currently owned by another Chef.
        var lines = new java.util.ArrayList<Arrival>();
        var orders = new java.util.HashMap<String, String>();
        for (var ticket : tickets) {
            if (ticket.server() == null) continue;
            String orderKey = "order/" + ticket.server().id();
            var occurred = chefArrivals.known(orderKey) ? null : ticket.orderedAt().toInstant();
            lines.add(new Arrival(orderKey, null, null));
            for (var item : ticket.items()) {
                if (item.server() == null) continue;
                String lineId = item.server().id().toString();
                String text = eligible && canClaim.test(item) ? chefSpeech(ticket.type(), ticket.destination()) : null;
                orders.put(lineId, orderKey);
                lines.add(new Arrival(lineId, occurred, text));
            }
        }
        var announced = new java.util.HashSet<String>();
        for (var change : chefArrivals.observe(lines, asOf)) {
            if (announced.add(orders.get(change.key()))) arrived(Section.CHEF_ORDERS, viewing, change.message());
        }
    }

    void assistance(List<com.roseroots.kitchen.service.http.ConnectedAssistanceRequest> requests, boolean supervisor,
                    boolean waiterOnDuty, UUID actor, boolean viewing, boolean audible) {
        var arrivals = new java.util.ArrayList<Arrival>();
        for (var row : requests) {
            if (supervisor && row.status() == com.roseroots.kitchen.service.http.ConnectedAssistanceRequest.State.ESCALATED) {
                var event = row.events().stream().filter(value -> "ESCALATE".equals(value.action()))
                        .reduce((first, last) -> last).orElse(null);
                if (event != null) arrivals.add(new Arrival(row.id() + "/" + event.version(), event.at(),
                        audible ? supervisorSpeech(row.destination()) : null));
            } else if (!supervisor) {
                boolean actionable = audible && waiterOnDuty
                        && row.status() == com.roseroots.kitchen.service.http.ConnectedAssistanceRequest.State.SUBMITTED
                        && (row.ownerStaffId() == null || row.ownerStaffId().equals(actor));
                arrivals.add(new Arrival(row.id().toString(), row.submittedAt(), actionable
                        ? assistanceSpeech(row.type().label, row.destination()) : null));
            }
        }
        for (var change : assistanceArrivals.observe(arrivals, java.time.Instant.now()))
            arrived(Section.ASSISTANCE, viewing, change.message());
    }

    void cash(com.google.gson.JsonArray requests, boolean eligible, boolean viewing) {
        var arrivals = new java.util.ArrayList<Arrival>();
        for (var value : requests) {
            var row = value.getAsJsonObject();
            if (!cashActionable(row)) continue;
            var service = row.getAsJsonObject("service");
            String destination = "DINE_IN".equals(service.get("mode").getAsString())
                    ? "Table " + service.get("tableNumber").getAsString()
                    : service.get("pickupReference").getAsString();
            arrivals.add(new Arrival(row.get("id").getAsString(), java.time.Instant.parse(row.get("createdAt").getAsString()),
                    eligible ? cashSpeech(destination) : null));
        }
        for (var change : cashArrivals.observe(arrivals, java.time.Instant.now()))
            arrived(Section.CASH, viewing, change.message());
    }

    static boolean cashActionable(com.google.gson.JsonObject row) {
        return "PENDING".equals(row.get("status").getAsString())
                && !row.has("collection") && !row.get("cancellationRequested").getAsBoolean();
    }

    record Arrival(String key, java.time.Instant occurredAt, String message) {}
    static final class Unread {
        private final java.util.EnumMap<Section, Integer> counts = new java.util.EnumMap<>(Section.class);
        int count(Section section) { return counts.getOrDefault(section, 0); }
        int arrive(Section section, boolean viewing) {
            if (viewing) viewed(section);
            else return counts.merge(section, 1, Integer::sum);
            return 0;
        }
        void viewed(Section section) { counts.remove(section); }
        void reset() { counts.clear(); }
    }

    static final class Arrivals {
        private final java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        private boolean seeded;
        private java.time.Instant cutoff;

        List<Arrival> observe(List<Arrival> snapshot, java.time.Instant asOf) {
            var changes = new java.util.ArrayList<Arrival>();
            for (var event : snapshot) {
                if (seen.add(event.key()) && seeded && event.message() != null
                        && (cutoff == null || event.occurredAt() == null || event.occurredAt().isAfter(cutoff))) {
                    changes.add(event);
                }
            }
            if (!seeded) cutoff = asOf;
            seeded = true;
            return List.copyOf(changes);
        }

        boolean known(String key) { return seen.contains(key); }
        void reset() { seen.clear(); seeded = false; cutoff = null; }
    }

    record ReadyChange(Ticket ticket, int portions) {
        String message() {
            if (ticket.server() != null && ticket.server().pickupProofRequired()) return ticket.destination() + " is ready for collection.";
            if (ticket.status() == Ticket.Status.READY) return ticket.displayReference() + " is ready.";
            return "Order " + ticket.displayReference() + " \u2014 " + portionText();
        }

        String speech() {
            int quantity = portions > 0 ? portions : ticket.readyQuantity();
            String destination = spokenDestination(ticket.destination());
            String ready = quantity + (quantity == 1 ? " portion ready " : " portions ready ")
                    + (ticket.type() == Ticket.Type.TAKEAWAY ? "for collection." : "to serve.");
            return (destination.isEmpty() ? "" : destination + ", ") + ready;
        }

        private String portionText() {
            return portions + (portions == 1 ? " portion ready " : " portions ready ")
                    + (ticket.type() == Ticket.Type.TAKEAWAY ? "for collection." : "to serve.");
        }
    }

    void settings(Window owner) {
        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(owner);
        dialog.setTitle("Staff notification settings");
        dialog.setHeaderText("Staff notification settings");
        var active = new CheckBox("Enable notifications");
        active.setSelected(enabled);
        var chime = new CheckBox("Play chime when speech is off or unavailable");
        chime.setSelected(sound);
        var volumeLabel = new Label("Chime volume");
        var slider = new Slider(0, 1, volume);
        slider.setAccessibleText("Chime volume");
        volumeLabel.setLabelFor(slider);
        var speech = new CheckBox("Speak staff notifications");
        speech.setSelected(windowsSpeech && voice);
        speech.setDisable(!windowsSpeech);
        speech.selectedProperty().addListener((event, old, value) -> {
            voice = value;
            settings.putBoolean("voice", value);
        });
        var feedback = new Label();
        var test = new Button("Test notification");
        active.selectedProperty().addListener((event, old, value) -> {
            enabled = value;
            settings.putBoolean("enabled", value);
        });
        chime.selectedProperty().addListener((event, old, value) -> {
            sound = value;
            settings.putBoolean("sound", value);
        });
        slider.valueProperty().addListener((event, old, value) -> {
            volume = value.doubleValue();
            settings.putDouble("volume", volume);
        });
        test.setOnAction(event -> enqueue(feedback, "Test notification. Order number eight, table one, ready for service."));
        dialog.getDialogPane().setContent(new VBox(10, active, chime, volumeLabel, slider, speech, test, feedback));
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        com.roseroots.kitchen.components.StaffDialogs.theme(dialog);
        dialog.show();
    }

    static String spokenDestination(String destination) {
        if (destination.matches("Table [0-9]{1,8}")) return destination;
        if (destination.matches("P-[0-9]{1,19}"))
            return "Pickup number " + destination.substring(2).replaceFirst("^0+(?!$)", "");
        return "";
    }

    static String chefSpeech(Ticket.Type type, String reference) {
        String destination = spokenDestination(reference);
        if (type == Ticket.Type.TAKEAWAY)
            return "New takeaway order" + (destination.isEmpty() ? "" : ", " + destination.toLowerCase(java.util.Locale.ROOT)) + ".";
        return "New order" + (destination.isEmpty() ? "" : " for " + destination) + ".";
    }

    static String assistanceSpeech(String type, String reference) {
        return atDestination("Assistance requested: " + type, reference);
    }

    static String cashSpeech(String reference) {
        return atDestination("Cash collection requested", reference);
    }

    static String supervisorSpeech(String reference) {
        return atDestination("Supervisor assistance required", reference);
    }

    private static String atDestination(String text, String reference) {
        String destination = spokenDestination(reference);
        return text + (destination.isEmpty() ? "" : " at " + destination) + ".";
    }

    private void enqueue(Label testFeedback, String announcement) {
        long scope = generation;
        audio.execute(() -> {
            boolean test = testFeedback != null;
            if (scope != generation || !test && !enabled) return;
            boolean speechRequested = windowsSpeech && voice && announcement != null;
            boolean spoken = speechRequested && scope == generation && voice && speak(announcement, scope, test);
            boolean chimed = !spoken && scope == generation && (test || sound) && play(volume);
            if (test && scope == generation) Platform.runLater(() -> testFeedback.setText(spoken
                    ? "Voice sent to the Windows audio device."
                    : speechRequested ? (chimed ? "Voice unavailable. Test chime sent." : "Audio output unavailable.")
                    : chimed ? "Test chime sent to the audio device." : "Audio output is unavailable."));
        });
    }

    // Fixed local Windows speech adapter. The announcement is data on stdin, never executable text.
    private static final String WINDOWS_SPEECH = java.util.Base64.getEncoder().encodeToString("""
            $ErrorActionPreference = 'Stop'
            Add-Type -AssemblyName System.Speech
            $speech = New-Object System.Speech.Synthesis.SpeechSynthesizer
            $wave = New-Object System.IO.MemoryStream
            try {
                $speech.SetOutputToWaveStream($wave)
                $speech.Speak([Console]::In.ReadToEnd())
                $speech.SetOutputToNull()
                $wave.WriteTo([Console]::OpenStandardOutput())
            } finally {
                $speech.Dispose()
                $wave.Dispose()
            }
            """.getBytes(java.nio.charset.StandardCharsets.UTF_16LE));

    private boolean speak(String announcement, long scope, boolean test) {
        Process process = null;
        java.nio.file.Path wave = null;
        try {
            wave = java.nio.file.Files.createTempFile("rose-ready-", ".wav");
            var windows = System.getenv("SystemRoot");
            if (windows == null) return false;
            var powershell = java.nio.file.Path.of(windows, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            process = new ProcessBuilder(powershell.toString(), "-NoProfile", "-NonInteractive", "-EncodedCommand", WINDOWS_SPEECH)
                    .redirectOutput(wave.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var input = process.getOutputStream()) {
                input.write(announcement.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
            if (!process.waitFor(8, TimeUnit.SECONDS) || process.exitValue() != 0 || scope != generation
                    || !voice || !test && !enabled) return false;
            try (var stream = AudioSystem.getAudioInputStream(wave.toFile());
                 var line = AudioSystem.getSourceDataLine(stream.getFormat())) {
                line.open(stream.getFormat());
                line.start();
                byte[] buffer = new byte[2048];
                for (int received; scope == generation && voice && (test || enabled) && (received = stream.read(buffer)) != -1;) {
                    // Windows System.Speech returns signed 16-bit PCM.
                    for (int i = 0; i + 1 < received; i += 2) {
                        short sample = (short) ((buffer[i] & 255) | (buffer[i + 1] << 8));
                        int scaled = (int) (sample * volume);
                        buffer[i] = (byte) scaled;
                        buffer[i + 1] = (byte) (scaled >> 8);
                    }
                    line.write(buffer, 0, received);
                }
                if (scope != generation || !voice || !test && !enabled) return false;
                line.drain();
                return true;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.io.IOException | javax.sound.sampled.LineUnavailableException
                 | javax.sound.sampled.UnsupportedAudioFileException | IllegalArgumentException unavailable) {
            return false;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (wave != null) {
                try { java.nio.file.Files.deleteIfExists(wave); }
                catch (java.io.IOException ignored) { /* Temporary audio contains only operational text. */ }
            }
        }
    }

    private static boolean play(double volume) {
        var format = new AudioFormat(22050, 16, 1, true, false);
        var pcm = new byte[2 * 6615];
        for (int i = 0; i < pcm.length / 2; i++) {
            double t = i / 22050.0;
            double envelope = Math.min(1, t / 0.02) * Math.max(0, 1 - t / 0.30);
            int sample = (int) (Math.sin(Math.TAU * (t < 0.14 ? 587 : 784) * t) * envelope * 8000 * volume);
            pcm[2 * i] = (byte) sample;
            pcm[2 * i + 1] = (byte) (sample >> 8);
        }
        try (var line = AudioSystem.getSourceDataLine(format)) {
            line.open(format);
            line.start();
            line.write(pcm, 0, pcm.length);
            line.drain();
            return true;
        } catch (javax.sound.sampled.LineUnavailableException | IllegalArgumentException unavailable) {
            return false;
        }
    }

    @Override public void close() {
        switchWorkspace();
        audio.shutdownNow();
    }

    static final class ReadyTransitions {
        private static final int MAX_TRACKED = 4096;
        private final LinkedHashMap<UUID, Integer> seen = new LinkedHashMap<>(16, 0.75f, true);

        private java.time.Instant previousSnapshot;

        void reset() { seen.clear(); previousSnapshot = null; }

        List<ReadyChange> observe(List<Ticket> snapshot, java.time.Instant asOf) {
            var changed = new java.util.ArrayList<ReadyChange>();
            for (var ticket : snapshot) {
                if (ticket.server() == null) continue;
                var previous = seen.get(ticket.server().id());
                int ready = ticket.readyQuantity();
                // Handoff moves ready units out of the queue without undoing preparation.
                int prepared = ready + ticket.items().stream().mapToInt(Ticket.Item::handedOffQuantity).sum();
                boolean fullyReady = ticket.status() == Ticket.Status.READY;
                if (ticket.server().pickupProofRequired() && !fullyReady) {
                    seen.putIfAbsent(ticket.server().id(), 0);
                    continue;
                }
                seen.put(ticket.server().id(), previous == null ? prepared : Math.max(previous, prepared));
                if (ready == 0) continue;
                if (previous != null) {
                    int newlyReady = Math.min(ready, prepared - previous);
                    if (newlyReady > 0) changed.add(new ReadyChange(ticket, newlyReady));
                } else if (previousSnapshot != null) {
                    var occurred = fullyReady ? ticket.server().readyAt() : ticket.orderedAt().toInstant();
                    if (occurred != null && occurred.isAfter(previousSnapshot)) changed.add(new ReadyChange(ticket, ready));
                }
            }
            while (seen.size() > MAX_TRACKED) seen.pollFirstEntry();
            if (asOf != null && (previousSnapshot == null || asOf.isAfter(previousSnapshot))) previousSnapshot = asOf;
            return List.copyOf(changed);
        }
    }
}
