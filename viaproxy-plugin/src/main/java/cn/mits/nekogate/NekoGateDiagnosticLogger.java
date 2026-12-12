package cn.mits.nekogate;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * File-only diagnostics for NekoGate. The active log is archived as ZIP on
 * clean shutdown, at size rotation, and on the next startup after an unclean exit.
 */
final class NekoGateDiagnosticLogger implements AutoCloseable {
    private static final long MAX_LOG_BYTES = 8L * 1024L * 1024L;
    private static final DateTimeFormatter ARCHIVE_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    private final Path directory;
    private final Path activeFile;
    private final boolean enabled;
    private BufferedWriter writer;
    private boolean closed;

    NekoGateDiagnosticLogger(Path dataDirectory) {
        this.directory = dataDirectory.resolve("logs");
        this.activeFile = this.directory.resolve("diagnostics-current.log");
        Properties config = new Properties();
        boolean configuredEnabled = false;
        try {
            Files.createDirectories(this.directory);
            Path configFile = dataDirectory.resolve("diagnostics.properties");
            if (Files.notExists(configFile)) {
                Files.writeString(configFile,
                        "# NekoGate diagnostic logging\n" +
                        "# Writes detailed errors to plugins/NekoGate/logs; never to the terminal.\n" +
                        "diagnostics.enabled=false\n",
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            }
            try (var reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
                config.load(reader);
            }
            configuredEnabled = Boolean.parseBoolean(config.getProperty("diagnostics.enabled", "false"));
        } catch (IOException | IllegalArgumentException ignored) {
            // Diagnostics must never prevent the proxy from starting.
            configuredEnabled = false;
        }
        this.enabled = configuredEnabled;
        if (!this.enabled) return;

        try {
            archiveExistingLog();
            this.writer = openWriter();
            log("INFO", "diagnostics.started", Map.of("archiveDirectory", this.directory.toString()), null);
        } catch (IOException ignored) {
            this.writer = null;
        }
    }

    boolean isEnabled() { return this.enabled; }

    synchronized void info(String event, Map<String, ?> context) {
        log("INFO", event, context, null);
    }

    synchronized void error(String event, Map<String, ?> context, Throwable error) {
        log("ERROR", event, context, error);
    }

    private synchronized void log(String level, String event, Map<String, ?> context, Throwable error) {
        if (!this.enabled || this.closed || this.writer == null) return;
        try {
            if (Files.exists(this.activeFile) && Files.size(this.activeFile) >= MAX_LOG_BYTES) {
                archiveCurrentLog();
                this.writer = openWriter();
            }
            this.writer.write("[" + Instant.now() + "] [" + level + "] " + safe(event));
            if (context != null) {
                for (Map.Entry<String, ?> entry : context.entrySet()) {
                    this.writer.write(" " + safe(entry.getKey()) + "=" + safe(String.valueOf(entry.getValue())));
                }
            }
            this.writer.newLine();
            if (error != null) {
                StringWriter stack = new StringWriter();
                error.printStackTrace(new PrintWriter(stack));
                this.writer.write(stack.toString());
                if (!stack.toString().endsWith("\n")) this.writer.newLine();
            }
            this.writer.flush();
        } catch (IOException ignored) {
            // Never fall back to stdout/stderr; diagnostics are intentionally file-only.
        }
    }

    private static String safe(String value) {
        return value == null ? "null" : value.replace('\r', ' ').replace('\n', ' ');
    }

    private BufferedWriter openWriter() throws IOException {
        return Files.newBufferedWriter(this.activeFile, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    private void archiveExistingLog() throws IOException {
        if (Files.exists(this.activeFile) && Files.size(this.activeFile) > 0) archiveCurrentLog();
        else Files.deleteIfExists(this.activeFile);
    }

    private void archiveCurrentLog() throws IOException {
        if (this.writer != null) {
            this.writer.flush();
            this.writer.close();
            this.writer = null;
        }
        if (Files.notExists(this.activeFile) || Files.size(this.activeFile) == 0) {
            Files.deleteIfExists(this.activeFile);
            return;
        }

        String archiveName = "diagnostics-" + ARCHIVE_TIME.format(Instant.now()) + ".zip";
        Path archive = this.directory.resolve(archiveName);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            zip.putNextEntry(new ZipEntry("diagnostics.log"));
            Files.copy(this.activeFile, zip);
            zip.closeEntry();
        } catch (IOException error) {
            Files.deleteIfExists(archive);
            if (Files.exists(this.activeFile)) this.writer = openWriter();
            throw error;
        }
        Files.deleteIfExists(this.activeFile);
        pruneArchives();
    }

    private void pruneArchives() throws IOException {
        final int maxArchives = 10;
        try (var files = Files.list(this.directory)) {
            var archives = files
                    .filter(path -> path.getFileName().toString().startsWith("diagnostics-")
                            && path.getFileName().toString().endsWith(".zip"))
                    .sorted((left, right) -> {
                        try {
                            return Files.getLastModifiedTime(right).compareTo(Files.getLastModifiedTime(left));
                        } catch (IOException error) {
                            return 0;
                        }
                    })
                    .toList();
            for (int i = maxArchives; i < archives.size(); i++) {
                Files.deleteIfExists(archives.get(i));
            }
        }
    }

    @Override
    public synchronized void close() {
        if (this.closed) return;
        this.closed = true;
        if (!this.enabled) return;
        try {
            if (this.writer != null) {
                this.writer.flush();
                this.writer.close();
                this.writer = null;
            }
            archiveCurrentLog();
        } catch (IOException ignored) {
            // Keep any unarchived log for recovery on the next startup.
        }
    }
}
