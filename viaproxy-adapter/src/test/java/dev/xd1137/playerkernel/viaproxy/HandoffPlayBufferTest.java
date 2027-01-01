package dev.xd1137.playerkernel.viaproxy;

import io.netty.buffer.ByteBuf;
import net.raphimc.netminecraft.packet.Packet;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HandoffPlayBufferTest {
    @Test
    void holdsPacketsInOrderAndRequestsBackpressureAtWatermark() {
        final HandoffPlayBuffer buffer = new HandoffPlayBuffer(8, 12);
        final Packet first = packet();
        final Packet second = packet();
        assertTrue(buffer.offer(first, 4));
        assertFalse(buffer.backpressureRequested());
        assertTrue(buffer.offer(second, 4));
        assertTrue(buffer.backpressureRequested());
        assertEquals(2, buffer.size());
        assertEquals(8, buffer.bytes());

        final List<Packet> drained = buffer.drain();
        assertEquals(2, drained.size());
        assertSame(first, drained.get(0));
        assertSame(second, drained.get(1));
        assertEquals(0, buffer.size());
        assertEquals(0, buffer.bytes());
        assertFalse(buffer.backpressureRequested());
    }

    @Test
    void hardLimitRejectsPacketWithoutCorruptingExistingBuffer() {
        final HandoffPlayBuffer buffer = new HandoffPlayBuffer(4, 8);
        final Packet retained = packet();
        assertTrue(buffer.offer(retained, 6));
        assertFalse(buffer.offer(packet(), 3));
        assertFalse(buffer.offer(packet(), -1));
        assertEquals(1, buffer.size());
        assertEquals(6, buffer.bytes());
        assertSame(retained, buffer.drain().get(0));
    }

    @Test
    void rejectsInvalidThresholds() {
        assertThrows(IllegalArgumentException.class, () -> new HandoffPlayBuffer(0, 8));
        assertThrows(IllegalArgumentException.class, () -> new HandoffPlayBuffer(9, 8));
    }

    private static Packet packet() {
        return new Packet() {
            @Override
            public void write(final ByteBuf output, final int protocolVersion) {
                // Identity-only test double; no wire encoding is needed.
            }

            @Override
            public void read(final ByteBuf input, final int protocolVersion) {
                // Identity-only test double; no wire decoding is needed.
            }
        };
    }
}
