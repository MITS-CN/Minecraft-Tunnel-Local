package cn.mits.nekogate;

import com.viaversion.viaversion.libs.gson.JsonObject;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.Kernel32Util;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.ptr.IntByReference;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Local-only IPC endpoint used by the Rust NekoProxy control console.
 * Windows uses a named pipe; Unix-like systems use a Unix domain socket.
 * The Minecraft client/backend TCP data path is deliberately unrelated.
 */
final class NekoGateIpcServer implements AutoCloseable {
    static final String WINDOWS_PIPE = "\\\\.\\pipe\\nekogate-control";
    static final Path UNIX_SOCKET = Path.of("plugins", "NekoGate", "nekogate-control.sock").toAbsolutePath().normalize();

    private interface SddlApi extends StdCallLibrary {
        SddlApi INSTANCE = Native.load("Advapi32", SddlApi.class, W32APIOptions.UNICODE_OPTIONS);

        boolean ConvertStringSecurityDescriptorToSecurityDescriptor(
                WString stringSecurityDescriptor,
                int stringSDRevision,
                PointerByReference securityDescriptor,
                IntByReference securityDescriptorSize);
    }

    private static final int MAX_REQUEST_BYTES = 65_536;
    private static final int MAX_PIPE_INSTANCES = 16;
    private static final long REQUEST_TIMEOUT_SECONDS = 5;
    private final ThreadPoolExecutor clients = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32), task -> {
                Thread worker = new Thread(task, "nekogate-ipc-client");
                worker.setDaemon(true);
                return worker;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread worker = new Thread(task, "nekogate-ipc-deadlines");
        worker.setDaemon(true);
        return worker;
    });
    private final Set<WinNT.HANDLE> openPipes = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean();
    private final CountDownLatch ready = new CountDownLatch(1);
    private final Function<String, String> handler;
    private volatile Thread thread;
    private volatile WinNT.HANDLE activePipe;
    private volatile ServerSocketChannel unixServer;

    NekoGateIpcServer(Function<String, String> handler) {
        this.handler = handler;
    }

    void start() {
        if (!running.compareAndSet(false, true)) return;
        thread = new Thread(this::run, "nekogate-ipc");
        thread.setDaemon(true);
        thread.start();
        try {
            if (!ready.await(5, TimeUnit.SECONDS) || !thread.isAlive()) {
                running.set(false);
                throw new IllegalStateException("NekoGate IPC endpoint did not become ready");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            running.set(false);
            throw new IllegalStateException("Interrupted while starting NekoGate IPC", error);
        }
    }

    private void run() {
        try {
            if (isWindows()) runWindows();
            else runUnix();
        } finally {
            ready.countDown();
        }
    }

    private void runUnix() {
        try {
            Files.createDirectories(UNIX_SOCKET.getParent());
            Files.deleteIfExists(UNIX_SOCKET);
            try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                server.bind(UnixDomainSocketAddress.of(UNIX_SOCKET));
                unixServer = server;
                ready.countDown();
                try { Files.setPosixFilePermissions(UNIX_SOCKET, Set.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)); }
                catch (UnsupportedOperationException ignored) { }
                System.out.println("[NekoGate] IPC listening on " + UNIX_SOCKET);
                while (running.get()) {
                    SocketChannel client = server.accept();
                    ScheduledFuture<?> deadline = deadlines.schedule(() -> {
                        try { client.close(); } catch (IOException ignored) { }
                    }, REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    try {
                        clients.execute(() -> handleUnixClient(client, deadline));
                    } catch (RejectedExecutionException overloaded) {
                        deadline.cancel(false);
                        try { client.close(); } catch (IOException ignored) { }
                        System.err.println("[NekoGate] IPC client rejected: worker pool is full");
                    }
                }
            }
        } catch (IOException error) {
            if (running.get()) throw new IllegalStateException("Could not start NekoGate Unix IPC server", error);
        } finally {
            unixServer = null;
            try { Files.deleteIfExists(UNIX_SOCKET); } catch (IOException ignored) { }
        }
    }

    private void handleUnixClient(SocketChannel client, ScheduledFuture<?> deadline) {
        try (client;
             BufferedReader reader = new BufferedReader(new InputStreamReader(
                     Channels.newInputStream(client), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                     Channels.newOutputStream(client), StandardCharsets.UTF_8))) {
            String request = readLineLimited(reader);
            writer.write(process(request));
            writer.newLine();
            writer.flush();
        } catch (IOException error) {
            if (running.get()) System.err.println("[NekoGate] IPC request failed: " + error);
        } finally {
            deadline.cancel(false);
        }
    }

    private void runWindows() {
        while (running.get()) {
            WinNT.HANDLE pipe;
            try {
                pipe = createSecurePipe();
            } catch (RuntimeException securityError) {
                if (running.get()) System.err.println("[NekoGate] Cannot create a user-restricted IPC pipe: " + securityError);
                sleepQuietly(500);
                continue;
            }
            if (pipe == null || WinBase.INVALID_HANDLE_VALUE.equals(pipe)) {
                if (running.get()) System.err.println("[NekoGate] CreateNamedPipe failed: " + Kernel32.INSTANCE.GetLastError());
                sleepQuietly(500);
                continue;
            }
            openPipes.add(pipe);
            activePipe = pipe;
            ready.countDown();
            try {
                boolean connected = Kernel32.INSTANCE.ConnectNamedPipe(pipe, null)
                        || Kernel32.INSTANCE.GetLastError() == WinError.ERROR_PIPE_CONNECTED;
                if (connected && running.get()) {
                    ScheduledFuture<?> deadline = deadlines.schedule(() -> closeWindowsPipe(pipe),
                            REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    try {
                        clients.execute(() -> handleWindowsClient(pipe, deadline));
                        activePipe = null;
                    } catch (RejectedExecutionException overloaded) {
                        deadline.cancel(false);
                        closeWindowsPipe(pipe);
                        activePipe = null;
                        System.err.println("[NekoGate] IPC client rejected: worker pool is full");
                    }
                } else {
                    closeWindowsPipe(pipe);
                    activePipe = null;
                }
            } catch (RuntimeException | LinkageError error) {
                closeWindowsPipe(pipe);
                activePipe = null;
                if (running.get()) System.err.println("[NekoGate] IPC named-pipe accept failed: " + error);
            }
        }
    }

    /**
     * Creates a protected DACL that grants full pipe access only to the SID
     * running this NekoGate process. PIPE_REJECT_REMOTE_CLIENTS remains an
     * additional remote-client barrier; the DACL protects against other local
     * Windows accounts.
     */
    static String currentProcessUserSid() {
        WinNT.HANDLEByReference tokenReference = new WinNT.HANDLEByReference();
        if (!Advapi32.INSTANCE.OpenProcessToken(
                Kernel32.INSTANCE.GetCurrentProcess(), WinNT.TOKEN_QUERY, tokenReference)) {
            throw new IllegalStateException("OpenProcessToken failed: " + Kernel32.INSTANCE.GetLastError());
        }

        WinNT.HANDLE token = tokenReference.getValue();
        if (token == null || WinBase.INVALID_HANDLE_VALUE.equals(token)) {
            throw new IllegalStateException("OpenProcessToken returned an invalid access-token handle");
        }
        try {
            return Advapi32Util.getTokenAccount(token).sidString;
        } finally {
            if (!Kernel32.INSTANCE.CloseHandle(token)) {
                System.err.println("[NekoGate] Failed to close process access token: " + Kernel32.INSTANCE.GetLastError());
            }
        }
    }

    private static WinNT.HANDLE createSecurePipe() {
        String currentUserSid = currentProcessUserSid();
        String sddl = "D:P(A;;GA;;;" + currentUserSid + ")";
        PointerByReference descriptor = new PointerByReference();
        boolean converted = SddlApi.INSTANCE.ConvertStringSecurityDescriptorToSecurityDescriptor(
                new WString(sddl), 1, descriptor, new IntByReference());
        if (!converted || descriptor.getValue() == null) {
            throw new IllegalStateException("ConvertStringSecurityDescriptorToSecurityDescriptor failed: "
                    + Kernel32.INSTANCE.GetLastError());
        }

        try {
            WinBase.SECURITY_ATTRIBUTES attributes = new WinBase.SECURITY_ATTRIBUTES();
            attributes.dwLength = new WinDef.DWORD(attributes.size());
            attributes.lpSecurityDescriptor = descriptor.getValue();
            attributes.bInheritHandle = false;
            attributes.write();

            return Kernel32.INSTANCE.CreateNamedPipe(
                    WINDOWS_PIPE,
                    WinBase.PIPE_ACCESS_DUPLEX,
                    WinBase.PIPE_TYPE_BYTE | WinBase.PIPE_READMODE_BYTE | WinBase.PIPE_WAIT
                            | WinBase.PIPE_REJECT_REMOTE_CLIENTS,
                    MAX_PIPE_INSTANCES, MAX_REQUEST_BYTES, MAX_REQUEST_BYTES, 0, attributes);
        } finally {
            Pointer allocatedDescriptor = descriptor.getValue();
            if (allocatedDescriptor != null) Kernel32Util.freeLocalMemory(allocatedDescriptor);
        }
    }

    private void handleWindowsClient(WinNT.HANDLE pipe, ScheduledFuture<?> deadline) {
        try {
            String request = readWindowsLine(pipe);
            byte[] response = (process(request) + "\n").getBytes(StandardCharsets.UTF_8);
            IntByReference written = new IntByReference();
            if (!Kernel32.INSTANCE.WriteFile(pipe, response, response.length, written, null)
                    || written.getValue() != response.length) {
                System.err.println("[NekoGate] Failed to write IPC response: " + Kernel32.INSTANCE.GetLastError());
            }
        } catch (IOException error) {
            if (running.get()) System.err.println("[NekoGate] IPC named-pipe request failed: " + error);
        } finally {
            deadline.cancel(false);
            closeWindowsPipe(pipe);
        }
    }

    private void closeWindowsPipe(WinNT.HANDLE pipe) {
        if (pipe == null || !openPipes.remove(pipe)) return;
        Kernel32.INSTANCE.DisconnectNamedPipe(pipe);
        Kernel32.INSTANCE.CloseHandle(pipe);
    }

    private static String readWindowsLine(WinNT.HANDLE pipe) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        while (bytes.size() <= MAX_REQUEST_BYTES) {
            IntByReference read = new IntByReference();
            if (!Kernel32.INSTANCE.ReadFile(pipe, buffer, buffer.length, read, null)) {
                int error = Kernel32.INSTANCE.GetLastError();
                if (error == WinError.ERROR_BROKEN_PIPE) break;
                throw new IOException("ReadFile failed: " + error);
            }
            if (read.getValue() == 0) break;
            for (int i = 0; i < read.getValue(); i++) {
                if (buffer[i] == '\n') return bytes.toString(StandardCharsets.UTF_8);
                if (buffer[i] != '\r') bytes.write(buffer[i]);
            }
        }
        if (bytes.size() > MAX_REQUEST_BYTES) throw new IOException("IPC request exceeds size limit");
        return bytes.size() == 0 ? null : bytes.toString(StandardCharsets.UTF_8);
    }

    private static String readLineLimited(BufferedReader reader) throws IOException {
        StringBuilder line = new StringBuilder();
        int value;
        while ((value = reader.read()) != -1) {
            if (value == '\n') return line.toString();
            if (value != '\r') line.append((char) value);
            if (line.length() > MAX_REQUEST_BYTES) throw new IOException("IPC request exceeds size limit");
        }
        return line.length() == 0 ? null : line.toString();
    }

    private String process(String request) {
        if (request == null || request.isBlank() || request.length() > MAX_REQUEST_BYTES) {
            JsonObject response = new JsonObject();
            response.addProperty("ok", false);
            response.addProperty("message", "empty or oversized request");
            return response.toString();
        }
        try {
            return handler.apply(request);
        } catch (RuntimeException error) {
            JsonObject response = new JsonObject();
            response.addProperty("ok", false);
            response.addProperty("message", error.getMessage() == null ? error.toString() : error.getMessage());
            return response.toString();
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static void sleepQuietly(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    @Override
    public void close() {
        running.set(false);
        WinNT.HANDLE pipe = activePipe;
        if (pipe != null) {
            activePipe = null;
            closeWindowsPipe(pipe);
        }
        ServerSocketChannel server = unixServer;
        if (server != null) try { server.close(); } catch (IOException ignored) { }
        for (WinNT.HANDLE openPipe : openPipes.toArray(WinNT.HANDLE[]::new)) closeWindowsPipe(openPipe);
        clients.shutdownNow();
        deadlines.shutdownNow();
        Thread worker = thread;
        if (worker != null) worker.interrupt();
        try { Files.deleteIfExists(UNIX_SOCKET); } catch (IOException ignored) { }
    }
}
