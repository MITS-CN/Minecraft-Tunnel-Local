package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.handoff.HandoffException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
