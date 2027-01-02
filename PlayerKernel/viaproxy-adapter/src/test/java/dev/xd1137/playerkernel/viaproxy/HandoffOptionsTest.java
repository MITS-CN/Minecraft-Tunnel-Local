package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.handoff.HandoffException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HandoffOptionsTest {
    @Test
    void defaultPolicyIsFailClosed() {
        assertFalse(HandoffOptions.safeDefaults().allowUnsafePlayerStateDiscard());
        final HandoffException refusal = assertThrows(HandoffException.class,
                () -> ViaProxyHandoffDriver.requireSupportedPlayerStatePolicy(HandoffOptions.safeDefaults()));
        assertEquals(HandoffException.Reason.UNSUPPORTED_PLAYER_STATE, refusal.reason());
        assertTrue(refusal.getMessage().contains("inventory, equipment, experience, game mode, effects"));
        assertTrue(refusal.getMessage().contains(HandoffOptions.UNSAFE_PLAYER_STATE_DISCARD_PROPERTY));
    }

    @Test
    void onlyExplicitDisposableSessionPolicyAllowsTheKnownStateLoss() {
        final HandoffOptions explicit = HandoffOptions.unsafePlayerStateDiscard();
        assertTrue(explicit.allowUnsafePlayerStateDiscard());
        assertDoesNotThrow(() -> ViaProxyHandoffDriver.requireSupportedPlayerStatePolicy(explicit));
    }

    @Test
    void propertyRequiresLiteralTrueAndNeverOptsInByAccident() {
        assertTrue(HandoffOptions.fromProperty("true").allowUnsafePlayerStateDiscard());
        assertTrue(HandoffOptions.fromProperty(" TRUE ").allowUnsafePlayerStateDiscard());
        for (final String unsafeValue : new String[]{null, "", "false", "1", "yes", "on", "unsafetrue"}) {
            assertFalse(HandoffOptions.fromProperty(unsafeValue).allowUnsafePlayerStateDiscard(), unsafeValue);
        }
    }

    @Test
    void explicitOfflineSnapshotModeRequiresBothPathsAndAllowsHandoff() {
        final HandoffOptions options = HandoffOptions.fromProperties(Map.of(
                HandoffOptions.PLAYER_STATE_MODE_PROPERTY, " Offline-File-Snapshot ",
                HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "fixtures/flushed.dat",
                HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "backend/world/playerdata"
        )::get);
        assertFalse(options.allowUnsafePlayerStateDiscard());
        assertTrue(options.usesOfflineFileSnapshot());
        assertTrue(options.permitsHandoff());
        assertEquals("OFFLINE_FILE_SNAPSHOT", HandoffOptions.policyName(options));
        assertEquals(Path.of("fixtures/flushed.dat").toAbsolutePath().normalize(), options.sourcePlayerData());
        assertEquals(Path.of("backend/world/playerdata").toAbsolutePath().normalize(),
                options.targetPlayerDataDirectory());
        assertDoesNotThrow(() -> ViaProxyHandoffDriver.requireSupportedPlayerStatePolicy(options));
    }

    @Test
    void incompleteOrUnknownMigrationConfigurationFailsClosed() {
        for (final HandoffOptions options : new HandoffOptions[]{
                HandoffOptions.fromProperties(Map.of(
                        HandoffOptions.PLAYER_STATE_MODE_PROPERTY, HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE,
                        HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "only-source.dat")::get),
                HandoffOptions.fromProperties(Map.of(
                        HandoffOptions.PLAYER_STATE_MODE_PROPERTY, HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE,
                        HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "only-target")::get),
                HandoffOptions.fromProperties(Map.of(
                        HandoffOptions.PLAYER_STATE_MODE_PROPERTY, "copy-somehow",
                        HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "source.dat",
                        HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "target")::get),
                HandoffOptions.fromProperties(Map.of(
                        HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "source.dat",
                        HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "target")::get)
        }) {
            assertFalse(options.permitsHandoff());
            assertFalse(options.usesOfflineFileSnapshot());
            assertNull(options.sourcePlayerData());
            assertEquals("REFUSE_UNVERIFIED_MIGRATION", HandoffOptions.policyName(options));
            final HandoffException refusal = assertThrows(HandoffException.class,
                    () -> ViaProxyHandoffDriver.requireSupportedPlayerStatePolicy(options));
            assertEquals(HandoffException.Reason.UNSUPPORTED_PLAYER_STATE, refusal.reason());
            assertTrue(refusal.getMessage().contains(HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE));
        }
    }

    @Test
    void discardAndSnapshotAreMutuallyExclusivePolicies() {
        final HandoffOptions discard = HandoffOptions.fromProperties(Map.of(
                HandoffOptions.UNSAFE_PLAYER_STATE_DISCARD_PROPERTY, "true",
                HandoffOptions.PLAYER_STATE_MODE_PROPERTY, HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE,
                HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "source.dat",
                HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "target")::get);
        assertTrue(discard.allowUnsafePlayerStateDiscard());
        assertFalse(discard.usesOfflineFileSnapshot());
        assertThrows(IllegalArgumentException.class, () -> new HandoffOptions(
                true, Path.of("source.dat"), Path.of("target")));
        assertThrows(IllegalArgumentException.class, () -> new HandoffOptions(
                false, Path.of("source.dat"), null));
    }

    @Test
    void progressMigrationIsASeparateExplicitOptInOnTopOfOfflineSnapshotMode() {
        final HandoffOptions dataOnly = HandoffOptions.fromProperties(Map.of(
                HandoffOptions.PLAYER_STATE_MODE_PROPERTY, HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE,
                HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "source.dat",
                HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "target")::get);
        assertFalse(dataOnly.includePlayerProgress());
        assertEquals("OFFLINE_FILE_SNAPSHOT", HandoffOptions.policyName(dataOnly));

        final HandoffOptions withProgress = HandoffOptions.fromProperties(Map.of(
                HandoffOptions.PLAYER_STATE_MODE_PROPERTY, HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE,
                HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "source.dat",
                HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "target",
                HandoffOptions.INCLUDE_PLAYER_PROGRESS_PROPERTY, " TrUe ")::get);
        assertFalse(withProgress.allowUnsafePlayerStateDiscard());
        assertTrue(withProgress.usesOfflineFileSnapshot());
        assertTrue(withProgress.includePlayerProgress());
        assertTrue(withProgress.permitsHandoff());
        assertEquals("OFFLINE_FILE_SNAPSHOT_WITH_PROGRESS", HandoffOptions.policyName(withProgress));
        assertDoesNotThrow(() -> ViaProxyHandoffDriver.requireSupportedPlayerStatePolicy(withProgress));

        assertTrue(HandoffOptions.offlineFileSnapshotWithProgress(
                Path.of("source.dat"), Path.of("target")).includePlayerProgress());
        assertFalse(HandoffOptions.offlineFileSnapshot(
                Path.of("source.dat"), Path.of("target")).includePlayerProgress());
        assertThrows(IllegalArgumentException.class,
                () -> new HandoffOptions(false, null, null, true));
    }

    @Test
    void progressOptInNeverRescuesAmbiguousOrPartialConfiguration() {
        for (final String value : new String[]{"1", "yes", "on", "enabled", "tru"}) {
            final HandoffOptions options = HandoffOptions.fromProperties(Map.of(
                    HandoffOptions.PLAYER_STATE_MODE_PROPERTY, HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE,
                    HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "source.dat",
                    HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "target",
                    HandoffOptions.INCLUDE_PLAYER_PROGRESS_PROPERTY, value)::get);
            assertFalse(options.permitsHandoff(), value);
            assertEquals("REFUSE_UNVERIFIED_MIGRATION", HandoffOptions.policyName(options), value);
        }
        final HandoffOptions partial = HandoffOptions.fromProperties(Map.of(
                HandoffOptions.PLAYER_STATE_MODE_PROPERTY, HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE,
                HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "source.dat",
                HandoffOptions.INCLUDE_PLAYER_PROGRESS_PROPERTY, "true")::get);
        assertFalse(partial.permitsHandoff());
        assertFalse(partial.includePlayerProgress());
        final HandoffOptions discard = HandoffOptions.fromProperties(Map.of(
                HandoffOptions.UNSAFE_PLAYER_STATE_DISCARD_PROPERTY, "true",
                HandoffOptions.PLAYER_STATE_MODE_PROPERTY, HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE,
                HandoffOptions.SOURCE_PLAYER_DATA_PROPERTY, "source.dat",
                HandoffOptions.TARGET_PLAYER_DATA_DIR_PROPERTY, "target",
                HandoffOptions.INCLUDE_PLAYER_PROGRESS_PROPERTY, "true")::get);
        assertTrue(discard.allowUnsafePlayerStateDiscard());
        assertFalse(discard.usesOfflineFileSnapshot());
        assertFalse(discard.includePlayerProgress());
        assertEquals("UNSAFE_DISCARD_OPT_IN", HandoffOptions.policyName(discard));
    }

    @Test
    void disposableLobbyHandoffIsADistinctExplicitPolicy() {
        final HandoffOptions lobby = HandoffOptions.disposableLobbyHandoff();
        assertTrue(lobby.allowUnsafePlayerStateDiscard());
        assertTrue(lobby.allowOfflineIdentityFallback());
        assertFalse(lobby.usesOfflineFileSnapshot());
        assertTrue(lobby.permitsHandoff());
        assertEquals("DISPOSABLE_LOBBY_OFFLINE_IDENTITY", HandoffOptions.policyName(lobby));

        // Existing explicit policies and property opt-ins keep the stricter identity check.
        assertFalse(HandoffOptions.unsafePlayerStateDiscard().allowOfflineIdentityFallback());
        assertFalse(HandoffOptions.fromProperty("true").allowOfflineIdentityFallback());
        assertFalse(HandoffOptions.offlineFileSnapshot(
                Path.of("source.dat"), Path.of("target")).allowOfflineIdentityFallback());
        assertThrows(IllegalArgumentException.class,
                () -> new HandoffOptions(false, null, null, false, true));
    }
}
