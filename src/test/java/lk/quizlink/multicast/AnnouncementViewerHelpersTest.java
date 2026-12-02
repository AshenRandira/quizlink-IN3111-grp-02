package lk.quizlink.multicast;

import org.junit.jupiter.api.Test;

import java.time.LocalTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Pure helpers behind AnnouncementViewerApp and the interface chooser (no Swing, no network). */
class AnnouncementViewerHelpersTest {

    @Test
    void blankRoomFilterMeansAllRooms() {
        assertNull(AnnouncementViewerApp.normalizeRoomFilter(null));
        assertNull(AnnouncementViewerApp.normalizeRoomFilter(""));
        assertNull(AnnouncementViewerApp.normalizeRoomFilter("   "));
    }

    @Test
    void roomFilterIsTrimmedAndUpperCased() {
        assertEquals("AB12CD", AnnouncementViewerApp.normalizeRoomFilter("  ab12cd "));
    }

    @Test
    void formatsReceivedLine() {
        assertEquals("[09:05:07] AB12CD  Quiz starts soon",
                AnnouncementViewerApp.formatLine(LocalTime.of(9, 5, 7), new Announcement("AB12CD", "Quiz starts soon")));
    }

    @Test
    void interfaceLabel() {
        assertEquals("Wi-Fi (192.168.1.23)", MulticastInterfaces.label("Wi-Fi", "192.168.1.23"));
        assertEquals("Wi-Fi", MulticastInterfaces.label("Wi-Fi", null));
        assertEquals("System default (10.0.0.2)", MulticastInterfaces.label(" ", "10.0.0.2"));
        assertEquals("System default", MulticastInterfaces.describe(null));
    }
}
