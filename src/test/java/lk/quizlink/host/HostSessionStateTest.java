package lk.quizlink.host;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostSessionStateTest {

    @Test
    void noRoomOnlyAllowsCreate() {
        HostSessionState s = HostSessionState.NO_ROOM;
        assertTrue(s.canCreateRoom());
        assertFalse(s.canStartQuiz());
        assertFalse(s.canEndQuiz());
        assertFalse(s.canAnnounce());
    }

    @Test
    void roomCreatedAllowsStartAndAnnounce() {
        HostSessionState s = HostSessionState.ROOM_CREATED;
        assertFalse(s.canCreateRoom());
        assertTrue(s.canStartQuiz());
        assertFalse(s.canEndQuiz());
        assertTrue(s.canAnnounce());
    }

    @Test
    void runningAllowsEndAndAnnounce() {
        HostSessionState s = HostSessionState.RUNNING;
        assertFalse(s.canCreateRoom());
        assertFalse(s.canStartQuiz());
        assertTrue(s.canEndQuiz());
        assertTrue(s.canAnnounce());
    }

    @Test
    void endedAllowsNewRoomButNotStartOrEnd() {
        HostSessionState s = HostSessionState.ENDED;
        assertTrue(s.canCreateRoom());
        assertFalse(s.canStartQuiz());
        assertFalse(s.canEndQuiz());
        assertTrue(s.canAnnounce());
    }
}
