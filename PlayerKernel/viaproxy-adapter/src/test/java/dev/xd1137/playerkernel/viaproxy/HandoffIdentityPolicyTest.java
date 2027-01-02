package dev.xd1137.playerkernel.viaproxy;

import com.mojang.authlib.GameProfile;
import dev.xd1137.playerkernel.handoff.HandoffException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HandoffIdentityPolicyTest {
    private static UUID offlineId(final String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void authenticatedUuidIsRejectedByDefaultAndByLegacyDisposablePolicy() {
        final String name = "MITS_CN";
        final UUID authenticatedId = UUID.fromString("00000000-0000-4000-8000-000000000001");
        assertFalse(offlineId(name).equals(authenticatedId));
        final GameProfile authenticated = new GameProfile(authenticatedId, name);

        for (final HandoffOptions options : new HandoffOptions[]{
                HandoffOptions.safeDefaults(),
                HandoffOptions.unsafePlayerStateDiscard()
        }) {
            final HandoffException refusal = assertThrows(HandoffException.class,
                    () -> ViaProxyHandoffDriver.requireSupportedPrimaryIdentity(authenticated, options));
            assertEquals(HandoffException.Reason.UNSUPPORTED_IDENTITY, refusal.reason());
            assertTrue(refusal.getMessage().contains("only offline-mode primaries"));
        }
    }

    @Test
    void offlineUuidContinuesToBeAcceptedByAllPolicies() {
        final GameProfile offline = new GameProfile(offlineId("OfflinePlayer"), "OfflinePlayer");
        assertEquals("OfflinePlayer", ViaProxyHandoffDriver.requireSupportedPrimaryIdentity(
                offline, HandoffOptions.safeDefaults()));
        assertEquals("OfflinePlayer", ViaProxyHandoffDriver.requireSupportedPrimaryIdentity(
                offline, HandoffOptions.disposableLobbyHandoff()));
    }

    @Test
    void disposableLobbyExplicitlyUsesNameDerivedOfflineIdentity() {
        final String name = "LobbyGuest";
        final UUID authenticatedId = UUID.fromString("00000000-0000-4000-8000-000000000002");
        final GameProfile authenticated = new GameProfile(authenticatedId, name);

        final String secondaryName = ViaProxyHandoffDriver.requireSupportedPrimaryIdentity(
                authenticated, HandoffOptions.disposableLobbyHandoff());

        assertEquals(name, secondaryName);
        assertEquals("DISPOSABLE_LOBBY_OFFLINE_IDENTITY",
                HandoffOptions.policyName(HandoffOptions.disposableLobbyHandoff()));
        // The secondary name is stable, but the authenticated account UUID is intentionally not preserved.
        assertFalse(authenticatedId.equals(offlineId(secondaryName)));
    }

    @Test
    void missingProfileIsRejectedEvenForDisposableLobby() {
        final HandoffException refusal = assertThrows(HandoffException.class,
                () -> ViaProxyHandoffDriver.requireSupportedPrimaryIdentity(
                        null, HandoffOptions.disposableLobbyHandoff()));
        assertEquals(HandoffException.Reason.UNSUPPORTED_IDENTITY, refusal.reason());
    }
}
