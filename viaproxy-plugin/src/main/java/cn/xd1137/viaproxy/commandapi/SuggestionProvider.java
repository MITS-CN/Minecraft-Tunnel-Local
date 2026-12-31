package cn.xd1137.viaproxy.commandapi;

import java.util.List;

/** Supplies context-aware completion candidates for an argument node. */
@FunctionalInterface
public interface SuggestionProvider {
    List<String> suggest(CommandContext context) throws Exception;
}
