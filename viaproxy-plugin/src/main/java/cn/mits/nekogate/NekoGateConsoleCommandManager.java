package cn.mits.nekogate;

import cn.mits.nekogate.api.NekoGateAPI;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Registry for commands entered in the NekoProxy process console. */
final class NekoGateConsoleCommandManager implements NekoGateAPI.ConsoleCommandRegistry {
    record Result(boolean handled, boolean success, String message) { }

    private record Registration(String description, NekoGateAPI.ConsoleCommandExecutor executor) { }
    private record Context(List<String> arguments, String input, List<String> replies)
            implements NekoGateAPI.ConsoleCommandContext {
        @Override public void reply(String message) {
            if (message != null && !message.isBlank()) this.replies.add(message);
        }
    }

    private final ConcurrentMap<String, Registration> commands = new ConcurrentHashMap<>();

    @Override
    public NekoGateAPI.Subscription register(String name, String description,
                                              NekoGateAPI.ConsoleCommandExecutor executor) {
        if (name == null || !name.matches("[A-Za-z0-9_-]{1,32}")) {
            throw new IllegalArgumentException("Console command name must be 1-32 letters, digits, '_' or '-'");
        }
        if (executor == null) throw new IllegalArgumentException("executor is required");
        String key = name.toLowerCase(Locale.ROOT);
        if (java.util.Set.of("say", "tell", "msg", "w", "kick", "ban", "op", "deop",
                "unban", "banlist", "list", "help", "quit", "exit").contains(key)) {
            throw new IllegalArgumentException("Console command name is reserved: " + key);
        }
        Registration registration = new Registration(description == null ? "" : description, executor);
        if (this.commands.putIfAbsent(key, registration) != null) {
            throw new IllegalStateException("Console command is already registered: " + key);
        }
        return () -> this.commands.remove(key, registration);
    }

    Result dispatch(String input) {
        List<String> tokens = NekoGateCommandManager.tokenize(input);
        if (tokens.isEmpty()) return new Result(false, false, "empty command");
        String name = tokens.get(0).toLowerCase(Locale.ROOT);
        Registration registration = this.commands.get(name);
        if (registration == null) return new Result(false, false, "unknown console command: " + name);

        List<String> replies = new ArrayList<>();
        Context context = new Context(List.copyOf(tokens.subList(1, tokens.size())), input, replies);
        try {
            registration.executor().execute(context);
            String message = String.join("\n", replies);
            return new Result(true, true, message.isBlank() ? "command completed" : message);
        } catch (Exception | LinkageError error) {
            System.err.println("[NekoGate] Console extension command failed (" + name + "): " + error);
            return new Result(true, false, "extension command failed: " + error.getMessage());
        }
    }

    List<String> names() {
        return this.commands.keySet().stream().sorted().toList();
    }

    String help() {
        return this.commands.entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + (entry.getValue().description().isBlank()
                        ? "" : " - " + entry.getValue().description()))
                .reduce((left, right) -> left + "\n" + right).orElse("");
    }
}
