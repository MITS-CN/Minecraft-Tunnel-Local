package cn.mits.nekogate;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

final class NekoGateIpcServerWindowsSecurityTest {
    @Test
    void resolvesCurrentUserSidFromTheProcessAccessToken() {
        assumeTrue(System.getProperty("os.name", "").toLowerCase().contains("win"),
                "Windows access-token integration test");

        String sid = NekoGateIpcServer.currentProcessUserSid();

        assertTrue(sid.matches("S-\\d-\\d+(?:-\\d+)+"),
                () -> "Expected a Windows SID, got: " + sid);
    }
}
