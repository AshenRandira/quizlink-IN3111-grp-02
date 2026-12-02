package lk.quizlink.host.integration;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lk.quizlink.common.model.Participant;
import lk.quizlink.common.model.Quiz;
import lk.quizlink.common.protocol.Message;
import lk.quizlink.common.protocol.MessageType;
import lk.quizlink.common.protocol.ProtocolConstants;
import lk.quizlink.discovery.UdpDiscoveryServer;
import lk.quizlink.lobby.LobbyMessages;
import lk.quizlink.lobby.LobbyService;
import lk.quizlink.lobby.Room;
import lk.quizlink.lobby.RoomCodeGenerator;
import lk.quizlink.quiz.QuizEngine;
import lk.quizlink.quiz.QuizMessages;
import lk.quizlink.server.ClientConnection;
import lk.quizlink.server.MessageRouter;
import lk.quizlink.server.MessageSender;
import lk.quizlink.server.NioServer;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <h2>TEST-ONLY STAND-IN. This is not the production server.</h2>
 *
 * On {@code main} today, {@code ServerApplication} registers no handlers except PING, so a real
 * host or student cannot do anything useful against it. This class composes the <b>real</b>
 * {@link NioServer}, {@link MessageRouter}, {@link LobbyService}, {@link LobbyMessages} and
 * {@link QuizEngine} (no copies, no edits) and registers the handlers the server team still has
 * to write. It exists so Member 5's host can be tested end to end, and it doubles as a precise
 * description of the wiring Members 2/3/4 need to add to {@code ServerApplication}.
 *
 * <p>Rules it implements (see docs/MEMBER5_HOST_STORAGE_MULTICAST.md):
 * <ul>
 *   <li>The connection that sends CREATE_ROOM becomes that room's host. Room codes are not
 *       credentials: START_QUIZ/END_QUIZ from any other connection get ERROR FORBIDDEN.</li>
 *   <li>Successful START_QUIZ/END_QUIZ are acknowledged with a PONG carrying the same
 *       requestId, because the shared protocol has no acknowledgement MessageType.</li>
 *   <li>Participant identity comes from the server's own data stored on the connection, never
 *       from a payload.</li>
 *   <li>Engine futures are completed with {@code whenComplete}; the Selector thread never
 *       blocks.</li>
 *   <li>Every handler and the disconnect callback run on the single Selector thread, which
 *       serializes lobby mutations, roster snapshots and their enqueue per room.</li>
 * </ul>
 */
public final class StandInServerWiring implements AutoCloseable {

    private final MessageRouter router = new MessageRouter();
    private final NioServer server;
    private final LobbyService lobby = new LobbyService();
    private final QuizEngine engine;

    /** roomCode -> the connection that created it (the only one allowed to start/end it). */
    private final Map<String, ClientConnection> hostByRoom = new ConcurrentHashMap<>();
    /** roomCode -> student connections that joined it. */
    private final Map<String, Set<ClientConnection>> studentsByRoom = new ConcurrentHashMap<>();

    private Thread selectorThread;

    /**
     * @param port         TCP port, or 0 for any free port (see {@link #port()})
     * @param intermission pause between a question's LEADERBOARD and the next QUESTION
     */
    public StandInServerWiring(int port, Duration intermission) {
        this.server = new NioServer(port, router);
        this.engine = new QuizEngine(this::broadcast, 2, intermission, Clock.systemUTC());

        router.register(MessageType.CREATE_ROOM, this::createRoom);
        router.register(MessageType.JOIN_ROOM, this::joinRoom);
        router.register(MessageType.LEAVE_ROOM, this::leaveRoom);
        router.register(MessageType.START_QUIZ, this::startQuiz);
        router.register(MessageType.END_QUIZ, this::endQuiz);
        router.register(MessageType.SUBMIT_ANSWER, this::submitAnswer);
        router.onDisconnect(this::disconnected);
    }

    /** Binds the port and runs the Selector loop on a daemon thread. */
    public void start() throws IOException {
        server.open();
        selectorThread = new Thread(server::run, "stand-in-selector");
        selectorThread.setDaemon(true);
        selectorThread.start();
    }

    public int port() {
        return server.getPort();
    }

    @Override
    public void close() throws InterruptedException {
        server.stop();
        if (selectorThread != null) {
            selectorThread.join(3_000);
        }
        engine.close();
    }

    // ---------------------------------------------------------------- host commands

    private void createRoom(ClientConnection host, Message request, MessageSender out) {
        Room room;
        try {
            Quiz quiz = LobbyMessages.parseCreateRoomPayload(request.payload());
            room = lobby.createRoom(quiz);
        } catch (RuntimeException e) {
            out.send(host, LobbyMessages.error(request.requestId(), e));
            return;
        }
        try {
            engine.createSession(room.roomCode(), room.quiz());
        } catch (RuntimeException e) {
            lobby.closeRoom(room.roomCode()); // roll back so no half-created room remains
            out.send(host, QuizMessages.error(request.requestId(), e));
            return;
        }
        studentsByRoom.put(room.roomCode(), ConcurrentHashMap.newKeySet());
        hostByRoom.put(room.roomCode(), host);
        out.send(host, LobbyMessages.roomCreated(request.requestId(), room));
    }

