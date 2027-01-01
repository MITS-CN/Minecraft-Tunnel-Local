package dev.xd1137.playerkernel.viaproxy;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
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
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

/**
 * Narrow, local-only migration of a flushed vanilla offline playerdata file.
 *
 * <p>This is intentionally not a general world serializer. It verifies that the
 * gzip-compressed NBT is bounded, structurally valid, belongs to the offline
 * identity being handed off and came from one of the Java versions exercised by
 * PlayerKernel. It then stages an exact byte copy for the destination UUID and
 * retains the previous destination bytes in memory so an unsuccessful
 * pre-attachment handoff can restore them.</p>
 */
final class OfflinePlayerDataMigration {
    static final int MAX_SNAPSHOT_BYTES = 8 * 1024 * 1024;
    static final int MAX_NBT_BYTES = 16 * 1024 * 1024;
    static final Set<Integer> SUPPORTED_DATA_VERSIONS = Set.of(3465, 3700);

    private static final int MAX_NBT_DEPTH = 64;
    private static final int MAX_NBT_NODES = 1_000_000;
    private static final String TEMP_PREFIX = ".pk-playerdata-";
    private static final Map<Path, Generation> OWNERS = new ConcurrentHashMap<>();

    private enum Outcome { PENDING, COMMITTED, RESTORED }
    private static final class Generation { private long value; }

    private final Path ownershipKey;
    private final Generation owner;
    private final long generation;
    private final Path target;
    private final byte[] previous;
    private final boolean targetExisted;
    private final UUID playerId;
    private final String playerName;
    private final int dataVersion;
    private final int byteCount;
    private final String sha256;
    private final OfflinePlayerProgressMigration progressMigration;
    private final AtomicReference<Outcome> outcome = new AtomicReference<>(Outcome.PENDING);

    private OfflinePlayerDataMigration(
            final Path ownershipKey,
            final Generation owner,
            final long generation,
            final Path target,
            final byte[] previous,
            final boolean targetExisted,
            final UUID playerId,
            final String playerName,
            final int dataVersion,
            final int byteCount,
            final String sha256,
            final OfflinePlayerProgressMigration progressMigration
    ) {
        this.ownershipKey = ownershipKey;
        this.owner = owner;
        this.generation = generation;
        this.target = target;
        this.previous = previous;
        this.targetExisted = targetExisted;
        this.playerId = playerId;
        this.playerName = playerName;
        this.dataVersion = dataVersion;
        this.byteCount = byteCount;
        this.sha256 = sha256;
        this.progressMigration = progressMigration;
    }

    /**
     * Validates the source and atomically replaces only the destination's
     * {@code <offline-uuid>.dat}. The caller owns {@link #commit(String)} or
     * {@link #restore(String)} and must finalize this transaction.
     */
    static OfflinePlayerDataMigration apply(
            final Path source,
            final Path targetDirectory,
            final UUID expectedOfflineId,
            final String playerName
    ) throws IOException, SnapshotRejectedException {
        return apply(source, targetDirectory, expectedOfflineId, playerName, false);
    }

