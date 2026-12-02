package lk.quizlink.host.integration;

import com.google.gson.JsonObject;
import lk.quizlink.common.model.LeaderboardEntry;
import lk.quizlink.common.model.Question;
import lk.quizlink.common.model.Quiz;
import lk.quizlink.common.protocol.Message;
import lk.quizlink.common.protocol.MessageCodec;
import lk.quizlink.common.protocol.MessageType;
import lk.quizlink.host.HostEvents;
import lk.quizlink.host.HostException;
import lk.quizlink.host.TcpHostGateway;
import lk.quizlink.multicast.Announcement;
import lk.quizlink.multicast.AnnouncementListener;
import lk.quizlink.multicast.AnnouncementSender;
import lk.quizlink.multicast.MulticastInterfaces;
import lk.quizlink.student.StudentTcpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * End-to-end checks of the host side against a real {@link lk.quizlink.server.NioServer}.
 * <p>
 * <b>CASE 2:</b> {@code ServerApplication} on main registers no quiz handlers yet, so the server
 * here is {@link StandInServerWiring}: the real NioServer, LobbyService and QuizEngine plus
 * test-scope handlers. The clients are the real {@link TcpHostGateway} (Member 5) and the real
 * {@link StudentTcpClient} (Member 1). Every test uses a fresh server on a free port (port 0).
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class HostEndToEndTest {

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final MessageCodec CODEC = new MessageCodec();
    private static final String TEST_GROUP = "239.10.10.11";
    private static final int TEST_MULTICAST_PORT = 5099;

    private StandInServerWiring server;
    private TcpHostGateway host;
    private final MessageInbox hostEvents = new MessageInbox();
    private final List<TestStudent> students = new ArrayList<>();

    /** Two questions so a LEADERBOARD (not QUIZ_ENDED) follows the first one. 5 s is the shortest sensible limit. */
    private static Quiz tinyQuiz() {
        return new Quiz("e2e-quiz", "E2E Networking", List.of(
                new Question("q1", "Which protocol is connection-oriented?", List.of("TCP", "UDP"), 0, 5, 10),
                new Question("q2", "Which port does QuizLink TCP use?", List.of("5000", "80"), 0, 5, 10)));
    }

    @BeforeEach
    void startServerAndHost() throws Exception {
        // Long intermission: question 2 must not open while the test is still checking question 1.
        server = new StandInServerWiring(0, Duration.ofSeconds(20));
        server.start();
        host = new TcpHostGateway("127.0.0.1", server.port());
        host.setEventListener(hostEvents::add);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (TestStudent student : students) {
            student.close();
        }
        if (host != null) {
            host.close();
        }
        if (server != null) {
            server.close();
        }
    }

    // =====================================================================================
    // 1. create room -> join -> host sees the roster
    // =====================================================================================

    @Test
    void hostCreatesRoomStudentJoinsAndHostSeesRoster() throws Exception {
        String roomCode = host.createRoom(tinyQuiz()).get(5, TimeUnit.SECONDS);
        assertTrue(roomCode.matches("[A-Z0-9]{6}"), "room code: " + roomCode);

        TestStudent alice = newStudent();
        String aliceId = alice.join(roomCode, "Alice");
        assertFalse(aliceId.isBlank());

        HostEvents.Roster roster = HostEvents.parseRoster(awaitRosterOfSize(1));
        assertEquals(roomCode, roster.roomCode());
        assertEquals("Alice", roster.participants().get(0).displayName());
        assertEquals(aliceId, roster.participants().get(0).id());
    }

    // =====================================================================================
    // 2. full quiz flow: QUESTION -> answer -> LEADERBOARD -> end -> QUIZ_ENDED to both
    // =====================================================================================

    @Test
    void fullQuizFlowReachesHostAndStudent() throws Exception {
        String roomCode = host.createRoom(tinyQuiz()).get(5, TimeUnit.SECONDS);
        TestStudent alice = newStudent();
        String aliceId = alice.join(roomCode, "Alice");
        awaitRosterOfSize(1);

        host.startQuiz(roomCode).get(5, TimeUnit.SECONDS); // completes on the PONG acknowledgement

        Message question = alice.event(MessageType.QUESTION);
        String rawJson = CODEC.encode(question);
        assertFalse(rawJson.contains("correctOptionIndex"), "answer key leaked to student: " + rawJson);
        String questionId = question.payload().getAsJsonObject("question").get("id").getAsString();
        assertEquals("q1", questionId);

        Message hostQuestion = hostEvents.await(m -> m.type() == MessageType.QUESTION, WAIT, "host QUESTION");
        assertEquals("Question 1/2: Which protocol is connection-oriented?",
                HostEvents.formatQuestion(HostEvents.parseQuestion(hostQuestion)));

        // The payload tries to claim someone else's identity; the server must ignore it.
        JsonObject answer = new JsonObject();
        answer.addProperty("roomCode", roomCode);
        answer.addProperty("questionId", questionId);
        answer.addProperty("selectedOptionIndex", 0);
        answer.addProperty("participantId", "forged-participant");
        alice.send(MessageType.SUBMIT_ANSWER, "ans-1", answer);
        Message result = alice.reply("ans-1");
        assertEquals(MessageType.ANSWER_RESULT, result.type());
        assertTrue(result.payload().get("accepted").getAsBoolean(), result.toString());

        // Everyone answered, so the question closes early and a LEADERBOARD follows.
        HostEvents.Standings studentBoard = HostEvents.parseStandings(alice.event(MessageType.LEADERBOARD));
        assertFalse(studentBoard.isFinal());
        LeaderboardEntry first = studentBoard.entries().get(0);
        assertEquals(aliceId, first.participantId(), "score must be credited to the connection's own participant");
        assertEquals(10, first.score());
        hostEvents.await(m -> m.type() == MessageType.LEADERBOARD, WAIT, "host LEADERBOARD");

        host.endQuiz(roomCode).get(5, TimeUnit.SECONDS);

        Message hostEnded = hostEvents.await(m -> m.type() == MessageType.QUIZ_ENDED, WAIT, "host QUIZ_ENDED");
        assertEquals("", hostEnded.requestId(), "QUIZ_ENDED is an unsolicited event");
        HostEvents.Standings finalBoard = HostEvents.parseStandings(hostEnded);
        assertTrue(finalBoard.isFinal());
        assertEquals(10, finalBoard.entries().get(0).score());
        assertEquals(MessageType.QUIZ_ENDED, alice.event(MessageType.QUIZ_ENDED).type());
    }

    // =====================================================================================
    // 3. invalid room code
    // =====================================================================================

    @Test
    void joiningInvalidRoomGivesInvalidRoomAndServerKeepsWorking() throws Exception {
        TestStudent bob = newStudent();
        JsonObject unknown = new JsonObject();
        unknown.addProperty("roomCode", "ZZ99ZZ");
        unknown.addProperty("displayName", "Bob");
        bob.send(MessageType.JOIN_ROOM, "join-unknown", unknown);
        assertError(bob.reply("join-unknown"), "INVALID_ROOM");

        JsonObject malformed = new JsonObject();
        malformed.addProperty("roomCode", "not a code!");
        malformed.addProperty("displayName", "Bob");
        bob.send(MessageType.JOIN_ROOM, "join-malformed", malformed);
        assertError(bob.reply("join-malformed"), "INVALID_ROOM");

        // Same connection is still served, and the host can still create a room.
        bob.send(MessageType.PING, "ping-1", new JsonObject());
        assertEquals(MessageType.PONG, bob.reply("ping-1").type());
        assertTrue(host.createRoom(tinyQuiz()).get(5, TimeUnit.SECONDS).matches("[A-Z0-9]{6}"));
    }

    // =====================================================================================
    // 4. host authorization
    // =====================================================================================

    @Test
    void onlyTheRoomsHostMayStartOrEndIt() throws Exception {
        String roomCode = host.createRoom(tinyQuiz()).get(5, TimeUnit.SECONDS);
        TestStudent intruder = newStudent();
        JsonObject payload = new JsonObject();
        payload.addProperty("roomCode", roomCode);

        intruder.send(MessageType.START_QUIZ, "steal-start", payload);
        assertError(intruder.reply("steal-start"), "FORBIDDEN");
        intruder.send(MessageType.END_QUIZ, "steal-end", payload);
        assertError(intruder.reply("steal-end"), "FORBIDDEN");

        JsonObject unknownRoom = new JsonObject();
        unknownRoom.addProperty("roomCode", "ZZ99ZZ");
        intruder.send(MessageType.START_QUIZ, "start-unknown", unknownRoom);
        assertError(intruder.reply("start-unknown"), "INVALID_ROOM");

        // The real host is authorized; the engine's own rule (no participants yet) reaches it as a HostException.
        ExecutionException noStudents = assertThrows(ExecutionException.class,
                () -> host.startQuiz(roomCode).get(5, TimeUnit.SECONDS));
        HostException cause = assertInstanceOf(HostException.class, noStudents.getCause());
        assertEquals("INVALID_MESSAGE", cause.getCode());
    }

    // =====================================================================================
    // 5. abrupt student disconnect
    // =====================================================================================

    @Test
    void abruptStudentDisconnectUpdatesHostRoster() throws Exception {
        String roomCode = host.createRoom(tinyQuiz()).get(5, TimeUnit.SECONDS);
        TestStudent alice = newStudent();
        alice.join(roomCode, "Alice");
        awaitRosterOfSize(1); // consume it, so the later size-1 roster we wait for is the fresh one
        TestStudent bob = newStudent();
        bob.join(roomCode, "Bob");
        awaitRosterOfSize(2);

        bob.close(); // no LEAVE_ROOM: the socket just disappears

        HostEvents.Roster after = HostEvents.parseRoster(awaitRosterOfSize(1));
        assertEquals("Alice", after.participants().get(0).displayName());

        // Server still running: the remaining student is served and a newcomer can join.
        alice.send(MessageType.PING, "ping-alive", new JsonObject());
        assertEquals(MessageType.PONG, alice.reply("ping-alive").type());
        newStudent().join(roomCode, "Cara");
        awaitRosterOfSize(2);
    }

    // =====================================================================================
    // 6. multicast announcement for the live room
    // =====================================================================================

    @Test
    void multicastAnnouncementReachesSubscribersOfThatRoomOnly() throws Exception {
        NetworkInterface nif = MulticastInterfaces.defaultInterface();
        assumeTrue(nif != null && canJoinMulticast(nif), "Multicast is not available on this machine/network");

        String roomCode = host.createRoom(tinyQuiz()).get(5, TimeUnit.SECONDS);
        String marker = UUID.randomUUID().toString().substring(0, 8);
        String text = "Quiz starts in 1 minute [" + marker + "]";

        LinkedBlockingQueue<Announcement> forThisRoom = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<Announcement> forOtherRoom = new LinkedBlockingQueue<>();
        InetAddress group = InetAddress.getByName(TEST_GROUP);

        try (AnnouncementListener subscribed = new AnnouncementListener(roomCode, forThisRoom::add, group, TEST_MULTICAST_PORT, nif);
             AnnouncementListener otherRoom = new AnnouncementListener("ZZ99ZZ", forOtherRoom::add, group, TEST_MULTICAST_PORT, nif);
             MulticastSocket raw = joinedRawSocket(group, nif);
             AnnouncementSender sender = new AnnouncementSender(group, TEST_MULTICAST_PORT, nif)) {
            subscribed.start();
            otherRoom.start();

            sender.send(new Announcement(roomCode, text));

            Announcement received = forThisRoom.poll(3, TimeUnit.SECONDS);
            assertNotNull(received, "subscribed listener did not receive the announcement within 3 s");
            assertEquals(roomCode, received.roomCode());
            assertEquals(text, received.text());

            // Inspect the exact bytes on the wire: an ANNOUNCEMENT with roomCode + text and nothing else.
            Message onTheWire = receiveRawContaining(raw, marker);
            assertEquals(MessageType.ANNOUNCEMENT, onTheWire.type());
            assertEquals(Set.of("roomCode", "text"), onTheWire.payload().keySet());
            String rawJson = CODEC.encode(onTheWire);
            for (String forbidden : List.of("correctOptionIndex", "selectedOptionIndex", "score", "entries", "participantId")) {
                assertFalse(rawJson.contains(forbidden), "announcement must not carry quiz data: " + forbidden);
            }

            assertNull(forOtherRoom.poll(1, TimeUnit.SECONDS), "listener for another room must not receive it");
        }
    }

    // =====================================================================================
    // 7. host disconnect closes the room
    // =====================================================================================

    @Test
    void hostDisconnectClosesRoomAndNotifiesStudents() throws Exception {
        String roomCode = host.createRoom(tinyQuiz()).get(5, TimeUnit.SECONDS);
        TestStudent alice = newStudent();
        alice.join(roomCode, "Alice");
        awaitRosterOfSize(1);

        host.close();

        Message closed = alice.inbox.await(m -> m.type() == MessageType.ERROR, WAIT, "room-closed ERROR");
        assertError(closed, "INVALID_ROOM");
        assertEquals("", closed.requestId());

        TestStudent late = newStudent();
        JsonObject join = new JsonObject();
        join.addProperty("roomCode", roomCode);
        join.addProperty("displayName", "Late");
        late.send(MessageType.JOIN_ROOM, "join-closed", join);
        assertError(late.reply("join-closed"), "INVALID_ROOM");
    }

    // =====================================================================================
    // helpers
    // =====================================================================================

    private TestStudent newStudent() throws IOException {
        TestStudent student = new TestStudent(server.port());
        students.add(student);
        return student;
    }

    private Message awaitRosterOfSize(int size) throws InterruptedException {
        return hostEvents.await(m -> m.type() == MessageType.PARTICIPANTS_UPDATED
                        && HostEvents.parseRoster(m).participants().size() == size,
                WAIT, "host PARTICIPANTS_UPDATED with " + size + " participant(s)");
    }

    private static void assertError(Message message, String expectedCode) {
        assertEquals(MessageType.ERROR, message.type(), message.toString());
        assertEquals(expectedCode, message.payload().get("code").getAsString(), message.toString());
    }

    private static boolean canJoinMulticast(NetworkInterface nif) {
        try (MulticastSocket probe = new MulticastSocket(null)) {
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress(0));
            InetSocketAddress groupAddress = new InetSocketAddress(InetAddress.getByName(TEST_GROUP), 0);
            probe.joinGroup(groupAddress, nif);
            probe.leaveGroup(groupAddress, nif);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static MulticastSocket joinedRawSocket(InetAddress group, NetworkInterface nif) throws IOException {
        MulticastSocket socket = new MulticastSocket(null);
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(TEST_MULTICAST_PORT));
        socket.joinGroup(new InetSocketAddress(group, TEST_MULTICAST_PORT), nif);
        socket.setSoTimeout(500);
        return socket;
    }

    private static Message receiveRawContaining(MulticastSocket socket, String marker) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        byte[] buffer = new byte[2048];
        while (System.nanoTime() < deadline) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException e) {
                continue;
            }
            String line = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
            if (line.contains(marker)) {
                return CODEC.decode(line);
            }
        }
        throw new AssertionError("raw multicast socket did not see the announcement within 3 s");
    }

    /** A real StudentTcpClient with a reader thread that collects everything the server sends. */
    private static final class TestStudent implements AutoCloseable {
        private final StudentTcpClient client;
        private final MessageInbox inbox = new MessageInbox();
        private final Thread reader;

        TestStudent(int port) throws IOException {
            client = StudentTcpClient.connect("127.0.0.1", port);
            reader = new Thread(() -> {
                try {
                    while (true) {
                        inbox.add(client.receive());
                    }
                } catch (IOException closed) {
                    // socket closed: test finished or simulated disconnect
                }
            }, "e2e-student-reader");
            reader.setDaemon(true);
            reader.start();
        }

        void send(MessageType type, String requestId, JsonObject payload) throws IOException {
            client.send(Message.of(type, requestId, payload));
        }

        Message reply(String requestId) throws InterruptedException {
            return inbox.await(m -> requestId.equals(m.requestId()), WAIT, "reply to " + requestId);
        }

        Message event(MessageType type) throws InterruptedException {
            return inbox.await(m -> m.type() == type, WAIT, type.toString());
        }

        /** Sends JOIN_ROOM, asserts ROOM_JOINED and returns the server-assigned participant ID. */
        String join(String roomCode, String displayName) throws Exception {
            String requestId = "join-" + displayName;
            JsonObject payload = new JsonObject();
            payload.addProperty("roomCode", roomCode);
            payload.addProperty("displayName", displayName);
            send(MessageType.JOIN_ROOM, requestId, payload);
            Message reply = reply(requestId);
            assertEquals(MessageType.ROOM_JOINED, reply.type(), reply.toString());
            assertEquals(roomCode, reply.payload().get("roomCode").getAsString());
            return reply.payload().getAsJsonObject("participant").get("id").getAsString();
        }

        @Override
        public void close() throws Exception {
            client.close();
            reader.join(1_000);
        }
    }
}