    private void startQuiz(ClientConnection sender, Message request, MessageSender out) {
        String roomCode = authorizedHostRoom(sender, request, out);
        if (roomCode != null) {
            engine.startQuiz(roomCode).whenComplete((ok, error) ->
                    out.send(sender, error == null ? ack(request) : QuizMessages.error(request.requestId(), error)));
        }
    }

    private void endQuiz(ClientConnection sender, Message request, MessageSender out) {
        String roomCode = authorizedHostRoom(sender, request, out);
        if (roomCode != null) {
            engine.endQuiz(roomCode).whenComplete((finalBoard, error) ->
                    out.send(sender, error == null ? ack(request) : QuizMessages.error(request.requestId(), error)));
        }
    }

    /** Returns the room code if {@code sender} is that room's host; otherwise replies ERROR and returns null. */
    private String authorizedHostRoom(ClientConnection sender, Message request, MessageSender out) {
        String roomCode;
        try {
            roomCode = RoomCodeGenerator.normalizeCode(stringField(request.payload(), "roomCode"));
        } catch (IllegalArgumentException e) {
            out.send(sender, error(request.requestId(), "INVALID_ROOM", "The requested quiz room does not exist."));
            return null;
        }
        ClientConnection host = hostByRoom.get(roomCode);
        if (host == null) {
            out.send(sender, error(request.requestId(), "INVALID_ROOM", "The requested quiz room does not exist."));
            return null;
        }
        if (host != sender) {
            out.send(sender, error(request.requestId(), "FORBIDDEN", "Only the room's host can do that."));
            return null;
        }
        return roomCode;
    }

    /** Agreed acknowledgement for START_QUIZ/END_QUIZ: PONG with the same requestId. */
    private static Message ack(Message request) {
        return Message.of(MessageType.PONG, request.requestId(), new JsonObject());
    }

    // ---------------------------------------------------------------- student commands

    private void joinRoom(ClientConnection student, Message request, MessageSender out) {
        if (student.getRoomCode() != null || hostByRoom.containsValue(student)) {
            out.send(student, error(request.requestId(), "INVALID_MESSAGE", "This connection already has a room."));
            return;
        }
        LobbyMessages.JoinRequest join;
        Participant participant;
        try {
            join = LobbyMessages.parseJoinRoomPayload(request.payload());
            participant = lobby.joinRoom(join.roomCode(), join.displayName());
        } catch (RuntimeException e) {
            out.send(student, LobbyMessages.error(request.requestId(), e));
            return;
        }
        try {
            engine.addParticipant(join.roomCode(), participant);
        } catch (RuntimeException e) {
            lobby.leaveRoom(join.roomCode(), participant.id()); // roll back the lobby membership
            out.send(student, QuizMessages.error(request.requestId(), e));
            return;
        }
        // Identity comes from the server's own data, never from the payload.
        student.setRoomCode(join.roomCode());
        student.setParticipantId(participant.id());
        studentsByRoom.computeIfAbsent(join.roomCode(), code -> ConcurrentHashMap.newKeySet()).add(student);

        out.send(student, LobbyMessages.roomJoined(request.requestId(), join.roomCode(), participant));
        broadcastRoster(join.roomCode());
    }

    private void leaveRoom(ClientConnection student, Message request, MessageSender out) {
        String roomCode;
        try {
            roomCode = LobbyMessages.parseLeaveRoomPayload(request.payload());
        } catch (RuntimeException e) {
            out.send(student, LobbyMessages.error(request.requestId(), e));
            return;
        }
        if (!roomCode.equals(student.getRoomCode())) {
            out.send(student, error(request.requestId(), "INVALID_ROOM", "You are not in that room."));
            return;
        }
        removeStudent(student); // no direct reply: the protocol has no ROOM_LEFT message
    }

    private void submitAnswer(ClientConnection student, Message request, MessageSender out) {
        String roomCode = student.getRoomCode();
        String participantId = student.getParticipantId(); // never a payload-supplied ID
        if (roomCode == null || participantId == null) {
            out.send(student, error(request.requestId(), "FORBIDDEN", "Join a room before answering."));
            return;
        }
        String questionId;
        int selectedOption;
        try {
            questionId = stringField(request.payload(), "questionId");
            JsonElement option = request.payload().get("selectedOptionIndex");
            if (option == null || !option.isJsonPrimitive() || !option.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("selectedOptionIndex");
            }
            selectedOption = option.getAsJsonPrimitive().getAsBigDecimal().intValueExact();
        } catch (RuntimeException e) {
            out.send(student, error(request.requestId(), "INVALID_MESSAGE", "The request payload is invalid."));
            return;
        }
        engine.submitAnswer(roomCode, participantId, questionId, selectedOption).whenComplete((result, failure) ->
                out.send(student, failure == null
                        ? QuizMessages.answerResult(request.requestId(), result)
                        : QuizMessages.error(request.requestId(), failure)));
    }

