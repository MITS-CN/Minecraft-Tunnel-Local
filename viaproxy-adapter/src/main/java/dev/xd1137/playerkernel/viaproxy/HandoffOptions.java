package dev.xd1137.playerkernel.viaproxy;

/**
 * Explicit policy for a live handoff that cannot yet migrate authoritative
 * player state from the primary backend to the destination.
 *
 * <p>The default is fail-closed. Discarding the source player's state is an
 * opt-in for disposable test sessions, never a mode that should be mistaken
 * for a transparent production transfer.</p>
 */
public record HandoffOptions(boolean allowUnsafePlayerStateDiscard) {
    public static final String UNSAFE_PLAYER_STATE_DISCARD_PROPERTY =
            "playerkernel.handoff.unsafeStateDiscard";

    private static final HandoffOptions SAFE = new HandoffOptions(false);
    private static final HandoffOptions UNSAFE_DISCARD = new HandoffOptions(true);

    public static HandoffOptions safeDefaults() {
        return SAFE;
    }

    /**
     * Explicitly acknowledges that destination login state replaces the
     * source player's inventory, experience, effects and other live state.
     * Intended only for disposable test characters.
     */
    public static HandoffOptions unsafePlayerStateDiscard() {
        return UNSAFE_DISCARD;
    }

    /** Reads the disposable-session opt-in once at request time. Only literal "true" enables it. */
    public static HandoffOptions fromSystemProperties() {
        return fromProperty(System.getProperty(UNSAFE_PLAYER_STATE_DISCARD_PROPERTY));
    }

    static HandoffOptions fromProperty(final String value) {
        return "true".equalsIgnoreCase(value == null ? "" : value.trim()) ? UNSAFE_DISCARD : SAFE;
    }
}
