package lk.quizlink.server;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import lk.quizlink.common.model.Question;
import lk.quizlink.common.model.Quiz;
import lk.quizlink.common.protocol.Message;
import lk.quizlink.common.protocol.MessageCodec;
import lk.quizlink.common.protocol.MessageType;
import lk.quizlink.discovery.DiscoveryResult;
import lk.quizlink.discovery.UdpDiscoveryClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for the production {@link QuizLinkServer} wiring:
 * TCP NIO server + LobbyService + QuizEngine + UdpDiscoveryServer.
 */
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class ServerIntegrationTest {

    private static final MessageCodec CODEC = new MessageCodec();
    private static final Gson GSON = new Gson();
    private static final Duration WAIT = Duration.ofSeconds(5);

    private QuizLinkServer server;
    private Thread serverThread;
    private final List<TestClient> clients = new ArrayList<>();

    private static Quiz sampleQuiz() {
        return new Quiz("srv-int-quiz", "Server Integration Quiz", List.of(
                new Question("q1", "Which layer is TCP?", List.of("Transport", "Network"), 0, 5, 10),
                new Question("q2", "Default QuizLink TCP port?", List.of("5000", "8080"), 0, 5, 10)));
    }

    @BeforeEach
    void startServer() throws IOException {
        server = new QuizLinkServer(0, 0, Duration.ofSeconds(20));
        server.open();
        serverThread = new Thread(server::run, "test-quizlink-server");
        serverThread.start();
    }

    @AfterEach
    void stopServer() throws InterruptedException {
        for (TestClient client : clients) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
        if (serverThread != null) {
            serverThread.join(3_000);
        }
    }

    @Test
    void udpDiscoveryAdvertisesActualTcpPort() throws IOException {
        int discoveryPort = server.getDiscoveryPort();
        assertTrue(discoveryPort > 0, "UDP discovery should bind an ephemeral port");

        UdpDiscoveryClient discovery = new UdpDiscoveryClient(
                InetAddress.getLoopbackAddress(), discoveryPort, Duration.ofSeconds(2));
        Optional<DiscoveryResult> result = discovery.discover();
        assertTrue(result.isPresent(), "Expected UDP discovery reply");
        assertEquals(server.getTcpPort(), result.get().tcpPort());
    }

    @Test
    void fullQuizLifecycleWorksAcrossHostAndStudents() throws Exception {
        TestClient host = connect();
        String roomCode = createRoom(host, "host-1");

        TestClient alice = connect();
        String aliceId = joinRoom(alice, roomCode, "Alice", "join-a");
        awaitEvent(host, MessageType.PARTICIPANTS_UPDATED);
        awaitEvent(alice, MessageType.PARTICIPANTS_UPDATED);

        // Start quiz -> host gets PONG ack, both receive QUESTION without answer key
        JsonObject roomPayload = new JsonObject();
        roomPayload.addProperty("roomCode", roomCode);
        host.send(Message.of(MessageType.START_QUIZ, "start-1", roomPayload));
        assertEquals(MessageType.PONG, awaitReply(host, "start-1").type());

        Message studentQuestion = awaitEvent(alice, MessageType.QUESTION);
        assertFalse(CODEC.encode(studentQuestion).contains("correctOptionIndex"));
        assertEquals(MessageType.QUESTION, awaitEvent(host, MessageType.QUESTION).type());

        // Student submits answer with a forged participantId -> server uses connection's ID
        JsonObject answer = new JsonObject();
        answer.addProperty("roomCode", roomCode);
        answer.addProperty("questionId", "q1");
        answer.addProperty("selectedOptionIndex", 0);
        answer.addProperty("participantId", "forged-id");
        alice.send(Message.of(MessageType.SUBMIT_ANSWER, "ans-1", answer));

        Message answerResult = awaitReply(alice, "ans-1");
        assertEquals(MessageType.ANSWER_RESULT, answerResult.type());
        assertTrue(answerResult.payload().get("accepted").getAsBoolean());

        Message leaderboard = awaitEvent(alice, MessageType.LEADERBOARD);
        JsonArray entries = leaderboard.payload().getAsJsonArray("entries");
        assertEquals(aliceId, entries.get(0).getAsJsonObject().get("participantId").getAsString());
        assertEquals(10, entries.get(0).getAsJsonObject().get("score").getAsInt());
        assertEquals(MessageType.LEADERBOARD, awaitEvent(host, MessageType.LEADERBOARD).type());

        // Host ends quiz -> PONG ack + QUIZ_ENDED to host and student
        host.send(Message.of(MessageType.END_QUIZ, "end-1", roomPayload));
        assertEquals(MessageType.PONG, awaitReply(host, "end-1").type());
        assertEquals(MessageType.QUIZ_ENDED, awaitEvent(host, MessageType.QUIZ_ENDED).type());
        assertEquals(MessageType.QUIZ_ENDED, awaitEvent(alice, MessageType.QUIZ_ENDED).type());
    }

    @Test
    void nonHostCannotStartOrEndQuiz() throws Exception {
        TestClient host = connect();
        String roomCode = createRoom(host, "host-1");

        TestClient student = connect();
        joinRoom(student, roomCode, "Bob", "join-b");

        JsonObject payload = new JsonObject();
        payload.addProperty("roomCode", roomCode);

        student.send(Message.of(MessageType.START_QUIZ, "bad-start", payload));
        assertError(awaitReply(student, "bad-start"), "FORBIDDEN");

        student.send(Message.of(MessageType.END_QUIZ, "bad-end", payload));
        assertError(awaitReply(student, "bad-end"), "FORBIDDEN");
    }

    @Test
    void leaveRoomAndDisconnectUpdateRoster() throws Exception {
        TestClient host = connect();
        String roomCode = createRoom(host, "host-1");

        TestClient alice = connect();
        joinRoom(alice, roomCode, "Alice", "join-a");
        awaitRosterSize(host, 1);

        TestClient bob = connect();
        joinRoom(bob, roomCode, "Bob", "join-b");
        awaitRosterSize(host, 2);

        // Explicit LEAVE_ROOM
        JsonObject leavePayload = new JsonObject();
        leavePayload.addProperty("roomCode", roomCode);
        bob.send(Message.of(MessageType.LEAVE_ROOM, "leave-b", leavePayload));
        Message afterLeave = awaitRosterSize(host, 1);
        assertEquals("Alice", afterLeave.payload().getAsJsonArray("participants")
                .get(0).getAsJsonObject().get("displayName").getAsString());

        // Abrupt disconnect
        alice.close();
        awaitRosterSize(host, 0);
    }

    @Test
    void hostDisconnectClosesRoomAndNotifiesStudents() throws Exception {
        TestClient host = connect();
        String roomCode = createRoom(host, "host-1");

        TestClient alice = connect();
        joinRoom(alice, roomCode, "Alice", "join-a");
        awaitRosterSize(host, 1);

        host.close();

        Message closed = awaitMessage(alice, m -> m.type() == MessageType.ERROR && "".equals(m.requestId()));
        assertError(closed, "INVALID_ROOM");

        TestClient late = connect();
        JsonObject join = new JsonObject();
        join.addProperty("roomCode", roomCode);
        join.addProperty("displayName", "Late");
        late.send(Message.of(MessageType.JOIN_ROOM, "late-join", join));
        assertError(awaitReply(late, "late-join"), "INVALID_ROOM");
    }

    // ---------------------------------------------------------------- helpers

    private TestClient connect() throws IOException {
        TestClient client = new TestClient(server.getTcpPort());
        clients.add(client);
        return client;
    }

    private String createRoom(TestClient host, String requestId) throws Exception {
        JsonObject payload = new JsonObject();
        payload.add("quiz", GSON.toJsonTree(sampleQuiz()));
        host.send(Message.of(MessageType.CREATE_ROOM, requestId, payload));
        Message reply = awaitReply(host, requestId);
        assertEquals(MessageType.ROOM_CREATED, reply.type(), reply.toString());
        return reply.payload().get("roomCode").getAsString();
    }

    private String joinRoom(TestClient student, String roomCode, String displayName, String requestId)
            throws Exception {
        JsonObject payload = new JsonObject();
        payload.addProperty("roomCode", roomCode);
        payload.addProperty("displayName", displayName);
        student.send(Message.of(MessageType.JOIN_ROOM, requestId, payload));
        Message reply = awaitReply(student, requestId);
        assertEquals(MessageType.ROOM_JOINED, reply.type(), reply.toString());
        return reply.payload().getAsJsonObject("participant").get("id").getAsString();
    }

    private Message awaitRosterSize(TestClient client, int size) throws InterruptedException {
        return awaitMessage(client, m -> m.type() == MessageType.PARTICIPANTS_UPDATED
                && m.payload().getAsJsonArray("participants").size() == size);
    }

    private Message awaitReply(TestClient client, String requestId) throws InterruptedException {
        return awaitMessage(client, m -> requestId.equals(m.requestId()));
    }

    private Message awaitEvent(TestClient client, MessageType type) throws InterruptedException {
        return awaitMessage(client, m -> m.type() == type && "".equals(m.requestId()));
    }

    private Message awaitMessage(TestClient client, Predicate<Message> predicate) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        List<Message> unmatched = new ArrayList<>();
        while (true) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) {
                break;
            }
            Message next = client.inbox.poll(remainingMs, TimeUnit.MILLISECONDS);
            if (next == null) {
                break;
            }
            if (predicate.test(next)) {
                client.inbox.addAll(unmatched);
                return next;
            }
            unmatched.add(next);
        }
        client.inbox.addAll(unmatched);
        throw new AssertionError("Timed out waiting for expected message");
    }

    private static void assertError(Message message, String expectedCode) {
        assertEquals(MessageType.ERROR, message.type(), message.toString());
        assertEquals(expectedCode, message.payload().get("code").getAsString(), message.toString());
    }

    private static final class TestClient implements AutoCloseable {
        private final Socket socket;
        private final OutputStream out;
        private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();
        private final Thread reader;

        TestClient(int port) throws IOException {
            this.socket = new Socket(InetAddress.getLoopbackAddress(), port);
            this.out = socket.getOutputStream();
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            this.reader = new Thread(() -> {
                try {
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (!line.isBlank()) {
                            inbox.add(CODEC.decode(line));
                        }
                    }
                } catch (IOException ignored) {
                    // closed
                }
            }, "server-int-test-reader");
            this.reader.setDaemon(true);
            this.reader.start();
        }

        void send(Message message) throws IOException {
            out.write(CODEC.encode(message).getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}