package cn.mits.nekogate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlayerActivityLoggerConfigTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void createsPacketTraceEnabledByDefault() throws IOException {
        new PlayerActivityLogger(this.temporaryDirectory);

        Properties config = loadConfig();
        assertEquals("true", config.getProperty("debug.packet_trace"));
        assertEquals("false", config.getProperty("logging.enabled"));
    }

    @Test
    void migratesExistingConfigWithoutOverwritingOtherSettings() throws IOException {
        Path configFile = this.temporaryDirectory.resolve("config.properties");
        Files.writeString(configFile, """
                logging.enabled=true
                debug.nbt=false
                debug.login=false
                """, StandardCharsets.UTF_8);

        new PlayerActivityLogger(this.temporaryDirectory);

        Properties config = loadConfig();
        assertEquals("true", config.getProperty("debug.packet_trace"));
        assertEquals("true", config.getProperty("logging.enabled"));
        assertEquals("false", config.getProperty("debug.nbt"));
        assertEquals("false", config.getProperty("debug.login"));
    }

    @Test
    void preservesExplicitlyDisabledPacketTraceSetting() throws IOException {
        Path configFile = this.temporaryDirectory.resolve("config.properties");
        Files.writeString(configFile, """
                logging.enabled=true
                debug.packet_trace=false
                """, StandardCharsets.UTF_8);

        new PlayerActivityLogger(this.temporaryDirectory);

        assertEquals("false", loadConfig().getProperty("debug.packet_trace"));
    }

    private Properties loadConfig() throws IOException {
        Properties config = new Properties();
        try (var reader = Files.newBufferedReader(
                this.temporaryDirectory.resolve("config.properties"), StandardCharsets.UTF_8)) {
            config.load(reader);
        }
        return config;
    }
}
