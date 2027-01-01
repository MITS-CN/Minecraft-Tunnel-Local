package dev.xd1137.playerkernel.viaproxy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Optional companion transaction for vanilla JSON statistics and advancements.
 *
 * <p>These are separate files from a player's {@code .dat}. Only the standard
 * {@code world/stats/<uuid>.json} and {@code world/advancements/<uuid>.json}
 * layout is accepted. Both source files must exist and be complete, bounded,
 * valid UTF-8 JSON with the vanilla root structure. The caller owns commit or
 * restore of the returned transaction.</p>
 */
final class OfflinePlayerProgressMigration {
    static final int MAX_STATS_BYTES = 4 * 1024 * 1024;
    static final int MAX_ADVANCEMENTS_BYTES = 16 * 1024 * 1024;
    private static final int MAX_PREVIOUS_BYTES = MAX_ADVANCEMENTS_BYTES;
    private static final int MAX_JSON_DEPTH = 64;
    private static final int MAX_JSON_NODES = 1_000_000;
    private static final String TEMP_PREFIX = ".pk-progress-";
    private static final Map<Path, Generation> OWNERS = new ConcurrentHashMap<>();

    private enum Outcome { PENDING, COMMITTED, RESTORED }
    private static final class Generation { private long value; }

    private final Path ownershipKey;
    private final Generation owner;
    private final long generation;
    private final List<Artifact> artifacts;
    private final String playerName;
    private final AtomicReference<Outcome> outcome = new AtomicReference<>(Outcome.PENDING);

    private OfflinePlayerProgressMigration(
            final Path ownershipKey,
            final Generation owner,
            final long generation,
            final List<Artifact> artifacts,
            final String playerName
    ) {
        this.ownershipKey = ownershipKey;
        this.owner = owner;
        this.generation = generation;
        this.artifacts = List.copyOf(artifacts);
        this.playerName = playerName;
    }

