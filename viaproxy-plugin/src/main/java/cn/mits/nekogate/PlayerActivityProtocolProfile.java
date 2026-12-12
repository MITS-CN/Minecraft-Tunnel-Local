package cn.mits.nekogate;

import net.raphimc.netminecraft.constants.MCVersion;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;

import java.util.Optional;

/**
 * Explicit packet-layout support for backend protocols whose player-info and
 * player-entity metadata layouts have been verified by this plugin.
 *
 * Unknown/newer protocols are intentionally unsupported instead of inheriting
 * the closest older layout.
 */
record PlayerActivityProtocolProfile(
        Layout layout,
        int customNameMetadataIndex,
        int customNameSerializerId,
        int customNameVisibleMetadataIndex,
        int customNameVisibleSerializerId,
        boolean trustedOptionalDisplayNameTag) {

    enum Layout { V1_21_11, V26_3 }

    private static final PlayerActivityProtocolProfile V1_21_11 =
            new PlayerActivityProtocolProfile(Layout.V1_21_11, 2, 6, 3, 8, true);
    private static final PlayerActivityProtocolProfile V26_3 =
            new PlayerActivityProtocolProfile(Layout.V26_3, 2, 6, 3, 8, false);

    static Optional<PlayerActivityProtocolProfile> forProtocol(int protocolVersion) {
        if (protocolVersion == ProtocolVersion.v1_21_11.getVersion()) {
            return Optional.of(V1_21_11);
        }
        if (protocolVersion == MCVersion.v26_3) {
            return Optional.of(V26_3);
        }
        return Optional.empty();
    }

    boolean is26_3() {
        return this.layout == Layout.V26_3;
    }
}
