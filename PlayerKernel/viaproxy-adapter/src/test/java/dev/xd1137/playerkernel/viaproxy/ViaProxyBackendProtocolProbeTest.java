package dev.xd1137.playerkernel.viaproxy;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ViaProxyBackendProtocolProbeTest {
    @Test
    void readsProtocolFromTheBackendVersionObject() throws IOException {
        final String status = "{\"version\":{\"name\":\"1.20.1\",\"protocol\":763},"
                + "\"players\":{\"max\":20,\"online\":0},\"description\":{\"text\":\"768\"}}";

        assertEquals(763, ViaProxyBackendProtocolProbe.parseProtocol(status));
    }

    @Test
    void acceptsAWhitespaceSeparatedAndUnknownProtocolNumberForCallerValidation() throws IOException {
        assertEquals(999_999, ViaProxyBackendProtocolProbe.parseProtocol(
                "{ \"version\" : { \"protocol\" : 999999 } }"));
    }

    @Test
    void rejectsMissingOrMalformedVersionMetadata() {
        for (final String status : new String[]{
                "{\"players\":{}}",
                "{\"version\":{\"name\":\"1.20.1\"}}",
                "{\"version\":\"1.20.1\"}",
                "{\"version\":{\"name\":\"1.20.1\",\"protocol\":\"763\"}}",
                "{\"version\":{\"name\":\"1.20.1\"},\"protocol\":763}"
        }) {
            assertThrows(IOException.class,
                    () -> ViaProxyBackendProtocolProbe.parseProtocol(status), status);
        }
    }

    @Test
    void rejectsANonNumericProtocolWithoutSilentlyFallingBack() {
        final IOException failure = assertThrows(IOException.class,
                () -> ViaProxyBackendProtocolProbe.parseProtocol(
                        "{\"version\":{\"protocol\":763x}}"));
        assertTrue(failure.getMessage().contains("no protocol number"));
    }
}
