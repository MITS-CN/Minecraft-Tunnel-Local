package dev.xd1137.playerkernel.viaproxy;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Function;

/**
 * Explicit policy for authoritative player state during a live handoff.
 *
 * <p>The default is fail-closed. There are two explicit alternatives to that
 * refusal: replace the destination's offline player file with a previously
 * flushed source snapshot ({@value #OFFLINE_FILE_SNAPSHOT_MODE}), or discard
 * state for a disposable test character. The file-snapshot mode is deliberately
 * narrow: it requires two operator-supplied local paths and does not claim to
 * synchronize a live, remote, or online-mode backend.</p>
 */
public record HandoffOptions(
        boolean allowUnsafePlayerStateDiscard,
        Path sourcePlayerData,
        Path targetPlayerDataDirectory
) {
    public static final String UNSAFE_PLAYER_STATE_DISCARD_PROPERTY =
            "playerkernel.handoff.unsafeStateDiscard";
    public static final String PLAYER_STATE_MODE_PROPERTY =
            "playerkernel.handoff.playerStateMode";
    public static final String OFFLINE_FILE_SNAPSHOT_MODE = "offline-file-snapshot";
    public static final String SOURCE_PLAYER_DATA_PROPERTY =
            "playerkernel.handoff.sourcePlayerData";
    public static final String TARGET_PLAYER_DATA_DIR_PROPERTY =
            "playerkernel.handoff.targetPlayerDataDir";

    private static final HandoffOptions SAFE = new HandoffOptions(false, null, null);
    private static final HandoffOptions UNSAFE_DISCARD = new HandoffOptions(true, null, null);

    /** Backwards-compatible constructor for policy-only callers. */
    public HandoffOptions(final boolean allowUnsafePlayerStateDiscard) {
        this(allowUnsafePlayerStateDiscard, null, null);
    }

    public HandoffOptions {
        if (allowUnsafePlayerStateDiscard && (sourcePlayerData != null || targetPlayerDataDirectory != null)) {
            throw new IllegalArgumentException("state discard and file snapshot migration are mutually exclusive");
        }
        if ((sourcePlayerData == null) != (targetPlayerDataDirectory == null)) {
            throw new IllegalArgumentException("both source and target playerdata paths are required");
        }
    }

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

    /**
     * Explicit local-only policy for a real offline backend whose player data
     * has already been flushed to disk. The destination must not have loaded the
     * player yet; the migrator validates identity and NBT before atomically
     * replacing the destination's UUID file and keeps the previous contents for
     * rollback until the target is attached.
     */
    public static HandoffOptions offlineFileSnapshot(final Path sourcePlayerData, final Path targetPlayerDataDirectory) {
        return new HandoffOptions(false,
                Objects.requireNonNull(sourcePlayerData, "sourcePlayerData").toAbsolutePath().normalize(),
                Objects.requireNonNull(targetPlayerDataDirectory, "targetPlayerDataDirectory")
                        .toAbsolutePath().normalize());
    }

    public boolean usesOfflineFileSnapshot() {
        return this.sourcePlayerData != null;
    }

    public boolean permitsHandoff() {
        return this.allowUnsafePlayerStateDiscard || this.usesOfflineFileSnapshot();
    }

    /** Reads the disposable-session opt-in once at request time. Only literal "true" enables it. */
    public static HandoffOptions fromSystemProperties() {
        return fromProperties(System::getProperty);
    }

    static HandoffOptions fromProperty(final String value) {
        return fromProperties(name -> UNSAFE_PLAYER_STATE_DISCARD_PROPERTY.equals(name) ? value : null);
    }

    static HandoffOptions fromProperties(final Function<String, String> properties) {
        Objects.requireNonNull(properties, "properties");
        if (literalTrue(properties.apply(UNSAFE_PLAYER_STATE_DISCARD_PROPERTY))) {
            return UNSAFE_DISCARD;
        }
        final String mode = trimmed(properties.apply(PLAYER_STATE_MODE_PROPERTY));
        if (!OFFLINE_FILE_SNAPSHOT_MODE.equalsIgnoreCase(mode)) {
            return SAFE;
        }
        final String source = trimmed(properties.apply(SOURCE_PLAYER_DATA_PROPERTY));
        final String target = trimmed(properties.apply(TARGET_PLAYER_DATA_DIR_PROPERTY));
        if (source.isEmpty() || target.isEmpty()) {
            return SAFE;
        }
        try {
            return offlineFileSnapshot(Path.of(source), Path.of(target));
        } catch (final IllegalArgumentException error) {
            return SAFE;
        }
    }

    static String policyName(final HandoffOptions options) {
        if (options.allowUnsafePlayerStateDiscard()) {
            return "UNSAFE_DISCARD_OPT_IN";
        }
        return options.usesOfflineFileSnapshot() ? "OFFLINE_FILE_SNAPSHOT" : "REFUSE_UNVERIFIED_MIGRATION";
    }

    private static boolean literalTrue(final String value) {
        return "true".equalsIgnoreCase(value == null ? "" : value.trim());
    }

    private static String trimmed(final String value) {
        return value == null ? "" : value.trim();
    }
}
