package dev.xd1137.playerkernel.viaproxy.command.brigadier;

import dev.xd1137.playerkernel.viaproxy.command.ArgumentKind;
import dev.xd1137.playerkernel.viaproxy.command.CommandNode;
import dev.xd1137.playerkernel.viaproxy.command.CommandSpec;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Converts the public command model into the protocol-neutral Brigadier graph.
 *
 * <p>The parser identifiers and property encodings used here are the
 * Brigadier argument serializers present since Java 1.13. Packet framing and
 * protocol packet identifiers deliberately remain the responsibility of a
 * protocol-specific adapter.</p>
 */
public final class BrigadierCommandTreeFactory {
    /** Java 1.13 protocol number, the first version with Brigadier command trees. */
    public static final int MIN_PROTOCOL_VERSION = 393;

    private BrigadierCommandTreeFactory() {
    }

    /**
     * Builds a Brigadier graph for a Java protocol version supporting the
     * vanilla Brigadier serializers used by this factory.
     *
     * @throws IllegalArgumentException if the protocol predates Java 1.13
     */
    public static BrigadierCommandTree create(CommandSpec command, int protocolVersion) {
        Objects.requireNonNull(command, "command");
        if (protocolVersion < MIN_PROTOCOL_VERSION) {
            throw new IllegalArgumentException("Brigadier command trees require protocol "
                    + MIN_PROTOCOL_VERSION + " or newer; got " + protocolVersion);
        }

        List<BrigadierNode> nodes = new ArrayList<>();
        nodes.add(new BrigadierNode(BrigadierNode.Kind.ROOT, null,
                List.of(), null, null, null, null, false));

        List<Integer> rootChildren = new ArrayList<>();
        rootChildren.add(append(command.root(), nodes));
        nodes.set(0, new BrigadierNode(BrigadierNode.Kind.ROOT, null,
                rootChildren, null, null, null, null, false));
        return new BrigadierCommandTree(nodes);
    }

    private static int append(CommandNode source, List<BrigadierNode> nodes) {
        int index = nodes.size();
        nodes.add(null); // Reserve the index before descending into children.

        List<Integer> children = new ArrayList<>(source.children().size());
        for (CommandNode child : source.children()) {
            children.add(append(child, nodes));
        }

        if (source.kind() == CommandNode.Kind.LITERAL) {
            nodes.set(index, new BrigadierNode(BrigadierNode.Kind.LITERAL,
                    source.name(), children, null, null, null, null,
                    source.executor() != null));
        } else {
            Parser parser = parser(source.argumentKind());
            nodes.set(index, new BrigadierNode(BrigadierNode.Kind.ARGUMENT,
                    source.name(), children, null, parser.identifier, parser.properties,
                    source.suggestions() == null ? null : "minecraft:ask_server",
                    source.executor() != null));
        }
        return index;
    }

    private static Parser parser(ArgumentKind kind) {
        return switch (kind) {
            case WORD -> new Parser("brigadier:string", varInt(0));
            case STRING -> new Parser("brigadier:string", varInt(1));
            case GREEDY_STRING -> new Parser("brigadier:string", varInt(2));
            case INTEGER -> new Parser("brigadier:integer", new byte[]{0});
            case DECIMAL -> new Parser("brigadier:double", new byte[]{0});
        };
    }

    private static byte[] varInt(int value) {
        ByteArrayOutputStream output = new ByteArrayOutputStream(5);
        do {
            int part = value & 0x7F;
            value >>>= 7;
            if (value != 0) part |= 0x80;
            output.write(part);
        } while (value != 0);
        return output.toByteArray();
    }

    private static final class Parser {
        private final String identifier;
        private final byte[] properties;

        private Parser(String identifier, byte[] properties) {
            this.identifier = identifier;
            this.properties = properties;
        }
    }
}
