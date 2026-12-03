package lk.quizlink.quiz;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import lk.quizlink.common.model.Question;
import lk.quizlink.common.model.Quiz;
import lk.quizlink.common.protocol.Message;
import lk.quizlink.common.protocol.MessageCodec;
import lk.quizlink.common.protocol.MessageType;
import lk.quizlink.server.QuizLinkServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Member 4 end-to-end checks: the quiz engine's rules, observed over real TCP sockets through
 * the production {@link QuizLinkServer} (NIO server, lobby and engine wired together).
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class QuizEngineServerIntegrationTest {
    private static final MessageCodec CODEC = new MessageCodec();
    private static final Gson GSON = new Gson();
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final Duration INTERMISSION = Duration.ofMillis(100);
    private static final int LONG_LIMIT_SECONDS = 30;
    private static final int SHORT_LIMIT_SECONDS = 1;

    private QuizLinkServer server;
    private Thread serverThread;
    private final List<TestClient> clients = new ArrayList<>();
    private int requestCounter;

    @BeforeEach
    void startServer() throws IOException {
        server = new QuizLinkServer(0, -1, INTERMISSION);
        server.open();
        serverThread = new Thread(server::run, "quiz-int-test-server");
        serverThread.start();
    }

    @AfterEach
    void stopServer() throws InterruptedException {
        clients.forEach(TestClient::close);
        server.close();
        serverThread.join(3_000);
    }

    @Test
    void scoresAnswersRejectsDuplicatesAndClosesEarlyWhenEveryoneAnswers() throws Exception {
        TestClient host = connect();
        String room = createRoom(host, quiz(LONG_LIMIT_SECONDS, LONG_LIMIT_SECONDS));
        Map<String, TestClient> students = joinStudents(room, "Alice", "Bob", "Carol");
        assertReason(answer(students.get("Alice"), room, "q1", 1), "QUIZ_NOT_STARTED");
        startQuiz(host, room);

        Message question = awaitEvent(students.get("Bob"), MessageType.QUESTION);
        assertFalse(question.payload().toString().contains("correctOptionIndex"), "answer key leaked");
        assertEquals(1, question.payload().get("questionNumber").getAsInt());

        assertTrue(answer(students.get("Alice"), room, "q1", 1).payload().get("accepted").getAsBoolean());
        assertReason(answer(students.get("Alice"), room, "q1", 2), "ALREADY_ANSWERED");
        assertReason(answer(students.get("Bob"), room, "q1", 9), "INVALID_MESSAGE");
        answer(students.get("Bob"), room, "q1", 0);
        answer(students.get("Carol"), room, "q1", 1);

        Message board = awaitEvent(host, MessageType.LEADERBOARD);
        assertEquals(Map.of("Alice", "10#1", "Carol", "10#1", "Bob", "0#3"), scores(board));
    }

    @Test
    void timerClosesUnansweredQuestionAndLateAnswersExpire() throws Exception {
        TestClient host = connect();
        String room = createRoom(host, quiz(SHORT_LIMIT_SECONDS, LONG_LIMIT_SECONDS));
        Map<String, TestClient> students = joinStudents(room, "Alice", "Bob");
        startQuiz(host, room);
        awaitEvent(students.get("Alice"), MessageType.QUESTION);

        answer(students.get("Alice"), room, "q1", 1);
        Message board = awaitEvent(host, MessageType.LEADERBOARD);

        assertEquals(Map.of("Alice", "10#1", "Bob", "0#2"), scores(board));
        assertReason(answer(students.get("Bob"), room, "q1", 1), "QUESTION_EXPIRED");
    }

    @Test
    void disconnectedStudentKeepsScoreAndNoLongerBlocksEarlyClose() throws Exception {
        TestClient host = connect();
        String room = createRoom(host, quiz(LONG_LIMIT_SECONDS, LONG_LIMIT_SECONDS));
        Map<String, TestClient> students = joinStudents(room, "Alice", "Bob", "Carol");
        startQuiz(host, room);

        awaitEvent(students.get("Alice"), MessageType.QUESTION);
        students.values().forEach(student -> answerQuietly(student, room, "q1", 1));
        awaitEvent(host, MessageType.LEADERBOARD);

        awaitEvent(students.get("Alice"), MessageType.QUESTION);
        students.get("Carol").close();
        awaitMessage(host, m -> m.type() == MessageType.PARTICIPANTS_UPDATED
                && m.payload().getAsJsonArray("participants").size() == 2);
        answer(students.get("Alice"), room, "q2", 0);
        answer(students.get("Bob"), room, "q2", 1);

        Message finalBoard = awaitEvent(host, MessageType.QUIZ_ENDED);
        assertEquals(Map.of("Alice", "15#1", "Bob", "10#2", "Carol", "10#2"), scores(finalBoard));
        assertEquals(finalBoard.payload(), awaitEvent(students.get("Bob"), MessageType.QUIZ_ENDED).payload());
    }

    // ---------------------------------------------------------------- helpers

    /** q1: correct option 1, 10 points. q2: correct option 0, 5 points. */
    private static Quiz quiz(int q1LimitSeconds, int q2LimitSeconds) {
        return new Quiz("member4-int", "Member 4 integration", List.of(
                new Question("q1", "Reliable stream?", List.of("UDP", "TCP", "IP"), 1, q1LimitSeconds, 10),
                new Question("q2", "Connectionless?", List.of("UDP", "TCP"), 0, q2LimitSeconds, 5)));
    }

    private TestClient connect() throws IOException {
        TestClient client = new TestClient(server.getTcpPort());
        clients.add(client);
        return client;
    }

    private String createRoom(TestClient host, Quiz quiz) throws Exception {
        JsonObject payload = new JsonObject();
        payload.add("quiz", GSON.toJsonTree(quiz));
        Message reply = request(host, MessageType.CREATE_ROOM, payload);
        assertEquals(MessageType.ROOM_CREATED, reply.type(), reply.toString());
        return reply.payload().get("roomCode").getAsString();
    }

    private Map<String, TestClient> joinStudents(String room, String... names) throws Exception {
        Map<String, TestClient> students = new LinkedHashMap<>();
        for (String name : names) {
            TestClient student = connect();
            JsonObject payload = roomPayload(room);
            payload.addProperty("displayName", name);
            Message reply = request(student, MessageType.JOIN_ROOM, payload);
            assertEquals(MessageType.ROOM_JOINED, reply.type(), reply.toString());
            students.put(name, student);
        }
        return students;
    }

    private void startQuiz(TestClient host, String room) throws Exception {
        Message reply = request(host, MessageType.START_QUIZ, roomPayload(room));
        assertFalse(reply.type() == MessageType.ERROR, reply.toString());
    }

    private Message answer(TestClient student, String room, String questionId, int option) throws Exception {
        JsonObject payload = roomPayload(room);
        payload.addProperty("questionId", questionId);
        payload.addProperty("selectedOptionIndex", option);
        Message reply = request(student, MessageType.SUBMIT_ANSWER, payload);
        assertEquals(MessageType.ANSWER_RESULT, reply.type(), reply.toString());
        return reply;
    }

    private void answerQuietly(TestClient student, String room, String questionId, int option) {
        try {
            answer(student, room, questionId, option);
        } catch (Exception e) {
            throw new AssertionError("Answer failed", e);
        }
    }

    private Message request(TestClient client, MessageType type, JsonObject payload) throws Exception {
        String requestId = "req-" + (++requestCounter);
        client.send(Message.of(type, requestId, payload));
        return awaitMessage(client, m -> requestId.equals(m.requestId()));
    }

    private static JsonObject roomPayload(String room) {
        JsonObject payload = new JsonObject();
        payload.addProperty("roomCode", room);
        return payload;
    }

    private static Map<String, String> scores(Message board) {
        Map<String, String> scores = new LinkedHashMap<>();
        board.payload().getAsJsonArray("entries").forEach(element -> {
            JsonObject entry = element.getAsJsonObject();
            scores.put(entry.get("displayName").getAsString(),
                    entry.get("score").getAsInt() + "#" + entry.get("rank").getAsInt());
        });
        return scores;
    }

    private static void assertReason(Message reply, String expectedReason) {
        assertFalse(reply.payload().get("accepted").getAsBoolean(), reply.toString());
        assertEquals(expectedReason, reply.payload().get("reason").getAsString(), reply.toString());
    }

    private static Message awaitEvent(TestClient client, MessageType type) throws InterruptedException {
        return awaitMessage(client, m -> m.type() == type && m.requestId().isEmpty());
    }

    /** Waits for a matching message, keeping non-matching ones queued for later waits. */
    private static Message awaitMessage(TestClient client, Predicate<Message> predicate) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        List<Message> skipped = new ArrayList<>();
        try {
            while (true) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                Message next = remainingMs <= 0 ? null : client.inbox.poll(remainingMs, TimeUnit.MILLISECONDS);
                if (next == null) {
                    throw new AssertionError("Timed out waiting for expected message; skipped " + skipped);
                }
                if (predicate.test(next)) {
                    return next;
                }
                skipped.add(next);
            }
        } finally {
            client.requeue(skipped);
        }
    }

    private static final class TestClient implements AutoCloseable {
        private final Socket socket;
        private final OutputStream out;
        private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();

        TestClient(int port) throws IOException {
            socket = new Socket(InetAddress.getLoopbackAddress(), port);
            out = socket.getOutputStream();
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            Thread reader = new Thread(() -> readLoop(in), "quiz-int-test-reader");
            reader.setDaemon(true);
            reader.start();
        }

        private void readLoop(BufferedReader in) {
            try {
                String line;
                while ((line = in.readLine()) != null) {
                    if (!line.isBlank()) {
                        inbox.add(CODEC.decode(line));
                    }
                }
            } catch (IOException closed) {
                // Socket closed by the test or the server; nothing more to read.
            }
        }

        /** Puts skipped messages back in front of anything that arrived meanwhile. */
        synchronized void requeue(List<Message> skipped) {
            if (skipped.isEmpty()) {
                return;
            }
            List<Message> rest = new ArrayList<>();
            inbox.drainTo(rest);
            inbox.addAll(skipped);
            inbox.addAll(rest);
        }

        void send(Message message) throws IOException {
            out.write(CODEC.encode(message).getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException alreadyClosed) {
                // Closing twice is harmless.
            }
        }
    }
}
