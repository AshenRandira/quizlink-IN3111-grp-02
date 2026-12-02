package lk.quizlink.host;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HostLaunchOptionsTest {

    @Test
    void noArgumentsGiveDefaults() {
        assertEquals(new HostLaunchOptions("localhost", 5000, false), HostLaunchOptions.parse(new String[0]));
        assertEquals(HostLaunchOptions.defaults(), HostLaunchOptions.parse(null));
    }

    @Test
    void hostOnly() {
        assertEquals(new HostLaunchOptions("192.168.1.20", 5000, false),
                HostLaunchOptions.parse(new String[]{"192.168.1.20"}));
    }

    @Test
    void hostPortAndOfflineInAnyOrder() {
        HostLaunchOptions expected = new HostLaunchOptions("10.0.0.5", 6000, true);
        assertEquals(expected, HostLaunchOptions.parse(new String[]{"10.0.0.5", "6000", "--offline"}));
        assertEquals(expected, HostLaunchOptions.parse(new String[]{"--offline", "10.0.0.5", "6000"}));
        assertEquals(expected, HostLaunchOptions.parse(new String[]{"10.0.0.5", "--OFFLINE", "6000"}));
    }

    @Test
    void offlineOnly() {
        assertEquals(new HostLaunchOptions("localhost", 5000, true),
                HostLaunchOptions.parse(new String[]{"--offline"}));
    }

    @Test
    void rejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> HostLaunchOptions.parse(new String[]{"h", "port"}));
        assertThrows(IllegalArgumentException.class, () -> HostLaunchOptions.parse(new String[]{"h", "70000"}));
        assertThrows(IllegalArgumentException.class, () -> HostLaunchOptions.parse(new String[]{"h", "0"}));
        assertThrows(IllegalArgumentException.class, () -> HostLaunchOptions.parse(new String[]{"h", "1", "x"}));
        assertThrows(IllegalArgumentException.class, () -> HostLaunchOptions.parse(new String[]{"--verbose"}));
    }
}
