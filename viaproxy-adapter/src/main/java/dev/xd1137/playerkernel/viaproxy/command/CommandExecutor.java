package dev.xd1137.playerkernel.viaproxy.command;

/** Executes a command node after its arguments have been parsed. */
@FunctionalInterface
public interface CommandExecutor {
    void execute(CommandContext context) throws Exception;
}
