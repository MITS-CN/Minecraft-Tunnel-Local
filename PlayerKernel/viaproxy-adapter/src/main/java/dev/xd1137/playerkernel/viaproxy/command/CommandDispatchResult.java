package dev.xd1137.playerkernel.viaproxy.command;

/** Outcome of dispatching a command input. */
public enum CommandDispatchResult {
    EXECUTED,
    UNKNOWN_COMMAND,
    INCOMPLETE,
    INVALID_ARGUMENT,
    PERMISSION_DENIED,
    NO_EXECUTOR,
    EXECUTION_FAILED
}
