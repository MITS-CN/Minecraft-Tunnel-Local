package dev.xd1137.playerkernel.viaproxy.command.runtime;

import dev.xd1137.playerkernel.viaproxy.command.CommandAPI;

/**
 * Owns the integrated command service for the lifetime of the PlayerKernel
 * ViaProxy plugin. It is created, started, and closed by that single plugin;
 * there is no separate command runtime plugin to install.
 */
public final class CommandRuntime implements AutoCloseable {
    private ViaProxySessionListener sessionListener;
    private boolean started;

    /** Initializes the shared API and registers its ViaProxy packet/session hooks. */
    public synchronized void start() {
        if (started) {
            throw new IllegalStateException("PlayerKernel commands are already started");
        }

        CommandAPI.initialize();
        final ViaProxySessionListener listener = new ViaProxySessionListener();
        try {
            listener.register();
            sessionListener = listener;
            started = true;
        } catch (final RuntimeException | Error failure) {
            CommandAPI.shutdown();
            throw failure;
        }
    }

    /** Unregisters ViaProxy hooks and clears the shared API and transient sessions. */
    @Override
    public synchronized void close() {
        if (!started) {
            return;
        }

        started = false;
        final ViaProxySessionListener listener = sessionListener;
        sessionListener = null;
        try {
            if (listener != null) {
                listener.close();
            }
        } finally {
            CommandAPI.shutdown();
        }
    }

    public synchronized boolean isStarted() {
        return started;
    }
}
