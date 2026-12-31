package cn.mits.nekogate;

import dev.xd1137.playerkernel.viaproxy.command.ArgumentKind;
import dev.xd1137.playerkernel.viaproxy.command.CommandSpec;

/**
 * Declares NekoGate's /ng syntax in the shared command tree.
 *
 * Execution intentionally remains with the existing NekoGate and optional
 * Login-Hall packet handlers. Nodes without executors are passed through by
 * PlayerKernel's command API so those handlers can retain their
 * connection-specific behavior.
 */
final class NekoGateCommandTree {
    private NekoGateCommandTree() { }

    static CommandSpec create() {
        return CommandSpec.command("ng")
                .literal("help", null)
                .literal("status", null)
                .literal("logout", null)
                .literal("register", register -> register
                        .argument("account", ArgumentKind.WORD, account -> account
                                .argument("password", ArgumentKind.STRING, password -> password
                                        .argument("confirmation", ArgumentKind.STRING, null))))
                .literal("login", login -> login
                        .argument("account", ArgumentKind.WORD, account -> account
                                .argument("password", ArgumentKind.STRING, null)))
                .literal("changepassword", change -> change
                        .argument("old_password", ArgumentKind.STRING, oldPassword -> oldPassword
                                .argument("new_password", ArgumentKind.STRING, null)))
                // Login-Hall owns these transfers. PlayerKernel's command API
                // advertises the literals but deliberately leaves their
                // execution unhandled.
                .literal("start", null)
                .literal("exit", null)
                .build();
    }
}
