package br.com.dependsearch;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class ConsoleBeep {
    private static final int FREQUENCY = 880;
    private static final int PAUSE = 300;

    private ConsoleBeep() {}

    static void rootCompleted() {
        play(1, 1_000);
    }

    static void batchCompleted() {
        if (pause()) {
            play(3, 2_000);
        }
    }

    private static void play(int count, int duration) {
        Process process = null;
        try {
            process = new ProcessBuilder(command(count, duration))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) {
                return;
            }
        } catch (IOException | SecurityException unavailable) {
            // Tenta o sinal configurado no terminal.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }

        var console = System.console();
        if (console != null) {
            for (int i = 0; i < count; i++) {
                if (i > 0 && !pause()) {
                    return;
                }
                console.writer().print('\u0007');
                console.flush();
            }
        }
    }

    private static List<String> command(int count, int duration) {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        if (windows || System.getenv("WSL_DISTRO_NAME") != null || System.getenv("WSL_INTEROP") != null) {
            String tone = "[Console]::Beep(%d,%d)".formatted(FREQUENCY, duration);
            String sequence = String.join("; Start-Sleep -Milliseconds " + PAUSE + "; ",
                    java.util.Collections.nCopies(count, tone));
            return List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "$ErrorActionPreference = 'Stop'; " + sequence);
        }
        return List.of("beep", "-f", Integer.toString(FREQUENCY), "-l", Integer.toString(duration),
                "-r", Integer.toString(count), "-d", Integer.toString(PAUSE));
    }

    private static boolean pause() {
        try {
            Thread.sleep(PAUSE);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
