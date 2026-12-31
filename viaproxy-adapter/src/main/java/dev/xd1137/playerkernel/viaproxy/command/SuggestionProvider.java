package dev.xd1137.playerkernel.viaproxy.command;

import java.util.List;

/** Supplies context-aware completion candidates for an argument node. */
@FunctionalInterface
public interface SuggestionProvider {
    List<String> suggest(CommandContext context) throws Exception;
}
