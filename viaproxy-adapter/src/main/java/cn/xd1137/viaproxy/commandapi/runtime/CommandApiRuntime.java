package cn.xd1137.viaproxy.commandapi.runtime;

/**
 * Lifecycle owner for the embedded CommandsAPI runtime.
 *
 * PlayerKernel owns this service; it is not a separate ViaProxy plugin.
 */
public final class CommandApiRuntime implements AutoCloseable {
    private ViaProxySessionListener sessionListener;
    private boolean enabled;

    public synchronized void enable() {
        if (enabled) {
            throw new IllegalStateException("PlayerKernel command runtime is already enabled");
        }
        cn.xd1137.viaproxy.commandapi.CommandAPI.initialize();
        try {
            sessionListener = new ViaProxySessionListener();
            sessionListener.register();
            enabled = true;
            System.out.println("[PlayerKernel][CommandsAPI] Runtime service initialized.");
        } catch (RuntimeException exception) {
            if (sessionListener != null) {
                sessionListener.close();
                sessionListener = null;
            }
            cn.xd1137.viaproxy.commandapi.CommandAPI.shutdown();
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
        cn.xd1137.viaproxy.commandapi.CommandAPI.shutdown();
        enabled = false;
        System.out.println("[PlayerKernel][CommandsAPI] Runtime service stopped.");
    }
}