    static OfflinePlayerProgressMigration apply(
            final Path sourcePlayerData,
            final Path targetPlayerDataDirectory,
            final UUID expectedOfflineId,
            final String playerName
    ) throws IOException {
        final Path source = sourcePlayerData.toAbsolutePath().normalize();
        final Path target = targetPlayerDataDirectory.toAbsolutePath().normalize();
        final Path sourcePlayerDataDir = source.getParent();
        final Path sourceWorld = sourcePlayerDataDir == null ? null : sourcePlayerDataDir.getParent();
        final Path targetWorld = target.getParent();
        if (sourcePlayerDataDir == null || sourceWorld == null
                || !"playerdata".equals(String.valueOf(sourcePlayerDataDir.getFileName()))) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                    "progress snapshot requires a source under world/playerdata");
        }
        if (targetWorld == null || !"playerdata".equals(String.valueOf(target.getFileName()))) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                    "progress snapshot requires a target world/playerdata directory");
        }
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                    "destination playerdata directory does not exist");
        }

        final String fileName = expectedOfflineId + ".json";
        final Path sourceStats = sourceWorld.resolve("stats").resolve(fileName);
        final Path sourceAdvancements = sourceWorld.resolve("advancements").resolve(fileName);
        final byte[] stats = readSource(sourceStats, MAX_STATS_BYTES, "stats");
        final byte[] advancements = readSource(sourceAdvancements, MAX_ADVANCEMENTS_BYTES, "advancements");
        validateStats(stats);
        validateAdvancements(advancements);

        final Path ownershipKey = target.resolve(fileName);
        final Generation owner = OWNERS.computeIfAbsent(ownershipKey, ignored -> new Generation());
        synchronized (owner) {
            final long generation = nextGeneration(owner);
            final Path statsDirectory = ensureDirectory(targetWorld.resolve("stats"), "target stats");
            final Path advancementsDirectory =
                    ensureDirectory(targetWorld.resolve("advancements"), "target advancements");
            final List<Artifact> staged = new ArrayList<>();
            try {
                staged.add(stage("stats", "stats/" + fileName, statsDirectory.resolve(fileName), stats));
                staged.add(stage("advancements", "advancements/" + fileName,
                        advancementsDirectory.resolve(fileName), advancements));
            } catch (final IOException | RuntimeException failure) {
                final OfflinePlayerProgressMigration partial = new OfflinePlayerProgressMigration(
                        ownershipKey, owner, generation, staged, playerName);
                partial.restore("staging-failed");
                throw failure;
            }
            final OfflinePlayerProgressMigration migration = new OfflinePlayerProgressMigration(
                    ownershipKey, owner, generation, staged, playerName);
            staged.forEach(migration::logStaged);
            return migration;
        }
    }

    void commit(final String reason) {
        if (this.outcome.compareAndSet(Outcome.PENDING, Outcome.COMMITTED)) {
            for (final Artifact artifact : this.artifacts) {
                PlayerKernelLog.plugin("PLAYER_PROGRESS_SNAPSHOT_COMMITTED",
                        "player=" + this.playerName + " kind=" + artifact.kind + " file=" + artifact.relative
                                + " reason=" + reason + " sha256=" + artifact.sha256);
            }
        }
    }

    void restore(final String reason) {
        if (!this.outcome.compareAndSet(Outcome.PENDING, Outcome.RESTORED)) {
            return;
        }
        synchronized (this.owner) {
            if (ownsFiles()) {
                restoreOwned(reason, false);
            }
        }
    }

    /**
     * Re-applies a pre-attachment rollback after the destination server had a
     * chance to flush its late logout save. Only the still-current failed
     * transaction may touch the files, and already-restored artifacts are not
     * rewritten. Returns whether any artifact needed reconciliation.
     */
    boolean reconcileRestored(final String reason) {
        if (this.outcome.get() != Outcome.RESTORED) {
            return false;
        }
        synchronized (this.owner) {
            if (!ownsFiles() || this.outcome.get() != Outcome.RESTORED) {
                return false;
            }
            return restoreOwned(reason, true);
        }
    }

    private boolean ownsFiles() {
        return OWNERS.get(this.ownershipKey) == this.owner && generationOf(this.owner) == this.generation;
    }

    private static long generationOf(final Generation owner) {
        return owner.value;
    }

    private static long nextGeneration(final Generation owner) {
        return ++owner.value;
    }

    private boolean restoreOwned(final String reason, final boolean onlyDirty) {
        boolean changed = false;
        for (int index = this.artifacts.size() - 1; index >= 0; index--) {
            final Artifact artifact = this.artifacts.get(index);
            try {
                if (onlyDirty && isAlreadyRestored(artifact)) {
                    continue;
                }
                if (artifact.existed) {
                    replaceAtomically(artifact.previous, artifact.target);
                } else {
                    Files.deleteIfExists(artifact.target);
                }
                changed = true;
                PlayerKernelLog.plugin(onlyDirty ? "PLAYER_PROGRESS_SNAPSHOT_RECONCILED"
                                : "PLAYER_PROGRESS_SNAPSHOT_RESTORED",
                        "player=" + this.playerName + " kind=" + artifact.kind + " file=" + artifact.relative
                                + " reason=" + reason + " restoredExisting=" + artifact.existed);
            } catch (final IOException | RuntimeException error) {
                PlayerKernelLog.plugin("PLAYER_PROGRESS_SNAPSHOT_ROLLBACK_FAILED",
                        "player=" + this.playerName + " kind=" + artifact.kind + " file=" + artifact.relative
                                + " reason=" + reason + " error=" + error);
            }
        }
        return changed;
    }

    private static boolean isAlreadyRestored(final Artifact artifact) throws IOException {
        final Path target = artifact.target;
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return !artifact.existed;
        }
        if (!artifact.existed || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                || Files.size(target) != artifact.previous.length) {
            return false;
        }
        return Arrays.equals(readBounded(target, MAX_PREVIOUS_BYTES, "restored destination " + artifact.kind),
                artifact.previous);
    }

    boolean isFinalized() {
        return this.outcome.get() != Outcome.PENDING;
    }

    private void logStaged(final Artifact artifact) {
        PlayerKernelLog.plugin("PLAYER_PROGRESS_SNAPSHOT_STAGED",
                "player=" + this.playerName + " kind=" + artifact.kind + " file=" + artifact.relative
                        + " bytes=" + artifact.bytes + " sha256=" + artifact.sha256
                        + " replacedExisting=" + artifact.existed);
    }

    private static byte[] readSource(final Path path, final int limit, final String kind) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                    "source " + kind + " snapshot is missing or not a regular non-symlink file");
        }
        return readBounded(path, limit, "source " + kind + " snapshot");
    }

    private static Path ensureDirectory(final Path directory, final String label) throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
                throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                        label + " path is not a real directory");
            }
        } else {
            Files.createDirectories(directory);
        }
        return directory;
    }

    private static Artifact stage(
            final String kind,
            final String relative,
            final Path target,
            final byte[] bytes
    ) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target))) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                    "destination " + kind + " path is not a regular non-symlink file");
        }
        final boolean existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        final byte[] previous = existed
                ? readBounded(target, MAX_PREVIOUS_BYTES, "existing destination " + kind) : null;
        final String sha256 = sha256(bytes);
        final Path temporary = writeTemporary(target.getParent(), bytes);
        try {
            moveReplacing(temporary, target);
        } catch (final IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (final IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        return new Artifact(kind, relative, target, previous, existed, bytes.length, sha256);
    }

    private static Path writeTemporary(final Path directory, final byte[] bytes) throws IOException {
        final Path temporary = Files.createTempFile(directory, TEMP_PREFIX, ".tmp");
        boolean written = false;
        try (FileChannel channel = FileChannel.open(
                temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            final ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
            written = true;
            return temporary;
        } finally {
            if (!written) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (final IOException ignored) {
                    // Preserve the original write error.
                }
            }
        }
    }

    private static void replaceAtomically(final byte[] bytes, final Path target) throws IOException {
        final Path temporary = writeTemporary(target.getParent(), bytes);
        try {
            moveReplacing(temporary, target);
        } catch (final IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (final IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void moveReplacing(final Path temporary, final Path target) throws IOException {
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException unsupported) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static byte[] readBounded(final Path path, final int limit, final String label) throws IOException {
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            final byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new OfflinePlayerDataMigration.SnapshotRejectedException(label + " exceeds " + limit + " bytes");
            }
            return bytes;
        }
    }

    private static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static void validateStats(final byte[] bytes) throws OfflinePlayerDataMigration.SnapshotRejectedException {
        final Map<String, Object> root = parseObject(bytes, "source stats snapshot");
        final long dataVersion = requireInteger(root.get("DataVersion"), "stats DataVersion");
        if (dataVersion < Integer.MIN_VALUE || dataVersion > Integer.MAX_VALUE
                || !OfflinePlayerDataMigration.SUPPORTED_DATA_VERSIONS.contains((int) dataVersion)) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                    "unsupported stats DataVersion " + dataVersion
                            + "; verified versions are " + OfflinePlayerDataMigration.SUPPORTED_DATA_VERSIONS);
        }
        final Map<String, Object> stats = requireObject(root.get("stats"), "stats.stats");
        for (final Map.Entry<String, Object> category : stats.entrySet()) {
            final Map<String, Object> counters = requireObject(category.getValue(), "stats." + category.getKey());
            for (final Map.Entry<String, Object> counter : counters.entrySet()) {
                final long value = requireInteger(counter.getValue(), "stats." + category.getKey() + "." + counter.getKey());
                if (value < 0) {
                    throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                            "stats counters must be non-negative integers");
                }
            }
        }
    }

    private static void validateAdvancements(final byte[] bytes)
            throws OfflinePlayerDataMigration.SnapshotRejectedException {
        final Map<String, Object> root = parseObject(bytes, "source advancements snapshot");
        final long dataVersion = requireInteger(root.get("DataVersion"), "advancements DataVersion");
        if (dataVersion < Integer.MIN_VALUE || dataVersion > Integer.MAX_VALUE
                || !OfflinePlayerDataMigration.SUPPORTED_DATA_VERSIONS.contains((int) dataVersion)) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                    "unsupported advancements DataVersion " + dataVersion
                            + "; verified versions are " + OfflinePlayerDataMigration.SUPPORTED_DATA_VERSIONS);
        }
        for (final Map.Entry<String, Object> advancement : root.entrySet()) {
            // Vanilla writes its DataVersion alongside the per-advancement entries.
            if ("DataVersion".equals(advancement.getKey())) {
                continue;
            }
            if (advancement.getKey().isEmpty()) {
                throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                        "advancement identifiers must not be empty");
            }
            final Map<String, Object> entry = requireObject(advancement.getValue(),
                    "advancement " + advancement.getKey());
            final Map<String, Object> criteria = requireObject(entry.get("criteria"),
                    "advancement " + advancement.getKey() + ".criteria");
            for (final Map.Entry<String, Object> criterion : criteria.entrySet()) {
                if (criterion.getKey().isEmpty()) {
                    throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                            "advancement criterion names must not be empty");
                }
                // 1.20.1/1.20.4 vanilla serializes obtained progress as a formatted instant,
                // e.g. "2027-01-01 16:37:59 +0800"; unfinished criteria are absent.
                if (!(criterion.getValue() instanceof String timestamp) || timestamp.isBlank()) {
                    throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                            "advancement " + advancement.getKey() + ".criteria." + criterion.getKey()
                                    + " is not a non-blank timestamp string");
                }
            }
            if (!(entry.get("done") instanceof Boolean)) {
                throw new OfflinePlayerDataMigration.SnapshotRejectedException(
                        "advancement " + advancement.getKey() + ".done is not a boolean");
            }
        }
    }

    private static Map<String, Object> parseObject(final byte[] bytes, final String label)
            throws OfflinePlayerDataMigration.SnapshotRejectedException {
        final String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (final CharacterCodingException error) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(label + " is not valid UTF-8", error);
        }
        final Object root;
        try {
            root = new JsonReader(text).document();
        } catch (final IOException | RuntimeException error) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(label + " is not valid JSON: "
                    + error.getMessage(), error);
        }
        if (!(root instanceof Map<?, ?> map)) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(label + " root is not a JSON object");
        }
        @SuppressWarnings("unchecked")
        final Map<String, Object> object = (Map<String, Object>) map;
        return object;
    }

    private static Map<String, Object> requireObject(final Object value, final String field)
            throws OfflinePlayerDataMigration.SnapshotRejectedException {
        if (!(value instanceof Map<?, ?> map)) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(field + " is not a JSON object");
        }
        @SuppressWarnings("unchecked")
        final Map<String, Object> object = (Map<String, Object>) map;
        return object;
    }

    private static long requireInteger(final Object value, final String field)
            throws OfflinePlayerDataMigration.SnapshotRejectedException {
        if (!(value instanceof JsonNumber number)) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(field + " is not an integer");
        }
        try {
            return Long.parseLong(number.raw);
        } catch (final NumberFormatException error) {
            throw new OfflinePlayerDataMigration.SnapshotRejectedException(field + " is not an in-range integer", error);
        }
    }

    private record Artifact(
            String kind,
            String relative,
            Path target,
            byte[] previous,
            boolean existed,
            int bytes,
            String sha256
    ) {
    }

    private record JsonNumber(String raw) {
    }

    /** Strict RFC 8259 syntax reader for bounded vanilla progress files; no duplicate keys or trailing data. */
    private static final class JsonReader {
        private final String input;
        private int index;
        private int nodes;

        JsonReader(final String input) {
            this.input = input;
        }

        Object document() throws IOException {
            this.skipWhitespace();
            final Object value = this.value(0);
            this.skipWhitespace();
            if (this.index != this.input.length()) {
                throw this.error("trailing data");
            }
            return value;
        }

        private Object value(final int depth) throws IOException {
            if (depth > MAX_JSON_DEPTH) {
                throw this.error("nesting exceeds " + MAX_JSON_DEPTH);
            }
            if (++this.nodes > MAX_JSON_NODES) {
                throw this.error("value count exceeds " + MAX_JSON_NODES);
            }
            this.skipWhitespace();
            if (this.index >= this.input.length()) {
                throw this.error("unexpected end of input");
            }
            return switch (this.input.charAt(this.index)) {
                case '{' -> this.object(depth);
                case '[' -> this.array(depth);
                case '"' -> this.string();
                case 't' -> this.literal("true", Boolean.TRUE);
                case 'f' -> this.literal("false", Boolean.FALSE);
                case 'n' -> this.literal("null", null);
                default -> this.number();
            };
        }

        private Map<String, Object> object(final int depth) throws IOException {
            this.index++;
            this.skipWhitespace();
            final Map<String, Object> result = new LinkedHashMap<>();
            if (this.consume('}')) {
                return result;
            }
            while (true) {
                this.skipWhitespace();
                if (this.index >= this.input.length() || this.input.charAt(this.index) != '"') {
                    throw this.error("expected object key");
                }
                final String key = this.string();
                this.skipWhitespace();
                if (!this.consume(':')) {
                    throw this.error("expected ':'");
                }
                if (result.containsKey(key)) {
                    throw this.error("duplicate object key");
                }
                result.put(key, this.value(depth + 1));
                this.skipWhitespace();
                if (this.consume('}')) {
                    return result;
                }
                if (!this.consume(',')) {
                    throw this.error("expected ',' or '}'");
                }
            }
        }

        private List<Object> array(final int depth) throws IOException {
            this.index++;
            this.skipWhitespace();
            final List<Object> result = new ArrayList<>();
            if (this.consume(']')) {
                return result;
            }
            while (true) {
                result.add(this.value(depth + 1));
                this.skipWhitespace();
                if (this.consume(']')) {
                    return result;
                }
                if (!this.consume(',')) {
                    throw this.error("expected ',' or ']'");
                }
            }
        }

        private Object literal(final String text, final Object value) throws IOException {
            if (!this.input.startsWith(text, this.index)) {
                throw this.error("invalid literal");
            }
            this.index += text.length();
            return value;
        }

        private JsonNumber number() throws IOException {
            final int start = this.index;
            this.consume('-');
            if (this.index >= this.input.length()) {
                throw this.error("incomplete number");
            }
            if (this.input.charAt(this.index) == '0') {
                this.index++;
            } else if (this.digit(this.input.charAt(this.index))) {
                this.index++;
                while (this.index < this.input.length() && this.digit(this.input.charAt(this.index))) {
                    this.index++;
                }
            } else {
                throw this.error("expected value");
            }
            if (this.consume('.')) {
                this.requireDigits("fraction");
            }
            if (this.peek('e') || this.peek('E')) {
                this.index++;
                if (this.peek('+') || this.peek('-')) {
                    this.index++;
                }
                this.requireDigits("exponent");
            }
            return new JsonNumber(this.input.substring(start, this.index));
        }

        private void requireDigits(final String label) throws IOException {
            final int start = this.index;
            while (this.index < this.input.length() && this.digit(this.input.charAt(this.index))) {
                this.index++;
            }
            if (this.index == start) {
                throw this.error("missing digits in " + label);
            }
        }

        private String string() throws IOException {
            this.index++;
            final StringBuilder value = new StringBuilder();
            while (this.index < this.input.length()) {
                final char next = this.input.charAt(this.index++);
                if (next == '"') {
                    return value.toString();
                }
                if (next < 0x20) {
                    throw this.error("unescaped control character in string");
                }
                if (next != '\\') {
                    value.append(next);
                    continue;
                }
                if (this.index >= this.input.length()) {
                    throw this.error("incomplete string escape");
                }
                final char escape = this.input.charAt(this.index++);
                switch (escape) {
                    case '"', '\\', '/' -> value.append(escape);
                    case 'b' -> value.append('\b');
                    case 'f' -> value.append('\f');
                    case 'n' -> value.append('\n');
                    case 'r' -> value.append('\r');
                    case 't' -> value.append('\t');
                    case 'u' -> {
                        if (this.index + 4 > this.input.length()) {
                            throw this.error("incomplete unicode escape");
                        }
                        int code = 0;
                        for (int digit = 0; digit < 4; digit++) {
                            final int hexadecimal = Character.digit(this.input.charAt(this.index++), 16);
                            if (hexadecimal < 0) {
                                throw this.error("invalid unicode escape");
                            }
                            code = (code << 4) | hexadecimal;
                        }
                        value.append((char) code);
                    }
                    default -> throw this.error("invalid string escape");
                }
            }
            throw this.error("unterminated string");
        }

        private boolean consume(final char expected) {
            if (this.index < this.input.length() && this.input.charAt(this.index) == expected) {
                this.index++;
                return true;
            }
            return false;
        }

        private boolean peek(final char expected) {
            return this.index < this.input.length() && this.input.charAt(this.index) == expected;
        }

        private boolean digit(final char value) {
            return value >= '0' && value <= '9';
        }

        private void skipWhitespace() {
            while (this.index < this.input.length()) {
                final char next = this.input.charAt(this.index);
                if (next != ' ' && next != '\t' && next != '\r' && next != '\n') {
                    return;
                }
                this.index++;
            }
        }

        private IOException error(final String message) {
            return new IOException(message + " at character " + this.index);
        }
    }
}
