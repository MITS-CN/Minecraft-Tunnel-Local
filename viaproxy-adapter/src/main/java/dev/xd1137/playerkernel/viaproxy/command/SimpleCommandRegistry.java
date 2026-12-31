package dev.xd1137.playerkernel.viaproxy.command;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Thread-safe in-memory registry with explicit per-plugin ownership. */
public final class SimpleCommandRegistry implements CommandRegistry {
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    @Override
    public synchronized Registration register(String ownerId, CommandSpec command) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException("ownerId must not be blank");
        }
        Objects.requireNonNull(command, "command");
        String rootName = command.root().name();
        if (entries.containsKey(rootName)) {
            Entry existing = entries.get(rootName);
            throw new IllegalStateException("Command '/" + rootName
                    + "' is already registered by '" + existing.ownerId + "'");
        }
        Entry entry = new Entry(ownerId, command);
        entries.put(rootName, entry);
        return new RegistrationHandle(rootName, entry);
    }

    @Override
    public synchronized Optional<CommandSpec> find(String rootName) {
        Entry entry = entries.get(rootName);
        return entry == null ? Optional.empty() : Optional.of(entry.command);
    }

    @Override
    public synchronized Collection<CommandSpec> commands() {
        return entries.values().stream().map(entry -> entry.command).toList();
    }

    @Override
    public synchronized boolean unregister(String ownerId, String rootName) {
        Entry entry = entries.get(rootName);
        if (entry == null || !entry.ownerId.equals(ownerId)) return false;
        entries.remove(rootName);
        return true;
    }

    @Override
    public synchronized int unregisterAll(String ownerId) {
        Objects.requireNonNull(ownerId, "ownerId");
        int before = entries.size();
        entries.entrySet().removeIf(entry -> entry.getValue().ownerId.equals(ownerId));
        return before - entries.size();
    }

    private static final class Entry {
        private final String ownerId;
        private final CommandSpec command;

        private Entry(String ownerId, CommandSpec command) {
            this.ownerId = ownerId;
            this.command = command;
        }
    }

    private final class RegistrationHandle implements Registration {
        private final String rootName;
        private final Entry entry;
        private boolean closed;

        private RegistrationHandle(String rootName, Entry entry) {
            this.rootName = rootName;
            this.entry = entry;
        }

        @Override
        public String ownerId() { return entry.ownerId; }

        @Override
        public String rootName() { return rootName; }

        @Override
        public void close() {
            synchronized (SimpleCommandRegistry.this) {
                if (closed) return;
                closed = true;
                // Do not remove a later registration that happens to reuse this name.
                if (entries.get(rootName) == entry) entries.remove(rootName);
            }
        }
    }
}
