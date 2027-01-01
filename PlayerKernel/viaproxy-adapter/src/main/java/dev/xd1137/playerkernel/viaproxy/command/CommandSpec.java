package dev.xd1137.playerkernel.viaproxy.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Immutable root command definition. */
public final class CommandSpec {
    private final CommandNode root;

    private CommandSpec(CommandNode root) {
        if (root.kind() != CommandNode.Kind.LITERAL) {
            throw new IllegalArgumentException("Root command must be a literal");
        }
        this.root = root;
    }

    public CommandNode root() { return root; }

    public static Builder command(String name) {
        return new Builder(name);
    }

    public static final class Builder {
        private final String name;
        private final List<CommandNode> children = new ArrayList<>();
        private CommandExecutor executor;
        private String permission;

        private Builder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public Builder requires(String permission) {
            this.permission = Objects.requireNonNull(permission, "permission");
            return this;
        }

        public Builder executes(CommandExecutor executor) {
            this.executor = Objects.requireNonNull(executor, "executor");
            return this;
        }

        public Builder literal(String name, NodeConfigurer configurer) {
            return child(CommandNode.Kind.LITERAL, name, null, configurer);
        }

        public Builder argument(String name, ArgumentKind kind, NodeConfigurer configurer) {
            return child(CommandNode.Kind.ARGUMENT, name, Objects.requireNonNull(kind, "kind"), configurer);
        }

        private Builder child(CommandNode.Kind nodeKind, String childName,
                              ArgumentKind argumentKind, NodeConfigurer configurer) {
            NodeBuilder builder = new NodeBuilder(nodeKind, childName, argumentKind);
            if (configurer != null) configurer.configure(builder);
            children.add(builder.build());
            return this;
        }

        public CommandSpec build() {
            return new CommandSpec(new CommandNode(CommandNode.Kind.LITERAL, name, null,
                    children, executor, null, permission));
        }
    }

    @FunctionalInterface
    public interface NodeConfigurer {
        void configure(NodeBuilder node);
    }

    public static final class NodeBuilder {
        private final CommandNode.Kind kind;
        private final String name;
        private final ArgumentKind argumentKind;
        private final List<CommandNode> children = new ArrayList<>();
        private CommandExecutor executor;
        private SuggestionProvider suggestions;
        private String permission;

        private NodeBuilder(CommandNode.Kind kind, String name, ArgumentKind argumentKind) {
            this.kind = kind;
            this.name = name;
            this.argumentKind = argumentKind;
        }

        public NodeBuilder requires(String permission) {
            this.permission = Objects.requireNonNull(permission, "permission");
            return this;
        }

        public NodeBuilder executes(CommandExecutor executor) {
            this.executor = Objects.requireNonNull(executor, "executor");
            return this;
        }

        public NodeBuilder suggests(SuggestionProvider provider) {
            this.suggestions = Objects.requireNonNull(provider, "provider");
            return this;
        }

        public NodeBuilder literal(String name, NodeConfigurer configurer) {
            return child(CommandNode.Kind.LITERAL, name, null, configurer);
        }

        public NodeBuilder argument(String name, ArgumentKind kind, NodeConfigurer configurer) {
            return child(CommandNode.Kind.ARGUMENT, name, kind, configurer);
        }

        private NodeBuilder child(CommandNode.Kind childKind, String childName,
                                  ArgumentKind childArgumentKind, NodeConfigurer configurer) {
            NodeBuilder builder = new NodeBuilder(childKind, childName, childArgumentKind);
            if (configurer != null) configurer.configure(builder);
            children.add(builder.build());
            return this;
        }

        private CommandNode build() {
            return new CommandNode(kind, name, argumentKind, children, executor, suggestions, permission);
        }
    }
}
