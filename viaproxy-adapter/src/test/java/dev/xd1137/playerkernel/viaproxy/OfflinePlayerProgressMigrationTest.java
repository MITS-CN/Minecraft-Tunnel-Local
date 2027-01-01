package dev.xd1137.playerkernel.viaproxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OfflinePlayerProgressMigrationTest {
    private static final String PLAYER = "ProgressAlice";
    private static final UUID OFFLINE_ID = UUID.nameUUIDFromBytes(
            ("OfflinePlayer:" + PLAYER).getBytes(StandardCharsets.UTF_8));
    private static final byte[] STATS = (
            "{\n  \"DataVersion\": 3700,\n  \"stats\": {\n"
                    + "    \"minecraft:custom\": {\"play_time\": 18785, \"deaths\": 1, \"walk_one_cm\": 15131},\n"
                    + "    \"minecraft:picked_up\": {\"minecraft:dirt\": 12},\n"
                    + "    \"minecraft:mined\": {\"minecraft:oak_log\": 4}\n  }\n}\n")
            .getBytes(StandardCharsets.UTF_8);
    private static final byte[] ADVANCEMENTS = (
            "{\n  \"minecraft:story/root\": {\"criteria\": {\"crafting_table\": \"2027-01-01 16:37:59 +0800\"}, \"done\": true},\n"
                    + "  \"minecraft:story/upgrade_tools\": {\"criteria\": {\"stone_pickaxe\": \"2027-01-01 16:37:59 +0800\"}, \"done\": false},\n"
                    + "  \"minecraft:nether/root\": {\"criteria\": {}, \"done\": false},\n  \"DataVersion\": 3700\n}\n")
            .getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path temporary;

    @Test
    void optInProgressCopiesExactSourceBytesAndCommitsAsOneUnit() throws Exception {
        final Fixture fixture = fixture(true, true);
        final byte[] unrelated = "{\"stats\":\"another player\"}".getBytes(StandardCharsets.UTF_8);
        final Path unrelatedFile = fixture.targetStats.getParent().resolve("someone-else.json");
        Files.write(unrelatedFile, unrelated);

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);

        assertTrue(migration.includesPlayerProgress());
        assertFalse(migration.isFinalized());
        assertArrayEquals(fixture.sourceDataBytes, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(STATS, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(ADVANCEMENTS, Files.readAllBytes(fixture.targetAdvancements));
        assertArrayEquals(unrelated, Files.readAllBytes(unrelatedFile));
        assertEquals(0, temporaryFileCount(fixture.targetPlayerdata.getParent().getParent()));

        migration.commit("unit-target-attached");
        migration.commit("idempotent-second-commit");
        migration.restore("must-be-ignored-after-commit");
        assertTrue(migration.isFinalized());
        assertArrayEquals(fixture.sourceDataBytes, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(STATS, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(ADVANCEMENTS, Files.readAllBytes(fixture.targetAdvancements));
        assertEquals(0, temporaryFileCount(fixture.targetPlayerdata.getParent().getParent()));
    }

    @Test
    void defaultModeLeavesStatsAndAdvancementsCompletelyUntouched() throws Exception {
        final Fixture fixture = fixture(true, true);
        final byte[] oldStats = Files.readAllBytes(fixture.targetStats);
        final byte[] oldAdvancements = Files.readAllBytes(fixture.targetAdvancements);

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER);
        assertFalse(migration.includesPlayerProgress());
        migration.commit("unit-target-attached");

        assertArrayEquals(fixture.sourceDataBytes, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(oldStats, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(oldAdvancements, Files.readAllBytes(fixture.targetAdvancements));
        assertFalse(Files.exists(fixture.targetStats.getParent().resolve("brand-new.json")));
    }

    @Test
    void acceptsVerifiedProgressSchemaFromOlderSupportedVanillaRelease() throws Exception {
        final Fixture fixture = fixture(false, false);
        final byte[] olderStats = new String(STATS, StandardCharsets.UTF_8)
                .replace("\"DataVersion\": 3700", "\"DataVersion\": 3465")
                .getBytes(StandardCharsets.UTF_8);
        final byte[] olderAdvancements = new String(ADVANCEMENTS, StandardCharsets.UTF_8)
                .replace("\"DataVersion\": 3700", "\"DataVersion\": 3465")
                .getBytes(StandardCharsets.UTF_8);
        Files.write(fixture.sourceStats, olderStats);
        Files.write(fixture.sourceAdvancements, olderAdvancements);

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);

        assertArrayEquals(olderStats, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(olderAdvancements, Files.readAllBytes(fixture.targetAdvancements));
        migration.restore("unit-older-version-rollback");
        assertFalse(Files.exists(fixture.targetStats));
        assertFalse(Files.exists(fixture.targetAdvancements));
    }

    @Test
    void rollbackRestoresExactPreviousPlayerStatsAndAdvancements() throws Exception {
        final Fixture fixture = fixture(true, true);
        final byte[] oldData = Files.readAllBytes(fixture.targetData);
        final byte[] oldStats = Files.readAllBytes(fixture.targetStats);
        final byte[] oldAdvancements = Files.readAllBytes(fixture.targetAdvancements);

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);
        assertArrayEquals(STATS, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(ADVANCEMENTS, Files.readAllBytes(fixture.targetAdvancements));

        migration.restore("unit-preparation-failed");
        migration.commit("must-be-ignored-after-rollback");
        migration.restore("idempotent-second-restore");
        assertTrue(migration.isFinalized());
        assertArrayEquals(oldData, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(oldStats, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(oldAdvancements, Files.readAllBytes(fixture.targetAdvancements));
        assertEquals(0, temporaryFileCount(fixture.targetPlayerdata.getParent().getParent()));
    }

    @Test
    void rollbackDeletesProgressFilesThatDidNotExistBeforeMigration() throws Exception {
        final Fixture fixture = fixture(false, false);

        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);
        assertTrue(Files.exists(fixture.targetStats));
        assertTrue(Files.exists(fixture.targetAdvancements));
        migration.restore("unit-preparation-failed");

        assertFalse(Files.exists(fixture.targetData));
        assertFalse(Files.exists(fixture.targetStats));
        assertFalse(Files.exists(fixture.targetAdvancements));
        assertEquals(0, temporaryFileCount(fixture.targetPlayerdata.getParent().getParent()));
    }

    @Test
    void restoresAlreadyStagedStatsWhenAdvancementsCannotBeStaged() throws Exception {
        final Fixture fixture = fixture(true, true);
        final byte[] oldData = Files.readAllBytes(fixture.targetData);
        final byte[] oldStats = Files.readAllBytes(fixture.targetStats);
        final byte[] oldAdvancements = Files.readAllBytes(fixture.targetAdvancements);
        Files.delete(fixture.targetAdvancements);
        Files.createDirectory(fixture.targetAdvancements);

        assertThrows(OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(
                        fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true));

        assertArrayEquals(oldData, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(oldStats, Files.readAllBytes(fixture.targetStats));
        assertTrue(Files.isDirectory(fixture.targetAdvancements));
        assertEquals(0, temporaryFileCount(fixture.targetPlayerdata.getParent().getParent()));
    }

    @Test
    void lateDestinationSaveAfterRollbackIsReconciledWithoutTouchingAttachedState() throws Exception {
        final Fixture fixture = fixture(false, false);
        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);
        migration.restore("unit-preparation-failed");
        assertFalse(Files.exists(fixture.targetStats));
        assertFalse(Files.exists(fixture.targetAdvancements));

        // Simulate the rejected destination flushing its in-memory player just
        // after the first rollback completed.
        final byte[] lateStats = bytes("{\"late\":\"destination save\"}");
        final byte[] lateAdvancements = bytes("{\"late\":\"destination advancements\"}");
        Files.write(fixture.targetStats, lateStats);
        Files.write(fixture.targetAdvancements, lateAdvancements);

        assertTrue(migration.reconcileRestored("unit-late-target-save"));
        assertFalse(Files.exists(fixture.targetData));
        assertFalse(Files.exists(fixture.targetStats));
        assertFalse(Files.exists(fixture.targetAdvancements));
        assertFalse(migration.reconcileRestored("unit-already-reconciled"));

        final OfflinePlayerDataMigration attached = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);
        attached.commit("unit-target-attached");
        Files.write(fixture.targetStats, lateStats);
        Files.write(fixture.targetAdvancements, lateAdvancements);
        assertFalse(attached.reconcileRestored("unit-must-not-touch-committed"));
        assertArrayEquals(lateStats, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(lateAdvancements, Files.readAllBytes(fixture.targetAdvancements));
    }

    @Test
    void reconciliationRestoresPreviousProgressBytesAndSkipsAnUnchangedUnit() throws Exception {
        final Fixture fixture = fixture(true, true);
        final byte[] oldData = Files.readAllBytes(fixture.targetData);
        final byte[] oldStats = Files.readAllBytes(fixture.targetStats);
        final byte[] oldAdvancements = Files.readAllBytes(fixture.targetAdvancements);
        final OfflinePlayerDataMigration migration = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);
        migration.restore("unit-preparation-failed");

        Files.write(fixture.targetStats, bytes("{\"overwritten\":\"by late target save\"}"));
        assertTrue(migration.reconcileRestored("unit-late-target-save"));
        assertArrayEquals(oldData, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(oldStats, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(oldAdvancements, Files.readAllBytes(fixture.targetAdvancements));
        assertFalse(migration.reconcileRestored("unit-stable-rollback"));
        assertEquals(0, temporaryFileCount(fixture.targetPlayerdata.getParent().getParent()));
    }

    @Test
    void staleFailedTransactionCannotReconcileANewerAttemptsFiles() throws Exception {
        final Fixture fixture = fixture(false, false);
        final OfflinePlayerDataMigration failed = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);
        failed.restore("unit-preparation-failed");

        final OfflinePlayerDataMigration retry = OfflinePlayerDataMigration.apply(
                fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true);
        assertFalse(failed.reconcileRestored("unit-stale-late-target-save"));
        assertArrayEquals(fixture.sourceDataBytes, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(STATS, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(ADVANCEMENTS, Files.readAllBytes(fixture.targetAdvancements));
        retry.restore("unit-retry-failed");
        assertFalse(Files.exists(fixture.targetData));
        assertFalse(Files.exists(fixture.targetStats));
        assertFalse(Files.exists(fixture.targetAdvancements));
    }

    @Test
    void rejectsMissingProgressSnapshotsBeforeTouchingDestination() throws Exception {
        final Fixture fixture = fixture(true, true);
        final byte[] oldData = Files.readAllBytes(fixture.targetData);
        final byte[] oldStats = Files.readAllBytes(fixture.targetStats);
        final byte[] oldAdvancements = Files.readAllBytes(fixture.targetAdvancements);

        Files.delete(fixture.sourceAdvancements);
        assertThrows(OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(
                        fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true));
        assertArrayEquals(oldData, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(oldStats, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(oldAdvancements, Files.readAllBytes(fixture.targetAdvancements));

        Files.write(fixture.sourceAdvancements, ADVANCEMENTS);
        Files.delete(fixture.sourceStats);
        assertThrows(OfflinePlayerDataMigration.SnapshotRejectedException.class,
                () -> OfflinePlayerDataMigration.apply(
                        fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true));
        assertArrayEquals(oldData, Files.readAllBytes(fixture.targetData));
        assertArrayEquals(oldStats, Files.readAllBytes(fixture.targetStats));
        assertArrayEquals(oldAdvancements, Files.readAllBytes(fixture.targetAdvancements));
    }

    @Test
    void rejectsMalformedOrUnsupportedStatsWithoutAnyDestinationWrite() throws Exception {
        final byte[] tooLarge = new byte[4 * 1024 * 1024 + 1];
        Arrays.fill(tooLarge, (byte) ' ');
        final List<byte[]> invalid = List.of(
                bytes(""),
                new byte[]{'{', (byte) 0xC3, (byte) 0x28, '}'},
                bytes("{\"stats\":{},\"DataVersion\":3701,\"DataVersion\":3700}"),
                bytes("{\"stats\":{},\"DataVersion\":3700} trailing"),
                bytes("{\"stats\":{\"minecraft:custom\":{\"play_time\":1.0}},\"DataVersion\":3700}"),
                bytes("{\"stats\":{\"minecraft:custom\":{\"play_time\":-1}},\"DataVersion\":3700}"),
                bytes("{\"stats\":{\"minecraft:custom\":{\"play_time\":9223372036854775808}},\"DataVersion\":3700}"),
                bytes("{\"stats\":{\"minecraft:custom\":{\"play_time\":\"1\"}},\"DataVersion\":3700}"),
                bytes("{\"stats\":{\"minecraft:custom\":{\"play_time\":1,\"play_time\":2}},\"DataVersion\":3700}"),
                bytes("{\"stats\":[],\"DataVersion\":3700}"),
                bytes("{\"stats\":{},\"DataVersion\":3701}"),
                bytes("{\"stats\":{}}"),
                bytes("{\"stats\":{\"minecraft:custom\":{\"play_time\":1}},\"DataVersion\":3700,}"),
                bytes("{\"stats\":{\"minecraft:custom\":{\"play_time\":1e2}},\"DataVersion\":3700}"),
                tooLarge);
        for (int index = 0; index < invalid.size(); index++) {
            final Fixture fixture = fixtureIn(this.temporary.resolve("stats-" + index), false, false);
            Files.write(fixture.sourceStats, invalid.get(index));
            final OfflinePlayerDataMigration.SnapshotRejectedException failure = assertThrows(
                    OfflinePlayerDataMigration.SnapshotRejectedException.class,
                    () -> OfflinePlayerDataMigration.apply(
                            fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true),
                    "invalid stats case " + index);
            assertTrue(failure.getMessage() != null && !failure.getMessage().isBlank());
            assertFalse(Files.exists(fixture.targetData), "invalid stats case " + index);
            assertFalse(Files.exists(fixture.targetStats), "invalid stats case " + index);
            assertFalse(Files.exists(fixture.targetAdvancements), "invalid stats case " + index);
        }
    }

    @Test
    void rejectsMalformedAdvancementsWithoutAnyDestinationWrite() throws Exception {
        final List<byte[]> invalid = List.of(
                bytes("[]"),
                bytes("{}"),
                bytes("{\"DataVersion\":3701}"),
                bytes("{\"DataVersion\":\"3700\"}"),
                bytes("{\"DataVersion\":3466}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":[]}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"done\":true}}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":[],\"done\":true}}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":{\"x\":1},\"done\":true}}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":{\"x\":\"\"},\"done\":true}}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":{\"x\":\"   \"},\"done\":true}}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":{},\"done\":\"true\"}}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":{},\"done\":1}}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":{},\"done\":true,\"done\":false}}"),
                bytes("{\"DataVersion\":3700,\"\":{\"criteria\":{},\"done\":true}}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":{\"\":\"2027-01-01 16:37:59 +0800\"},\"done\":true}}"),
                bytes("{\"DataVersion\":3700,\"x\":" + "[".repeat(70) + "0" + "]".repeat(70) + "}"),
                bytes("{\"DataVersion\":3700,\"minecraft:story/root\":{\"criteria\":{},\"done\":true,}}"));
        for (int index = 0; index < invalid.size(); index++) {
            final Fixture fixture = fixtureIn(this.temporary.resolve("adv-" + index), false, false);
            Files.write(fixture.sourceAdvancements, invalid.get(index));
            assertThrows(OfflinePlayerDataMigration.SnapshotRejectedException.class,
                    () -> OfflinePlayerDataMigration.apply(
                            fixture.sourceData, fixture.targetPlayerdata, OFFLINE_ID, PLAYER, true),
                    "invalid advancements case " + index);
            assertFalse(Files.exists(fixture.targetData), "invalid advancements case " + index);
            assertFalse(Files.exists(fixture.targetStats), "invalid advancements case " + index);
            assertFalse(Files.exists(fixture.targetAdvancements), "invalid advancements case " + index);
        }
    }

    private static byte[] bytes(final String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private Fixture fixture(final boolean existingProgress, final boolean existingData) throws Exception {
        return fixtureIn(this.temporary.resolve("case"), existingProgress, existingData);
    }

    private static Fixture fixtureIn(
            final Path root,
            final boolean existingProgress,
            final boolean existingData
    ) throws Exception {
        final Path sourcePlayerdata = Files.createDirectories(root.resolve("source/world/playerdata"));
        final Path targetPlayerdata = Files.createDirectories(root.resolve("target/world/playerdata"));
        final Path sourceStatsDir = Files.createDirectories(root.resolve("source/world/stats"));
        final Path sourceAdvancementsDir = Files.createDirectories(root.resolve("source/world/advancements"));
        final Path sourceData = sourcePlayerdata.resolve(OFFLINE_ID + ".dat");
        final byte[] sourceDataBytes = OfflinePlayerDataMigrationTest.snapshot(OFFLINE_ID, 3700);
        Files.write(sourceData, sourceDataBytes);
        Files.write(sourceStatsDir.resolve(OFFLINE_ID + ".json"), STATS);
        Files.write(sourceAdvancementsDir.resolve(OFFLINE_ID + ".json"), ADVANCEMENTS);

        final Path targetData = targetPlayerdata.resolve(OFFLINE_ID + ".dat");
        final Path targetStats = targetPlayerdata.getParent().resolve("stats").resolve(OFFLINE_ID + ".json");
        final Path targetAdvancements = targetPlayerdata.getParent().resolve("advancements")
                .resolve(OFFLINE_ID + ".json");
        if (existingData) {
            Files.write(targetData, OfflinePlayerDataMigrationTest.snapshot(OFFLINE_ID, 3465, 72.0));
        }
        if (existingProgress) {
            Files.createDirectories(targetStats.getParent());
            Files.createDirectories(targetAdvancements.getParent());
            Files.writeString(targetStats,
                    "{ \"DataVersion\": 3465, \"stats\": {\"minecraft:custom\": {\"play_time\": 3}} }");
            Files.writeString(targetAdvancements,
                    "{ \"DataVersion\": 3465, \"minecraft:story/root\": {\"criteria\": "
                            + "{\"crafting_table\": \"2026-12-31 12:00:00 +0800\"}, \"done\": true} }");
        }
        return new Fixture(sourceData, sourceDataBytes,
                sourceStatsDir.resolve(OFFLINE_ID + ".json"),
                sourceAdvancementsDir.resolve(OFFLINE_ID + ".json"),
                targetPlayerdata, targetData, targetStats, targetAdvancements);
    }

    private static long temporaryFileCount(final Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().contains(".tmp"))
                    .count();
        }
    }

    private record Fixture(
            Path sourceData,
            byte[] sourceDataBytes,
            Path sourceStats,
            Path sourceAdvancements,
            Path targetPlayerdata,
            Path targetData,
            Path targetStats,
            Path targetAdvancements
    ) {
    }
}
