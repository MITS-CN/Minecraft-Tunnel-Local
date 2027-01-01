package dev.xd1137.playerkernel.viaproxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerKernelLogConfigTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void enablesPacketTraceWhenNekoGateConfigEnablesIt() throws IOException {
        Path configFile = this.temporaryDirectory.resolve("config.properties");
        Files.writeString(configFile, """
                logging.enabled=true
                debug.nbt=false
                debug.packet_trace=true
                """, StandardCharsets.UTF_8);

        assertTrue(PlayerKernelLog.readPacketTraceSetting(configFile));
    }

    @Test
    void respectsExplicitlyDisabledPacketTraceSetting() throws IOException {
        Path configFile = this.temporaryDirectory.resolve("config.properties");
        Files.writeString(configFile, """
                debug.packet_trace=false
                """, StandardCharsets.UTF_8);

        assertFalse(PlayerKernelLog.readPacketTraceSetting(configFile));
    }

    @Test
    void disablesPacketTraceWhenConfigOrSettingIsMissing() {
        assertFalse(PlayerKernelLog.readPacketTraceSetting(
                this.temporaryDirectory.resolve("missing.properties")));

        Path configFile = this.temporaryDirectory.resolve("config.properties");
        assertFalse(PlayerKernelLog.readPacketTraceSetting(configFile));
    }

    @Test
    void disablesPacketTraceWhenSettingIsNotTrue() throws IOException {
        Path configFile = this.temporaryDirectory.resolve("config.properties");
        Files.writeString(configFile, "debug.packet_trace=perhaps\n", StandardCharsets.UTF_8);

        assertFalse(PlayerKernelLog.readPacketTraceSetting(configFile));
    }
}
