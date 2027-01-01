package dev.xd1137.playerkernel.viaproxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OfflinePlayerDataMigrationTest {
    private static final String PLAYER = "PKAlice";
    private static final UUID OFFLINE_ID = UUID.nameUUIDFromBytes(
            ("OfflinePlayer:" + PLAYER).getBytes(StandardCharsets.UTF_8));

    @TempDir
    Path temporary;

    @Test
    void replacesOnlyTheDestinationIdentityFileAndCommitRetainsSnapshot() throws Exception {
        final Path source = this.temporary.resolve("flushed-source.dat");
        final Path playerdata = Files.createDirectory(this.temporary.resolve("playerdata"));
        final Path unrelated = playerdata.resolve("someone-else.dat");
        Files.writeString(unrelated, "untouched");
        final byte[] snapshot = snapshot(OFFLINE_ID, 3700);
        Files.write(source, snapshot);
        final Path target = playerdata.resolve(OFFLINE_ID + ".dat");
        Files.writeString(target, "destination login default");

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                source, playerdata, OFFLINE_ID, PLAYER);

        assertArrayEquals(snapshot, Files.readAllBytes(target));
        assertEquals("untouched", Files.readString(unrelated));
        assertEquals(OFFLINE_ID, migration.playerId());
        assertEquals(snapshot.length, migration.byteCount());
        assertEquals(3700, migration.dataVersion());
        assertEquals(64, migration.sha256().length());
        assertFalse(migration.isFinalized());
        assertOnlyTargetAndSourceExist(source, target, unrelated);

        migration.commit("test-target-attached");
        assertTrue(migration.isFinalized());
        migration.restore("must-not-roll-back-after-commit");
        migration.commit("idempotent");
        assertArrayEquals(snapshot, Files.readAllBytes(target));
    }

    @Test
    void preAttachmentRollbackRestoresPreviousDestinationBytes() throws Exception {
        final Path source = this.temporary.resolve("flushed.dat");
        final Path playerdata = Files.createDirectory(this.temporary.resolve("playerdata"));
        final Path target = playerdata.resolve(OFFLINE_ID + ".dat");
        final byte[] original = "old-destination-playerdata".getBytes(StandardCharsets.UTF_8);
        Files.write(target, original);
        Files.write(source, snapshot(OFFLINE_ID, 3465));

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                source, playerdata, OFFLINE_ID, PLAYER);
        assertFalse(Arrays.equals(original, Files.readAllBytes(target)));
        migration.restore("test-preparation-failed");
        migration.restore("duplicate-rollback-is-idempotent");

        assertArrayEquals(original, Files.readAllBytes(target));
        assertTrue(migration.isFinalized());
        assertOnlyTargetAndSourceExist(source, target);
    }

    @Test
    void preAttachmentRollbackDeletesFileThatDidNotExistBeforeMigration() throws Exception {
        final Path source = this.temporary.resolve("flushed.dat");
        final Path playerdata = Files.createDirectory(this.temporary.resolve("playerdata"));
        final Path target = playerdata.resolve(OFFLINE_ID + ".dat");
        Files.write(source, snapshot(OFFLINE_ID, 3700));

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                source, playerdata, OFFLINE_ID, PLAYER);
        assertTrue(Files.isRegularFile(target));
        migration.restore("test-cancelled-before-cut");

        assertFalse(Files.exists(target));
        assertOnlyTargetAndSourceExist(source);
    }

    @Test
    void lateDestinationSaveIsReconciledOnlyForTheStillOwnedRollback() throws Exception {
        final Path source = this.temporary.resolve("flushed.dat");
        final Path playerdata = Files.createDirectory(this.temporary.resolve("playerdata"));
        final Path target = playerdata.resolve(OFFLINE_ID + ".dat");
        Files.write(source, snapshot(OFFLINE_ID, 3700));

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                source, playerdata, OFFLINE_ID, PLAYER);
        migration.restore("test-cancelled-before-cut");
        assertFalse(Files.exists(target));

        // The destination briefly loaded the staged file and flushes its own
        // representation after the first rollback deleted it.
        final byte[] lateSave = "destination late playerdata save".getBytes(StandardCharsets.UTF_8);
        Files.write(target, lateSave);
        assertTrue(migration.reconcileRestored("test-late-target-save"));
        assertFalse(Files.exists(target));
        assertFalse(migration.reconcileRestored("test-already-reconciled"));

        final byte[] original = "original destination save".getBytes(StandardCharsets.UTF_8);
        Files.write(target, original);
        final OfflinePlayerDataMigration restoring = OfflinePlayerDataMigration.apply(
                source, playerdata, OFFLINE_ID, PLAYER);
        restoring.restore("test-preparation-failed");
        Files.write(target, lateSave);
        assertTrue(restoring.reconcileRestored("test-late-target-save"));
        assertArrayEquals(original, Files.readAllBytes(target));
        assertFalse(restoring.reconcileRestored("test-stable-rollback"));
        assertOnlyTargetAndSourceExist(source, target);
    }

    @Test
    void committedAndNewerAttemptsAreNeverModifiedByAnOldReconciler() throws Exception {
        final Path source = this.temporary.resolve("flushed.dat");
        final Path playerdata = Files.createDirectory(this.temporary.resolve("playerdata"));
        final Path target = playerdata.resolve(OFFLINE_ID + ".dat");
        final byte[] snapshot = snapshot(OFFLINE_ID, 3700);
        Files.write(source, snapshot);

        final OfflinePlayerDataMigration attached = OfflinePlayerDataMigration.apply(
                source, playerdata, OFFLINE_ID, PLAYER);
        attached.commit("test-target-attached");
        final byte[] serverSave = "destination continued after attachment".getBytes(StandardCharsets.UTF_8);
        Files.write(target, serverSave);
        assertFalse(attached.reconcileRestored("test-committed"));
        assertArrayEquals(serverSave, Files.readAllBytes(target));

        final OfflinePlayerDataMigration failed = OfflinePlayerDataMigration.apply(
                source, playerdata, OFFLINE_ID, PLAYER);
        failed.restore("test-preparation-failed");
        final OfflinePlayerDataMigration retry = OfflinePlayerDataMigration.apply(
                source, playerdata, OFFLINE_ID, PLAYER);
        assertFalse(failed.reconcileRestored("test-stale-transaction"));
        assertArrayEquals(snapshot, Files.readAllBytes(target));
        retry.restore("test-retry-aborted");
        assertArrayEquals(serverSave, Files.readAllBytes(target));
    }

    @Test
    void rejectsWrongOfflineIdentityWithoutChangingDestination() throws Exception {
        final Path source = this.temporary.resolve("other-player.dat");
        final Path playerdata = Files.createDirectory(this.temporary.resolve("playerdata"));
        final Path target = playerdata.resolve(OFFLINE_ID + ".dat");
        Files.writeString(target, "keep-me");
        final UUID someoneElse = UUID.nameUUIDFromBytes(
                "OfflinePlayer:SomebodyElse".getBytes(StandardCharsets.UTF_8));
        Files.write(source, snapshot(someoneElse, 3700));

        final OfflinePlayerDataMigration.SnapshotRejectedException refusal = assertThrows(
                OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(source, playerdata, OFFLINE_ID, PLAYER));
        assertTrue(refusal.getMessage().contains("UUID"));
        assertEquals("keep-me", Files.readString(target));
        assertOnlyTargetAndSourceExist(source, target);
    }

    @Test
    void rejectsCorruptUnsupportedAndNonFiniteSnapshotsWithoutChangingDestination() throws Exception {
        final Path playerdata = Files.createDirectory(this.temporary.resolve("playerdata"));
        final Path target = playerdata.resolve(OFFLINE_ID + ".dat");
        Files.writeString(target, "existing-state");
        final Path source = this.temporary.resolve("candidate.dat");

        Files.writeString(source, "not gzip at all");
        assertRejectedWithoutSideEffects(source, playerdata, target);

        final byte[] valid = snapshot(OFFLINE_ID, 3700);
        final byte[] corrupted = valid.clone();
        corrupted[corrupted.length - 6] ^= 0x5a;
        Files.write(source, corrupted);
        assertRejectedWithoutSideEffects(source, playerdata, target);

        Files.write(source, snapshot(OFFLINE_ID, 9999));
        final OfflinePlayerDataMigration.SnapshotRejectedException unsupported = assertThrows(
                OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(source, playerdata, OFFLINE_ID, PLAYER));
        assertTrue(unsupported.getMessage().contains("DataVersion 9999"));

        Files.write(source, snapshot(OFFLINE_ID, 3700, Double.NaN));
        final OfflinePlayerDataMigration.SnapshotRejectedException nonFinite = assertThrows(
                OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(source, playerdata, OFFLINE_ID, PLAYER));
        assertTrue(nonFinite.getMessage().contains("non-finite"));
        assertEquals("existing-state", Files.readString(target));
    }

    @Test
    void refusesMissingDirectoriesAndSymlinkedSources() throws Exception {
        final Path source = this.temporary.resolve("actual.dat");
        Files.write(source, snapshot(OFFLINE_ID, 3700));
        assertThrows(OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(source, this.temporary.resolve("missing"), OFFLINE_ID, PLAYER));

        final Path link = this.temporary.resolve("link.dat");
        try {
            Files.createSymbolicLink(link, source);
        } catch (final UnsupportedOperationException | IOException unavailable) {
            return;
        }
        assertThrows(OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(link, this.temporary, OFFLINE_ID, PLAYER));
    }

    private void assertRejectedWithoutSideEffects(final Path source, final Path playerdata, final Path target)
            throws Exception {
        assertThrows(OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(source, playerdata, OFFLINE_ID, PLAYER));
        assertEquals("existing-state", Files.readString(target));
        try (var entries = Files.list(playerdata)) {
            assertEquals(1, entries.count());
        }
    }

    private void assertOnlyTargetAndSourceExist(final Path... expected) throws IOException {
        final Path playerdata = this.temporary.resolve("playerdata");
        final long playerdataEntries;
        try (var entries = Files.list(playerdata)) {
            playerdataEntries = entries.count();
        }
        assertEquals(expected.length - 1L, playerdataEntries);
        for (final Path path : expected) {
            assertTrue(Files.exists(path), path.toString());
        }
    }

    static byte[] snapshot(final UUID uuid, final int dataVersion) throws IOException {
        return snapshot(uuid, dataVersion, 71.0);
    }

    static byte[] snapshot(final UUID uuid, final int dataVersion, final double positionY) throws IOException {
        final ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(new GZIPOutputStream(compressed))) {
            output.writeByte(10);
            output.writeUTF("");
            output.writeByte(3);
            output.writeUTF("DataVersion");
            output.writeInt(dataVersion);
            output.writeByte(11);
            output.writeUTF("UUID");
            output.writeInt(4);
            output.writeInt((int) (uuid.getMostSignificantBits() >>> 32));
            output.writeInt((int) uuid.getMostSignificantBits());
            output.writeInt((int) (uuid.getLeastSignificantBits() >>> 32));
            output.writeInt((int) uuid.getLeastSignificantBits());
            output.writeByte(9);
            output.writeUTF("Pos");
            output.writeByte(6);
            output.writeInt(3);
            output.writeDouble(166.5);
            output.writeDouble(positionY);
            output.writeDouble(96.0);
            output.writeByte(9);
            output.writeUTF("Rotation");
            output.writeByte(5);
            output.writeInt(2);
            output.writeFloat(16.6f);
            output.writeFloat(20.7f);
            output.writeByte(9);
            output.writeUTF("Motion");
            output.writeByte(6);
            output.writeInt(3);
            output.writeDouble(0.0);
            output.writeDouble(-0.0784);
            output.writeDouble(0.0);
            output.writeByte(1);
            output.writeUTF("OnGround");
            output.writeByte(1);
            output.writeByte(3);
            output.writeUTF("playerGameType");
            output.writeInt(0);
            output.writeByte(9);
            output.writeUTF("ActiveEffects");
            output.writeByte(0);
            output.writeInt(0);
            output.writeByte(9);
            output.writeUTF("Inventory");
            output.writeByte(10);
            output.writeInt(1);
            output.writeByte(1);
            output.writeUTF("Slot");
            output.writeByte(0);
            output.writeByte(8);
            output.writeUTF("id");
            output.writeUTF("minecraft:diamond_sword");
            output.writeByte(1);
            output.writeUTF("Count");
            output.writeByte(1);
            output.writeByte(0);
            output.writeByte(0);
        }
        return compressed.toByteArray();
    }
}
