package cn.mits.nekogate;

import net.raphimc.netminecraft.constants.MCVersion;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PlayerActivityProtocolProfileTest {
    @Test
    void mapsOnlyExplicitlySupportedBackendProtocols() {
        var legacy = PlayerActivityProtocolProfile.forProtocol(ProtocolVersion.v1_21_11.getVersion())
                .orElseThrow();
        assertEquals(PlayerActivityProtocolProfile.Layout.V1_21_11, legacy.layout());
        assertTrue(legacy.trustedOptionalDisplayNameTag());

        var modern = PlayerActivityProtocolProfile.forProtocol(MCVersion.v26_3)
                .orElseThrow();
        assertEquals(PlayerActivityProtocolProfile.Layout.V26_3, modern.layout());
        assertFalse(modern.trustedOptionalDisplayNameTag());

        assertTrue(PlayerActivityProtocolProfile.forProtocol(Integer.MAX_VALUE).isEmpty(),
                "Unknown future protocols must not inherit the 26.3 packet layout");
    }

    @Test
    void keepsEntityMetadataMappingsExplicitPerProfile() {
        for (int protocol : new int[] {
                ProtocolVersion.v1_21_11.getVersion(), MCVersion.v26_3
        }) {
            var profile = PlayerActivityProtocolProfile.forProtocol(protocol).orElseThrow();
            assertEquals(2, profile.customNameMetadataIndex());
            assertEquals(6, profile.customNameSerializerId());
            assertEquals(3, profile.customNameVisibleMetadataIndex());
            assertEquals(8, profile.customNameVisibleSerializerId());
        }
    }
}
