package lk.quizlink.host;

/**
 * The host dashboard's session state machine:
 * <pre>
 *   NO_ROOM --createRoom ok--> ROOM_CREATED --startQuiz ok--> RUNNING --endQuiz ok / QUIZ_ENDED--> ENDED
 *      ^                                                                                         |
 *      +------------------------- disconnect (from any state) ----------------------------------+
 *   ENDED --createRoom ok--> ROOM_CREATED   (the host can run a new room without reconnecting)
 * </pre>
 * Each state says which session buttons are enabled. Being connected is a separate condition the
 * dashboard combines with these rules; the announcement button does not need a server connection
 * because multicast goes straight to the LAN.
 */
public enum HostSessionState {
    NO_ROOM,
    ROOM_CREATED,
    RUNNING,
    ENDED;

    /** A new room can be created when there is none yet, or when the previous quiz has ended. */
    public boolean canCreateRoom() {
        return this == NO_ROOM || this == ENDED;
    }

    public boolean canStartQuiz() {
        return this == ROOM_CREATED;
    }

    public boolean canEndQuiz() {
        return this == RUNNING;
    }

    /** Announcements need a room code to address, so any state that has one allows them. */
    public boolean canAnnounce() {
        return this != NO_ROOM;
    }
}
