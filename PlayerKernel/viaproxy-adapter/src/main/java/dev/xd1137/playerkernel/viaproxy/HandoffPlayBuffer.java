package dev.xd1137.playerkernel.viaproxy;

import net.raphimc.netminecraft.packet.Packet;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Bounded, event-loop-confined staging area for translated clientbound PLAY
 * packets. Keeping accounting separate makes the backpressure policy testable
 * without opening sockets or starting ViaProxy.
 */
final class HandoffPlayBuffer {
    private final long pauseAtBytes;
    private final long limitBytes;
    private final List<Packet> packets = new ArrayList<>();
    private long bytes;
    private boolean backpressureRequested;

    HandoffPlayBuffer(final int pauseAtBytes, final int limitBytes) {
        if (pauseAtBytes <= 0 || limitBytes < pauseAtBytes) {
            throw new IllegalArgumentException("invalid handoff buffer thresholds");
        }
        this.pauseAtBytes = pauseAtBytes;
        this.limitBytes = limitBytes;
    }

    /** Returns false without retaining the packet when appending would exceed the hard limit. */
    boolean offer(final Packet packet, final int encodedBytes) {
        Objects.requireNonNull(packet, "packet");
        if (encodedBytes < 0 || this.bytes + encodedBytes > this.limitBytes) {
            return false;
        }
        this.packets.add(packet);
        this.bytes += encodedBytes;
        if (this.bytes >= this.pauseAtBytes) {
            this.backpressureRequested = true;
        }
        return true;
    }

    boolean backpressureRequested() {
        return this.backpressureRequested;
    }

    int size() {
        return this.packets.size();
    }

    long bytes() {
        return this.bytes;
    }

    /** Returns packets in arrival order and resets all accounting. */
    List<Packet> drain() {
        final List<Packet> drained = new ArrayList<>(this.packets);
        this.packets.clear();
        this.bytes = 0;
        this.backpressureRequested = false;
        return drained;
    }
}
