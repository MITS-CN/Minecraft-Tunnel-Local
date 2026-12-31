package cn.xd1137.viaproxy.commandapi.runtime;

import cn.xd1137.viaproxy.commandapi.CommandAPI;

/**
 * Lifecycle owner for the CommandsAPI embedded in NekoGate.
 * This service is not a separate ViaProxy plugin.
 */
public final class CommandApiRuntime implements AutoCloseable {
    private ViaProxySessionListener sessionListener;
    private boolean enabled;

    public synchronized void enable() {
        if (enabled) {
            throw new IllegalStateException("NekoGate CommandsAPI runtime is already enabled");
        }
        CommandAPI.initialize();
        try {
            sessionListener = new ViaProxySessionListener();
            sessionListener.register();
            enabled = true;
            System.out.println("[NekoGate][CommandsAPI] Runtime service initialized.");
        } catch (RuntimeException exception) {
            if (sessionListener != null) {
                sessionListener.close();
                sessionListener = null;
            }
            CommandAPI.shutdown();
            throw exception;
        }
    }

    @Override
    public synchronized void close() {
        if (!enabled) return;
        if (sessionListener != null) {
            sessionListener.close();
            sessionListener = null;
        }
        CommandAPI.shutdown();
        enabled = false;
        System.out.println("[NekoGate][CommandsAPI] Runtime service stopped.");
    }
}
