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

    ReadyAlerts(String profile) {
        settings = Preferences.userNodeForPackage(ReadyAlerts.class).node("ready-alerts").node(profile);
        enabled = settings.getBoolean("enabled", true);
        sound = settings.getBoolean("sound", true);
        voice = settings.getBoolean("voice", false);
        volume = Math.clamp(settings.getDouble("volume", 0.6), 0, 1);
    }

    void switchWorkspace() {
        generation++;
        audio.getQueue().clear();
        transitions.reset();
    }

    void observe(List<Ticket> tickets, java.time.Instant asOf, boolean eligible, boolean waiter, Label notice) {
        var changed = transitions.observe(tickets, asOf).stream()
                .filter(change -> waiter || change.ticket().status() == Ticket.Status.READY).toList();
        if (!eligible || !enabled || changed.isEmpty()) return;
        notice.setText(changed.stream().map(ReadyChange::message)
                .collect(java.util.stream.Collectors.joining("\n")));
        if (sound || waiter && voice) changed.forEach(change ->
                enqueue(null, waiter ? change.speech() : null));
    }

    record ReadyChange(Ticket ticket, int portions) {
        String message() {
            if (ticket.status() == Ticket.Status.READY) return ticket.displayReference() + " is ready.";
            return "Order " + ticket.displayReference() + " \u2014 " + portionText();
        }

        String speech() {
            if (ticket.status() == Ticket.Status.READY) return announcement(ticket);
            return portionText() + " Check the service queue.";
        }

        private String portionText() {
            return portions + (portions == 1 ? " portion ready " : " portions ready ")
                    + (ticket.type() == Ticket.Type.TAKEAWAY ? "for collection." : "to serve.");
        }
    }

    void settings(Window owner) {
        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(owner);
        dialog.setTitle("Ready notifications");
        dialog.setHeaderText("Ready notifications");
        var active = new CheckBox("Enable notifications");
        active.setSelected(enabled);
        var chime = new CheckBox("Play chime");
        chime.setSelected(sound);
        var volumeLabel = new Label("Chime volume");
        var slider = new Slider(0, 1, volume);
        slider.setAccessibleText("Chime volume");
        volumeLabel.setLabelFor(slider);
        var speech = new CheckBox("Speak ready orders in the Waiter workspace");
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

    static String announcement(Ticket ticket) {
        String order = ticket.displayReference();
        String destination = ticket.destination();
        if (ticket.type() == Ticket.Type.DINE_IN && order.matches("#[0-9]{1,19}")
                && destination.matches("Table [0-9]{1,8}")) {
            return "Order number " + order.substring(1) + ", " + destination + ", ready for service.";
        }
        if (ticket.type() == Ticket.Type.TAKEAWAY && destination.matches("P-[0-9]{3,19}")) {
            return "Takeaway pickup P " + String.join(" ", destination.substring(2).split(""))
                    + ", ready for collection.";
        }
        return "An order is ready. Check the service queue.";
    }

    private void enqueue(Label testFeedback, String announcement) {
        long scope = generation;
        audio.execute(() -> {
            boolean test = testFeedback != null;
            if (scope != generation || !test && !enabled) return;
            boolean chimed = (test || sound) && play(volume);
            boolean speechRequested = windowsSpeech && voice && announcement != null;
            boolean spoken = speechRequested && scope == generation && voice && speak(announcement, scope, test);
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
        private record Progress(int prepared, boolean fullyReady) {}
        private final LinkedHashMap<UUID, Progress> seen = new LinkedHashMap<>(16, 0.75f, true);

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
                seen.put(ticket.server().id(), new Progress(previous == null ? prepared : Math.max(previous.prepared(), prepared),
                        fullyReady || previous != null && previous.fullyReady()));
                if (ready == 0) continue;
                if (previous != null) {
                    int newlyReady = Math.min(ready, prepared - previous.prepared());
                    if (newlyReady > 0 || fullyReady && !previous.fullyReady()) {
                        changed.add(new ReadyChange(ticket, Math.max(0, newlyReady)));
                    }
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
