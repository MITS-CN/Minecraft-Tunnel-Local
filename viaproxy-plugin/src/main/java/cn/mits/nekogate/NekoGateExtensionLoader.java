package cn.mits.nekogate;

import cn.mits.nekogate.api.NekoGateAPI;
import cn.mits.nekogate.api.NekoGateExtension;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.ServiceLoader;
import java.util.ServiceConfigurationError;

final class NekoGateExtensionLoader implements AutoCloseable {
    private final List<NekoGateExtension> loaded = new ArrayList<>();
    private URLClassLoader classLoader;
    private final NekoGateDiagnosticLogger diagnostics;

    NekoGateExtensionLoader(NekoGateDiagnosticLogger diagnostics) {
        this.diagnostics = diagnostics;
    }

    void load(Path directory, NekoGateAPI api) {
        try {
            Files.createDirectories(directory);
            List<URL> jars;
            try (var paths = Files.list(directory)) {
                jars = paths.filter(path -> path.getFileName().toString().toLowerCase().endsWith(".jar"))
                        .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                        .map(path -> {
                            try { return path.toUri().toURL(); }
                            catch (IOException e) { throw new IllegalStateException(e); }
                        }).toList();
            }
            if (jars.isEmpty()) {
                System.out.println("[NekoGate] No Java extensions found in " + directory);
                return;
            }

            this.classLoader = new URLClassLoader(jars.toArray(URL[]::new), NekoGateExtension.class.getClassLoader());
            for (NekoGateExtension extension : ServiceLoader.load(NekoGateExtension.class, this.classLoader)) {
                try {
                    extension.onEnable(api);
                    this.loaded.add(extension);
                    System.out.println("[NekoGate] Enabled extension: " + extension.getClass().getName());
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    if (this.diagnostics != null) this.diagnostics.error("extension.enable_interrupted",
                            java.util.Map.of("extension", extension.getClass().getName()), error);
                    return;
                } catch (Exception | LinkageError | ServiceConfigurationError error) {
                    if (this.diagnostics != null) this.diagnostics.error("extension.enable_failed",
                            java.util.Map.of("extension", extension.getClass().getName()), error);
                }
            }
        } catch (Exception | LinkageError | ServiceConfigurationError error) {
            if (this.diagnostics != null) this.diagnostics.error("extension.discovery_failed",
                    java.util.Map.of("directory", directory.toAbsolutePath()), error);
        }
    }

    @Override
    public void close() {
        for (int i = this.loaded.size() - 1; i >= 0; i--) {
            NekoGateExtension extension = this.loaded.get(i);
            try { extension.onDisable(); }
            catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                if (this.diagnostics != null) this.diagnostics.error("extension.disable_interrupted",
                        java.util.Map.of("extension", extension.getClass().getName()), error);
            } catch (Exception | LinkageError | ServiceConfigurationError error) {
                if (this.diagnostics != null) this.diagnostics.error("extension.disable_failed",
                        java.util.Map.of("extension", extension.getClass().getName()), error);
            }
        }
        this.loaded.clear();
        if (this.classLoader != null) {
            try { this.classLoader.close(); }
            catch (IOException error) {
                if (this.diagnostics != null) this.diagnostics.error("extension.classloader_close_failed",
                        java.util.Map.of(), error);
            }
            this.classLoader = null;
        }
    }
}
