package cn.xd1137.viaproxy.commandapi;

/** Executes a command node after its arguments have been parsed. */
@FunctionalInterface
public interface CommandExecutor {
    void execute(CommandContext context) throws Exception;
}
