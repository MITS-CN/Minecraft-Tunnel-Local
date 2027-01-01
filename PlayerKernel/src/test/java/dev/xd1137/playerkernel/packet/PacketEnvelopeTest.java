package dev.xd1137.playerkernel.packet;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PacketEnvelopeTest {
    @Test
    void preservesRawPacketMetadataAndDefensivelyCopiesPayload() {
        final byte[] source = {1, 2, 3};
        final PacketEnvelope<Object> envelope = new PacketEnvelope<>(
                UUID.randomUUID(), PacketDirection.CLIENTBOUND, ProtocolState.PLAY,
                777, 0x32, "S2C_LOGIN", null, source
        );

        source[0] = 99;
        assertArrayEquals(new byte[]{1, 2, 3}, envelope.payload());
        assertEquals(777, envelope.protocolVersion());
        assertEquals(0x32, envelope.packetId());
        assertEquals("S2C_LOGIN", envelope.packetType().orElseThrow());
        assertFalse(envelope.isDecoded());

        final byte[] returned = envelope.payload();
        returned[1] = 88;
        assertArrayEquals(new byte[]{1, 2, 3}, envelope.payload());
    }

    @Test
    void rejectsNegativeProtocolMetadata() {
        assertThrows(IllegalArgumentException.class, () -> new PacketEnvelope<>(
                UUID.randomUUID(), PacketDirection.CLIENTBOUND, ProtocolState.PLAY,
                -1, 1, null, null, new byte[0]
        ));
        assertThrows(IllegalArgumentException.class, () -> new PacketEnvelope<>(
                UUID.randomUUID(), PacketDirection.CLIENTBOUND, ProtocolState.PLAY,
                777, -1, null, null, new byte[0]
        ));
    }
}