    // ---------------------------------------------------------------- disconnect and cleanup

    private void disconnected(ClientConnection connection) {
        removeStudent(connection);
        hostByRoom.forEach((roomCode, host) -> {
            if (host == connection) {
                closeRoomBecauseHostLeft(roomCode);
            }
        });
    }

    private void removeStudent(ClientConnection student) {
        String roomCode = student.getRoomCode();
        String participantId = student.getParticipantId();
        if (roomCode == null || participantId == null) {
            return;
        }
        student.setRoomCode(null);
        student.setParticipantId(null);
        Set<ClientConnection> members = studentsByRoom.get(roomCode);
        if (members != null) {
            members.remove(student);
        }
        try {
            if (lobby.leaveRoom(roomCode, participantId)) {
                engine.removeParticipant(roomCode, participantId);
            }
        } catch (RuntimeException roomAlreadyClosed) {
            return;
        }
        broadcastRoster(roomCode);
    }

    /**
     * The host is gone, so nobody can start or end this quiz any more. Close the room and tell the
     * students. The protocol has no ROOM_CLOSED message, so this uses an uncorrelated ERROR
     * INVALID_ROOM; the server team should confirm or replace this choice.
     */
    private void closeRoomBecauseHostLeft(String roomCode) {
        hostByRoom.remove(roomCode);
        engine.removeSession(roomCode); // cancels the room's timers
        lobby.closeRoom(roomCode);
        Set<ClientConnection> members = studentsByRoom.remove(roomCode);
        if (members == null) {
            return;
        }
        Message closed = error("", "INVALID_ROOM", "The host left, so room " + roomCode + " was closed.");
        for (ClientConnection student : members) {
            student.setRoomCode(null);
            student.setParticipantId(null);
            server.send(student, closed);
        }
    }

    // ---------------------------------------------------------------- broadcasting

    private void broadcastRoster(String roomCode) {
        if (lobby.roomExists(roomCode)) {
            broadcast(roomCode, LobbyMessages.participantsUpdated(roomCode, lobby.getParticipants(roomCode)));
        }
    }

    /**
     * Sends a room-scoped event to the host and every student in the room. This is also the
     * {@code QuizEventSink}: the engine calls it from its worker/timer threads, and
     * {@link NioServer#send} is thread-safe (it queues the bytes and wakes the Selector).
     */
    private void broadcast(String roomCode, Message event) {
        ClientConnection host = hostByRoom.get(roomCode);
        if (host != null) {
            server.send(host, event);
        }
        for (ClientConnection student : studentsByRoom.getOrDefault(roomCode, Set.of())) {
            server.send(student, event);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String stringField(JsonObject payload, String field) {
        JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Missing string field: " + field);
        }
        return element.getAsString();
    }

    private static Message error(String requestId, String code, String text) {
        JsonObject payload = new JsonObject();
        payload.addProperty("code", code);
        payload.addProperty("message", text);
        return Message.of(MessageType.ERROR, requestId, payload);
    }

    // ---------------------------------------------------------------- manual demo entry point

    /**
     * Runs the stand-in for a manual three-terminal demo, because the real ServerApplication
     * cannot serve a quiz yet. Usage: {@code StandInServerWiring [port]} (default 5000).
     * Also starts Member 3's UDP discovery service so "Find server" works.
     */
    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : ProtocolConstants.TCP_PORT;
        StandInServerWiring wiring = new StandInServerWiring(port, QuizEngine.DEFAULT_INTERMISSION);
        wiring.start();

        UdpDiscoveryServer discovery = new UdpDiscoveryServer(ProtocolConstants.DISCOVERY_PORT, wiring.port());
        try {
            discovery.start();
        } catch (IOException e) {
            System.err.println("UDP discovery not started (" + e.getMessage() + "); use manual IP entry.");
        }

        System.out.println("=====================================================================");
        System.out.println(" TEST-ONLY STAND-IN SERVER (Member 5). Not the production server.");
        System.out.println(" Real NioServer + LobbyService + QuizEngine with test-scope handlers.");
        System.out.println(" TCP port " + wiring.port() + ", UDP discovery " + ProtocolConstants.DISCOVERY_PORT
                + ". Press Ctrl+C to stop.");
        System.out.println("=====================================================================");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            discovery.stop();
            try {
                wiring.close();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }));
        Thread.currentThread().join(); // keep running until Ctrl+C
    }
}
