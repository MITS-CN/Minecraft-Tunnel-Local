package dev.xd1137.playerkernel.viaproxy.command.brigadier;

import java.util.List;
import java.util.Objects;

/**
 * Protocol-neutral representation of one Brigadier node.
 *
 * Parser properties are retained as opaque bytes. Their encoding is protocol
 * specific and must be decoded/encoded by a version-aware packet adapter.
 */
public final class BrigadierNode {
    public enum Kind { ROOT, LITERAL, ARGUMENT }

    private final Kind kind;
    private final String name;
    private final List<Integer> children;
    private final Integer redirect;
    private final String parser;
    private final byte[] parserProperties;
    private final String suggestionProvider;
    private final boolean executable;
    private final boolean restricted;

    public BrigadierNode(Kind kind, String name, List<Integer> children, Integer redirect,
                         String parser, byte[] parserProperties,
                         String suggestionProvider, boolean executable) {
        this(kind, name, children, redirect, parser, parserProperties, suggestionProvider, executable, false);
    }

    public BrigadierNode(Kind kind, String name, List<Integer> children, Integer redirect,
                         String parser, byte[] parserProperties,
                         String suggestionProvider, boolean executable, boolean restricted) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.name = name;
        this.children = List.copyOf(Objects.requireNonNull(children, "children"));
        this.redirect = redirect;
        this.parser = parser;
        this.parserProperties = parserProperties == null ? new byte[0] : parserProperties.clone();
        this.suggestionProvider = suggestionProvider;
        this.executable = executable;
        this.restricted = restricted;

        if (kind == Kind.ROOT && name != null) {
            throw new IllegalArgumentException("Root nodes cannot have a name");
        }
        if (kind != Kind.ROOT && (name == null || name.isBlank())) {
            throw new IllegalArgumentException("Non-root nodes require a name");
        }
        if (kind == Kind.ARGUMENT && (parser == null || parser.isBlank())) {
            throw new IllegalArgumentException("Argument nodes require a parser identifier");
        }
        if (kind != Kind.ARGUMENT && (parser != null || this.parserProperties.length != 0
                || suggestionProvider != null)) {
            throw new IllegalArgumentException("Only argument nodes may define parser metadata");
        }
    }

    public Kind kind() { return kind; }
    public String name() { return name; }
    public List<Integer> children() { return children; }
    public Integer redirect() { return redirect; }
    public String parser() { return parser; }
    public byte[] parserProperties() { return parserProperties.clone(); }
    public String suggestionProvider() { return suggestionProvider; }
    public boolean executable() { return executable; }
    public boolean restricted() { return restricted; }

    BrigadierNode remap(int offset) {
        List<Integer> remappedChildren = children.stream().map(index -> index + offset).toList();
        Integer remappedRedirect = redirect == null ? null : redirect + offset;
        return new BrigadierNode(kind, name, remappedChildren, remappedRedirect,
                parser, parserProperties, suggestionProvider, executable, restricted);
    }

    BrigadierNode withChildren(List<Integer> newChildren) {
        return new BrigadierNode(kind, name, newChildren, redirect, parser,
                parserProperties, suggestionProvider, executable, restricted);
    }
}