    /**
     * Stages the player file and, only when requested, the companion vanilla
     * {@code stats/<uuid>.json} and {@code advancements/<uuid>.json} files from
     * the same source world as one rollback unit.
     */
    static OfflinePlayerDataMigration apply(
            final Path source,
            final Path targetDirectory,
            final UUID expectedOfflineId,
            final String playerName,
            final boolean includePlayerProgress
    ) throws IOException, SnapshotRejectedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(targetDirectory, "targetDirectory");
        Objects.requireNonNull(expectedOfflineId, "expectedOfflineId");
        Objects.requireNonNull(playerName, "playerName");
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new SnapshotRejectedException("source snapshot is not a regular non-symlink file");
        }
        final long sourceSize = Files.size(source);
        if (sourceSize <= 0 || sourceSize > MAX_SNAPSHOT_BYTES) {
            throw new SnapshotRejectedException("source snapshot size is outside 1.." + MAX_SNAPSHOT_BYTES + " bytes");
        }
        final byte[] snapshot = readBounded(source, MAX_SNAPSHOT_BYTES, "source snapshot");
        final ValidatedSnapshot validated = validate(snapshot, expectedOfflineId);
        if (!Files.isDirectory(targetDirectory)) {
            throw new SnapshotRejectedException("destination playerdata directory does not exist");
        }
        final Path normalizedDirectory = targetDirectory.toAbsolutePath().normalize();
        final Path target = normalizedDirectory.resolve(expectedOfflineId + ".dat");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target))) {
            throw new SnapshotRejectedException("destination playerdata path is not a regular non-symlink file");
        }
        final Path ownershipKey = target;
        final Generation owner = OWNERS.computeIfAbsent(ownershipKey, ignored -> new Generation());
        synchronized (owner) {
            final long generation = ++owner.value;
            final boolean existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            final byte[] previous = existed
                    ? readBounded(target, MAX_NBT_BYTES, "existing destination playerdata") : null;
            final String digest = sha256(snapshot);
            final OfflinePlayerProgressMigration progressMigration = includePlayerProgress
                    ? OfflinePlayerProgressMigration.apply(source, normalizedDirectory, expectedOfflineId, playerName)
                    : null;

            Path temporary = null;
            try {
                temporary = Files.createTempFile(normalizedDirectory, TEMP_PREFIX, ".tmp");
                try (FileChannel channel = FileChannel.open(
                        temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    final ByteBuffer bytes = ByteBuffer.wrap(snapshot);
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                    channel.force(true);
                }
                moveReplacing(temporary, target);
                temporary = null;
            } catch (final IOException | RuntimeException error) {
                deleteTemporary(temporary, error);
                if (progressMigration != null) {
                    progressMigration.restore("staging-failed");
                }
                throw error;
            }

            final OfflinePlayerDataMigration migration = new OfflinePlayerDataMigration(
                    ownershipKey, owner, generation,
                    target, previous, existed, expectedOfflineId, playerName, validated.dataVersion(),
                    snapshot.length, digest, progressMigration);
            PlayerKernelLog.plugin("PLAYER_STATE_SNAPSHOT_STAGED",
                    "player=" + playerName + " file=" + target.getFileName()
                            + " bytes=" + snapshot.length + " dataVersion=" + validated.dataVersion()
                            + " sha256=" + digest + " replacedExisting=" + existed);
            return migration;
        }
    }

    /** Marks the migrated file as owned by the successfully attached target. */
    void commit(final String reason) {
        if (this.outcome.compareAndSet(Outcome.PENDING, Outcome.COMMITTED)) {
            if (this.progressMigration != null) {
                this.progressMigration.commit(reason);
            }
            PlayerKernelLog.plugin("PLAYER_STATE_SNAPSHOT_COMMITTED",
                    "player=" + this.playerName + " file=" + this.target.getFileName()
                            + " reason=" + reason + " sha256=" + this.sha256);
        }
    }

    /**
     * Restores the destination to its exact pre-migration bytes (or removes the
     * file if it did not exist). Only valid before the target was attached.
     */
    void restore(final String reason) {
        if (!this.outcome.compareAndSet(Outcome.PENDING, Outcome.RESTORED)) {
            return;
        }
        synchronized (this.owner) {
            if (!ownsFiles()) {
                return;
            }
            try {
                restoreOwned(reason);
                PlayerKernelLog.plugin("PLAYER_STATE_SNAPSHOT_RESTORED",
                        "player=" + this.playerName + " file=" + this.target.getFileName()
                                + " reason=" + reason + " restoredExisting=" + this.targetExisted);
            } catch (final IOException | RuntimeException error) {
                PlayerKernelLog.plugin("PLAYER_STATE_SNAPSHOT_ROLLBACK_FAILED",
                        "player=" + this.playerName + " file=" + this.target.getFileName()
                                + " reason=" + reason + " error=" + error);
            }
        }
    }

    /**
     * The destination may persist its in-memory player immediately after the
     * attachment was abandoned, recreating files the first rollback removed.
     * Re-apply that rollback only while this transaction still owns the target
     * path and only for artifacts that actually changed after rollback.
     */
    boolean reconcileRestored(final String reason) {
        if (this.outcome.get() != Outcome.RESTORED) {
            return false;
        }
        synchronized (this.owner) {
            if (!ownsFiles() || this.outcome.get() != Outcome.RESTORED) {
                return false;
            }
            try {
                final boolean progressChanged = this.progressMigration != null
                        && this.progressMigration.reconcileRestored(reason);
                final boolean playerChanged;
                if (isAlreadyRestored()) {
                    playerChanged = false;
                } else {
                    if (this.targetExisted) {
                        replaceAtomically(this.previous, this.target);
                    } else {
                        Files.deleteIfExists(this.target);
                    }
                    playerChanged = true;
                    PlayerKernelLog.plugin("PLAYER_STATE_SNAPSHOT_RECONCILED",
                            "player=" + this.playerName + " file=" + this.target.getFileName()
                                    + " reason=" + reason + " restoredExisting=" + this.targetExisted);
                }
                return progressChanged || playerChanged;
            } catch (final IOException | RuntimeException error) {
                PlayerKernelLog.plugin("PLAYER_STATE_SNAPSHOT_ROLLBACK_FAILED",
                        "player=" + this.playerName + " file=" + this.target.getFileName()
                                + " reason=" + reason + " error=" + error);
                return false;
            }
        }
    }

    private boolean ownsFiles() {
        return OWNERS.get(this.ownershipKey) == this.owner && this.owner.value == this.generation;
    }

    private void restoreOwned(final String reason) throws IOException {
        if (this.progressMigration != null) {
            this.progressMigration.restore(reason);
        }
        if (this.targetExisted) {
            replaceAtomically(this.previous, this.target);
        } else {
            Files.deleteIfExists(this.target);
        }
    }

    private boolean isAlreadyRestored() throws IOException {
        if (!Files.exists(this.target, LinkOption.NOFOLLOW_LINKS)) {
            return !this.targetExisted;
        }
        if (!this.targetExisted || !Files.isRegularFile(this.target, LinkOption.NOFOLLOW_LINKS)
                || Files.size(this.target) != this.previous.length) {
            return false;
        }
        return Arrays.equals(readBounded(this.target, MAX_NBT_BYTES, "restored destination playerdata"),
                this.previous);
    }

    UUID playerId() {
        return this.playerId;
    }

    String sha256() {
        return this.sha256;
    }

    int byteCount() {
        return this.byteCount;
    }

    int dataVersion() {
        return this.dataVersion;
    }

    boolean isFinalized() {
        return this.outcome.get() != Outcome.PENDING;
    }

    boolean includesPlayerProgress() {
        return this.progressMigration != null;
    }

    private static void replaceAtomically(final byte[] bytes, final Path target) throws IOException {
        final Path directory = target.getParent();
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, TEMP_PREFIX, ".tmp");
            try (FileChannel channel = FileChannel.open(
                    temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                final ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            moveReplacing(temporary, target);
            temporary = null;
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (final IOException ignored) {
                    // The original failure is more important than a temp cleanup error.
                }
            }
        }
    }

    private static void moveReplacing(final Path temporary, final Path target) throws IOException {
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException unsupported) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTemporary(final Path temporary, final Throwable original) {
        if (temporary == null) {
            return;
        }
        try {
            Files.deleteIfExists(temporary);
        } catch (final IOException cleanupError) {
            original.addSuppressed(cleanupError);
        }
    }

    private static byte[] readBounded(final Path path, final int limit, final String label) throws IOException {
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            final byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new SnapshotRejectedException(label + " exceeds " + limit + " bytes");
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

    private static ValidatedSnapshot validate(final byte[] snapshot, final UUID expectedId)
            throws SnapshotRejectedException {
        final byte[] raw;
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(snapshot));
             InputStream bounded = gzip) {
            raw = bounded.readNBytes(MAX_NBT_BYTES + 1);
        } catch (final IOException error) {
            throw new SnapshotRejectedException("source snapshot is not valid gzip NBT", error);
        }
        if (raw.length == 0 || raw.length > MAX_NBT_BYTES) {
            throw new SnapshotRejectedException("decompressed snapshot size is outside 1.." + MAX_NBT_BYTES + " bytes");
        }
        final Object root;
        try {
            root = new NbtReader(raw).readRoot();
        } catch (final IOException | RuntimeException error) {
            throw new SnapshotRejectedException("source snapshot is not well-formed NBT", error);
        }
        final Map<?, ?> compound = requireMap(root, "root");
        final int dataVersion = requireInt(compound.get("DataVersion"), "DataVersion");
        if (!SUPPORTED_DATA_VERSIONS.contains(dataVersion)) {
            throw new SnapshotRejectedException("unsupported playerdata DataVersion " + dataVersion
                    + "; verified versions are " + SUPPORTED_DATA_VERSIONS);
        }
        requireVector(compound.get("Pos"), 3, "Pos");
        requireVector(compound.get("Rotation"), 2, "Rotation");
        requireVector(compound.get("Motion"), 3, "Motion");
        final Object rawUuid = compound.get("UUID");
        if (!(rawUuid instanceof int[] uuid) || uuid.length != 4) {
            throw new SnapshotRejectedException("playerdata UUID is missing or malformed");
        }
        final long most = ((long) uuid[0] << 32) | (uuid[1] & 0xffffffffL);
        final long least = ((long) uuid[2] << 32) | (uuid[3] & 0xffffffffL);
        if (!expectedId.equals(new UUID(most, least))) {
            throw new SnapshotRejectedException("source snapshot UUID does not match the offline handoff identity");
        }
        final Object inventory = compound.get("Inventory");
        if (inventory != null && !(inventory instanceof List<?>)) {
            throw new SnapshotRejectedException("playerdata Inventory is not an NBT list");
        }
        final Object effects = compound.get("ActiveEffects");
        if (effects != null && !(effects instanceof List<?>)) {
            throw new SnapshotRejectedException("playerdata ActiveEffects is not an NBT list");
        }
        final Object gameMode = compound.get("playerGameType");
        if (gameMode != null && !(gameMode instanceof Number)) {
            throw new SnapshotRejectedException("playerdata playerGameType is not numeric");
        }
        return new ValidatedSnapshot(dataVersion);
    }

    private static Map<?, ?> requireMap(final Object value, final String field) throws SnapshotRejectedException {
        if (!(value instanceof Map<?, ?> map)) {
            throw new SnapshotRejectedException("playerdata " + field + " is not a compound");
        }
        return map;
    }

    private static int requireInt(final Object value, final String field) throws SnapshotRejectedException {
        if (!(value instanceof Integer integer)) {
            throw new SnapshotRejectedException("playerdata " + field + " is not an int");
        }
        return integer;
    }

    private static void requireVector(final Object value, final int size, final String field)
            throws SnapshotRejectedException {
        if (!(value instanceof List<?> list) || list.size() != size) {
            throw new SnapshotRejectedException("playerdata " + field + " is not a " + size + "-element list");
        }
        for (final Object component : list) {
            if (!(component instanceof Number number)) {
                throw new SnapshotRejectedException("playerdata " + field + " contains a non-numeric component");
            }
            final double scalar = number.doubleValue();
            if (!Double.isFinite(scalar)) {
                throw new SnapshotRejectedException("playerdata " + field + " contains a non-finite component");
            }
        }
    }

    private record ValidatedSnapshot(int dataVersion) {
    }

    static final class SnapshotRejectedException extends IOException {
        SnapshotRejectedException(final String message) {
            super(message);
        }

        SnapshotRejectedException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    /** Minimal bounded network-NBT reader: no external NBT library is needed for validation. */
    private static final class NbtReader {
        private static final int MAX_COLLECTION_LENGTH = 16 * 1024 * 1024;

        private final DataInputStream input;
        private int nodes;

        NbtReader(final byte[] raw) {
            this.input = new DataInputStream(new ByteArrayInputStream(raw));
        }

        private Object readRoot() throws IOException {
            final int type = this.input.readUnsignedByte();
            if (type != 10) {
                throw new IOException("NBT root is not a compound");
            }
            final String name = this.input.readUTF();
            if (!name.isEmpty()) {
                throw new IOException("NBT root has unexpected name");
            }
            final Object root = this.readPayload(type, 0);
            if (this.input.read() != -1) {
                throw new EOFException("trailing bytes after NBT root");
            }
            return root;
        }

        private Object readPayload(final int type, final int depth) throws IOException {
            if (depth > MAX_NBT_DEPTH) {
                throw new IOException("NBT nesting exceeds " + MAX_NBT_DEPTH);
            }
            if (++this.nodes > MAX_NBT_NODES) {
                throw new IOException("NBT node count exceeds " + MAX_NBT_NODES);
            }
            return switch (type) {
                case 1 -> this.input.readByte();
                case 2 -> this.input.readShort();
                case 3 -> this.input.readInt();
                case 4 -> this.input.readLong();
                case 5 -> this.input.readFloat();
                case 6 -> this.input.readDouble();
                case 7 -> {
                    final int length = this.readLength();
                    final byte[] bytes = new byte[length];
                    this.input.readFully(bytes);
                    yield bytes;
                }
                case 8 -> this.input.readUTF();
                case 9 -> {
                    final int elementType = this.input.readUnsignedByte();
                    final int length = this.readLength();
                    if (length > 0 && (elementType == 0 || elementType > 12)) {
                        throw new IOException("invalid NBT list element type " + elementType);
                    }
                    final List<Object> list = new ArrayList<>(Math.min(length, 1024));
                    for (int index = 0; index < length; index++) {
                        list.add(this.readPayload(elementType, depth + 1));
                    }
                    yield list;
                }
                case 10 -> {
                    final Map<String, Object> compound = new LinkedHashMap<>();
                    final Set<String> names = new HashSet<>();
                    while (true) {
                        final int childType = this.input.readUnsignedByte();
                        if (childType == 0) {
                            break;
                        }
                        if (childType > 12) {
                            throw new IOException("invalid NBT tag type " + childType);
                        }
                        final String key = this.input.readUTF();
                        if (!names.add(key)) {
                            throw new IOException("duplicate NBT compound key " + key);
                        }
                        compound.put(key, this.readPayload(childType, depth + 1));
                    }
                    yield compound;
                }
                case 11 -> {
                    final int length = this.readLength();
                    final int[] values = new int[length];
                    for (int index = 0; index < length; index++) {
                        values[index] = this.input.readInt();
                    }
                    yield values;
                }
                case 12 -> {
                    final int length = this.readLength();
                    final long[] values = new long[length];
                    for (int index = 0; index < length; index++) {
                        values[index] = this.input.readLong();
                    }
                    yield values;
                }
                default -> throw new IOException("invalid NBT tag type " + type);
            };
        }

        private int readLength() throws IOException {
            final int length = this.input.readInt();
            if (length < 0 || length > MAX_COLLECTION_LENGTH) {
                throw new IOException("invalid NBT collection length " + length);
            }
            return length;
        }
    }
}
