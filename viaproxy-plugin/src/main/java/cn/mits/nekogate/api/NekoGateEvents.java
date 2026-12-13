package cn.mits.nekogate.api;

import java.time.Instant;
import java.util.Map;

/** Immutable event payloads emitted by the NekoGate core. */
public final class NekoGateEvents {
    private NekoGateEvents() { }

    public interface Event {
        Instant timestamp();
        NekoGateAPI.Player player();
    }

    /** The local TCP port used by the client to enter this proxy session; -1 when unavailable. */
    public record PlayerJoin(Instant timestamp, NekoGateAPI.Player player, int entryPort,
                             String route) implements Event {
        /** Retains source compatibility for extensions compiled against the three-field event. */
        public PlayerJoin(Instant timestamp, NekoGateAPI.Player player, int entryPort) {
            this(timestamp, player, entryPort, null);
        }
        /** Retains source compatibility for extensions compiled against the original event. */
        public PlayerJoin(Instant timestamp, NekoGateAPI.Player player) {
            this(timestamp, player, -1, null);
        }
    }
    public record PlayerQuit(Instant timestamp, NekoGateAPI.Player player) implements Event { }
    public record Chat(Instant timestamp, NekoGateAPI.Player player, String message) implements Event { }
    public record ServerChat(Instant timestamp, NekoGateAPI.Player player, String message,
                             String senderUuid, String senderName) implements Event { }
    public record Command(Instant timestamp, NekoGateAPI.Player player, String command) implements Event { }
    public record SystemMessage(Instant timestamp, NekoGateAPI.Player player,
                                String component, boolean overlay) implements Event { }
    public record Whisper(Instant timestamp, NekoGateAPI.Player player, String direction,
                          String recipient, String message, String component) implements Event { }
    public record Custom(Instant timestamp, NekoGateAPI.Player player,
                         String type, Map<String, String> data) implements Event { }
}
