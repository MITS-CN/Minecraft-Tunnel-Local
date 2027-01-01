package dev.xd1137.playerkernel.viaproxy.command;

import java.util.List;
import java.util.Objects;

/** Immutable node in a command definition tree. */
public final class CommandNode {
    public enum Kind { LITERAL, ARGUMENT }

    private final Kind kind;
    private final String name;
    private final ArgumentKind argumentKind;
    private final List<CommandNode> children;
    private final CommandExecutor executor;
    private final SuggestionProvider suggestions;
    private final String permission;

    CommandNode(Kind kind, String name, ArgumentKind argumentKind,
                List<CommandNode> children, CommandExecutor executor,
                SuggestionProvider suggestions, String permission) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.name = requireName(name);
        this.argumentKind = argumentKind;
        this.children = List.copyOf(children);
        this.executor = executor;
        this.suggestions = suggestions;
        this.permission = permission;
        if (kind == Kind.ARGUMENT && argumentKind == null) {
            throw new IllegalArgumentException("Argument nodes require an argument kind");
        }
        if (kind == Kind.LITERAL && argumentKind != null) {
            throw new IllegalArgumentException("Literal nodes cannot have an argument kind");
        }
    }

    private static String requireName(String value) {
        Objects.requireNonNull(value, "name");
        if (value.isBlank() || value.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("Command node name must be non-blank and contain no whitespace");
        }
        return value;
    }

    public Kind kind() { return kind; }
    public String name() { return name; }
    public ArgumentKind argumentKind() { return argumentKind; }
    public List<CommandNode> children() { return children; }
    public CommandExecutor executor() { return executor; }
    public SuggestionProvider suggestions() { return suggestions; }
    public String permission() { return permission; }
}
