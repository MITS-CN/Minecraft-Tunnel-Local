package dev.xd1137.playerkernel.viaproxy.command.brigadier;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable indexed Brigadier graph. Node zero must be the single root node.
 */
public final class BrigadierCommandTree {
    private final List<BrigadierNode> nodes;

    public BrigadierCommandTree(List<BrigadierNode> nodes) {
        this.nodes = List.copyOf(Objects.requireNonNull(nodes, "nodes"));
        if (this.nodes.isEmpty() || this.nodes.get(0).kind() != BrigadierNode.Kind.ROOT) {
            throw new IllegalArgumentException("Node zero must be a root node");
        }
        for (int i = 0; i < this.nodes.size(); i++) {
            BrigadierNode node = this.nodes.get(i);
            for (int child : node.children()) {
                checkIndex(child, i);
            }
            if (node.redirect() != null) checkIndex(node.redirect(), i);
            if (i > 0 && node.kind() == BrigadierNode.Kind.ROOT) {
                throw new IllegalArgumentException("Only node zero may be a root node");
            }
        }
        Set<String> rootNames = new HashSet<>();
        for (int child : this.nodes.get(0).children()) {
            BrigadierNode node = this.nodes.get(child);
            if (!rootNames.add(node.name())) {
                throw new IllegalArgumentException("Duplicate root command: " + node.name());
            }
        }
    }

    private void checkIndex(int index, int owner) {
        if (index < 0 || index >= nodes.size()) {
            throw new IllegalArgumentException("Node " + owner + " references invalid node index " + index);
        }
    }

    public List<BrigadierNode> nodes() {
        return nodes;
    }

    public BrigadierNode root() {
        return nodes.get(0);
    }
}
