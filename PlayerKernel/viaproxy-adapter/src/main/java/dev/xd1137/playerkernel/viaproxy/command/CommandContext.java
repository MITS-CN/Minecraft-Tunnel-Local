package dev.xd1137.playerkernel.viaproxy.command;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Transport-independent command invocation context.
 *
 * The sender and session are deliberately opaque in the core API so the
 * command model does not depend on a specific ViaProxy internal class.
 */
public final class CommandContext {
    private final Object sender;
    private final String input;
    private final Map<String, String> arguments;

    public CommandContext(Object sender, String input, Map<String, String> arguments) {
        this.sender = sender;
        this.input = Objects.requireNonNull(input, "input");
        this.arguments = Map.copyOf(arguments);
    }

    public Object sender() {
        return sender;
    }

    public String input() {
        return input;
    }

    public Map<String, String> arguments() {
        return arguments;
    }

    public Optional<String> argument(String name) {
        return Optional.ofNullable(arguments.get(name));
    }

    public String requireArgument(String name) {
        return argument(name).orElseThrow(() ->
                new IllegalArgumentException("Missing command argument: " + name));
    }
}
