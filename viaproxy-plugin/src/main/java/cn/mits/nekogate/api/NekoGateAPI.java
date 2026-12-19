package cn.mits.nekogate.api;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/** Stable public API exposed to trusted NekoGate extensions. */
public interface NekoGateAPI {
    int API_VERSION = 1;
    int API_MINOR_VERSION = 8;

    Path dataDirectory();
    EventBus events();
    PlayerService players();
    AuditService audit();
    CommandRegistry commands();
    ConsoleCommandRegistry consoleCommands();
    PermissionService permissions();
    DisplayNameService displayNames();
    AuthenticationService authentication();

    interface EventBus {
        <T> Subscription subscribe(Class<T> eventType, Consumer<? super T> listener);
    }
    interface Subscription extends AutoCloseable { @Override void close(); }
    interface PlayerService {
        List<Player> onlinePlayers();
        Optional<Player> find(String nameOrUuid);
        boolean sendMessage(String playerName, String message);
        /** Sends a title and subtitle to a connected player. Durations are in ticks. */
        default boolean sendTitle(String playerName, String title, String subtitle,
                                 int fadeIn, int stay, int fadeOut) { return false; }
        boolean kick(String playerName, String reason);
    }
    record Player(UUID uuid, String name) { }
    interface AuditService { void log(String eventType, Map<String, ?> fields); }
    interface CommandRegistry {
        Subscription register(String name, String permission, String description, CommandExecutor executor);

        /**
         * Registers a command and its literal child suggestions for the client command tree.
         * The original overload remains available for existing extensions.
         */
        default Subscription register(String name, String permission, String description,
                                      List<String> subcommands, CommandExecutor executor) {
            return register(name, permission, description, executor);
        }
    }
    interface ConsoleCommandRegistry {
        Subscription register(String name, String description, ConsoleCommandExecutor executor);
    }
    @FunctionalInterface interface ConsoleCommandExecutor {
        void execute(ConsoleCommandContext context) throws Exception;
    }
    interface ConsoleCommandContext {
        List<String> arguments();
        String input();
        void reply(String message);
    }
    @FunctionalInterface interface CommandExecutor { void execute(CommandContext context) throws Exception; }
    interface CommandContext {
        Player player();
        List<String> arguments();
        String input();
        void reply(String message);
    }
    interface PermissionService { boolean has(Player player, String permission); }
    interface AuthenticationService {
        /** True when this player's NekoGate account has an active proxy session. */
        boolean isAuthenticated(Player player);
    }
}
