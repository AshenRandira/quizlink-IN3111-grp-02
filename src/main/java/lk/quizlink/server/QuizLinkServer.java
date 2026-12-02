package lk.quizlink.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lk.quizlink.common.model.Participant;
import lk.quizlink.common.model.Quiz;
import lk.quizlink.common.protocol.Message;
import lk.quizlink.common.protocol.MessageType;
import lk.quizlink.discovery.UdpDiscoveryServer;
import lk.quizlink.lobby.LobbyMessages;
import lk.quizlink.lobby.LobbyService;
import lk.quizlink.lobby.Room;
import lk.quizlink.lobby.RoomCodeGenerator;
import lk.quizlink.quiz.QuizEngine;
import lk.quizlink.quiz.QuizMessages;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Central QuizLink server coordinator (Member 2).
 *
 * <p>Wires {@link NioServer}, {@link MessageRouter}, {@link LobbyService}, {@link QuizEngine},
 * and {@link UdpDiscoveryServer} together into the live server lifecycle:
 * <ul>
 *   <li>All request handlers and disconnect callbacks execute on the single NIO Selector thread,
 *       keeping room membership, engine state, and roster broadcasts serialized per room.</li>
 *   <li>Long-running {@link QuizEngine} operations return futures handled asynchronously via
 *       {@code whenComplete}, never blocking the Selector thread.</li>
 *   <li>Room ownership and participant identity are bound to server-side {@link ClientConnection}
 *       state; client-supplied IDs or room codes in payloads are never trusted as credentials.</li>
 * </ul>
 */
public final class QuizLinkServer implements AutoCloseable {

    private static final int DEFAULT_ENGINE_WORKERS = 4;

    private final int discoveryPort;
    private final MessageRouter router = new MessageRouter();
    private final NioServer nioServer;
    private final LobbyService lobby = new LobbyService();
    private final QuizEngine engine;

    /** roomCode -> the host connection that created the room. */
    private final Map<String, ClientConnection> hostByRoom = new ConcurrentHashMap<>();
    /** roomCode -> student connections currently in that room. */
    private final Map<String, Set<ClientConnection>> studentsByRoom = new ConcurrentHashMap<>();

    private UdpDiscoveryServer discoveryServer;

    public QuizLinkServer(int tcpPort, int discoveryPort) {
        this(tcpPort, discoveryPort, QuizEngine.DEFAULT_INTERMISSION);
    }

    public QuizLinkServer(int tcpPort, int discoveryPort, Duration intermission) {
        this.discoveryPort = discoveryPort;
        this.nioServer = new NioServer(tcpPort, router);
        this.engine = new QuizEngine(
                this::broadcast,
                DEFAULT_ENGINE_WORKERS,
                Objects.requireNonNull(intermission, "intermission must not be null"),
                Clock.systemUTC());
        registerHandlers();
    }

    private void registerHandlers() {
        router.register(MessageType.CREATE_ROOM, this::createRoom);
        router.register(MessageType.JOIN_ROOM, this::joinRoom);
        router.register(MessageType.LEAVE_ROOM, this::leaveRoom);
        router.register(MessageType.START_QUIZ, this::startQuiz);
        router.register(MessageType.END_QUIZ, this::endQuiz);
        router.register(MessageType.SUBMIT_ANSWER, this::submitAnswer);
        router.onDisconnect(this::disconnected);
    }

    /**
     * Binds the TCP server socket and, when {@code discoveryPort >= 0}, starts UDP discovery.
     * UDP discovery is started only after TCP binding succeeds; if UDP fails to bind, TCP remains
     * operational and discovery failure is logged to stderr.
     */
    public void open() throws IOException {
        nioServer.open();
        if (discoveryPort >= 0) {
            UdpDiscoveryServer udp = new UdpDiscoveryServer(discoveryPort, nioServer.getPort());
            try {
                udp.start();
                this.discoveryServer = udp;
                System.out.println("UDP discovery listening on port " + udp.getBoundPort()
                        + " (advertising TCP port " + nioServer.getPort() + ")");
            } catch (IOException e) {
                System.err.println("UDP discovery not started on port " + discoveryPort
                        + " (" + e.getMessage() + "); clients can still connect manually.");
            }
        }
    }

    /** Runs the NIO Selector loop on the calling thread until {@link #stop()} is called. */
    public void run() {
        nioServer.run();
    }

    /** Requests the NIO Selector loop to stop and stops UDP discovery if running. */
    public void stop() {
        stopDiscovery();
        nioServer.stop();
    }

    public int getTcpPort() {
        return nioServer.getPort();
    }

    /** Returns the bound UDP discovery port, or -1 if UDP discovery is not running. */
    public int getDiscoveryPort() {
        return discoveryServer != null && discoveryServer.isRunning()
                ? discoveryServer.getBoundPort()
                : -1;
    }

    @Override
    public void close() {
        stop();
        engine.close();
    }

    private void stopDiscovery() {
        UdpDiscoveryServer udp = this.discoveryServer;
        if (udp != null) {
            udp.stop();
        }
    }

    // ---------------------------------------------------------------- host handlers

    private void createRoom(ClientConnection host, Message request, MessageSender out) {
        if (host.getRoomCode() != null) {
            out.send(host, MessageRouter.errorReply(
                    request.requestId(), "INVALID_MESSAGE", "Students in a room cannot create a room."));
            return;
        }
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
            lobby.closeRoom(room.roomCode());
            out.send(host, QuizMessages.error(request.requestId(), e));
            return;
        }

        studentsByRoom.put(room.roomCode(), ConcurrentHashMap.newKeySet());
        hostByRoom.put(room.roomCode(), host);
        out.send(host, LobbyMessages.roomCreated(request.requestId(), room));
    }

    private void startQuiz(ClientConnection sender, Message request, MessageSender out) {
        String roomCode = authorizedHostRoom(sender, request, out);
        if (roomCode == null) {
            return;
        }
        engine.startQuiz(roomCode).whenComplete((ok, error) ->
                out.send(sender, error == null
                        ? ack(request)
                        : QuizMessages.error(request.requestId(), error)));
    }

    private void endQuiz(ClientConnection sender, Message request, MessageSender out) {
        String roomCode = authorizedHostRoom(sender, request, out);
        if (roomCode == null) {
            return;
        }
        engine.endQuiz(roomCode).whenComplete((finalBoard, error) ->
                out.send(sender, error == null
                        ? ack(request)
                        : QuizMessages.error(request.requestId(), error)));
    }

    private String authorizedHostRoom(ClientConnection sender, Message request, MessageSender out) {
        String roomCode;
        try {
            roomCode = RoomCodeGenerator.normalizeCode(stringField(request.payload(), "roomCode"));
        } catch (IllegalArgumentException e) {
            out.send(sender, MessageRouter.errorReply(
                    request.requestId(), "INVALID_ROOM", "The requested quiz room does not exist."));
            return null;
        }

        ClientConnection host = hostByRoom.get(roomCode);
        if (host == null) {
            out.send(sender, MessageRouter.errorReply(
                    request.requestId(), "INVALID_ROOM", "The requested quiz room does not exist."));
            return null;
        }
        if (host != sender) {
            out.send(sender, MessageRouter.errorReply(
                    request.requestId(), "FORBIDDEN", "Only the room's host can do that."));
            return null;
        }
        return roomCode;
    }

    private static Message ack(Message request) {
        return Message.of(MessageType.PONG, request.requestId(), new JsonObject());
    }

    // ---------------------------------------------------------------- student handlers

    private void joinRoom(ClientConnection student, Message request, MessageSender out) {
        if (student.getRoomCode() != null || hostByRoom.containsValue(student)) {
            out.send(student, MessageRouter.errorReply(
                    request.requestId(), "INVALID_MESSAGE", "This connection already has a room."));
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
            lobby.leaveRoom(join.roomCode(), participant.id());
            out.send(student, QuizMessages.error(request.requestId(), e));
            return;
        }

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
            out.send(student, MessageRouter.errorReply(
                    request.requestId(), "INVALID_ROOM", "You are not in that room."));
            return;
        }
        removeStudent(student);
    }

    private void submitAnswer(ClientConnection student, Message request, MessageSender out) {
        String roomCode = student.getRoomCode();
        String participantId = student.getParticipantId();
        if (roomCode == null || participantId == null) {
            out.send(student, MessageRouter.errorReply(
                    request.requestId(), "FORBIDDEN", "Join a room before answering."));
            return;
        }

        String questionId;
        int selectedOptionIndex;
        try {
            questionId = stringField(request.payload(), "questionId");
            JsonElement option = request.payload() == null ? null : request.payload().get("selectedOptionIndex");
            if (option == null || !option.isJsonPrimitive() || !option.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("selectedOptionIndex");
            }
            selectedOptionIndex = option.getAsJsonPrimitive().getAsBigDecimal().intValueExact();
        } catch (RuntimeException e) {
            out.send(student, MessageRouter.errorReply(
                    request.requestId(), "INVALID_MESSAGE", "The request payload is invalid."));
            return;
        }

        engine.submitAnswer(roomCode, participantId, questionId, selectedOptionIndex)
                .whenComplete((result, failure) -> out.send(student, failure == null
                        ? QuizMessages.answerResult(request.requestId(), result)
                        : QuizMessages.error(request.requestId(), failure)));
    }

    // ---------------------------------------------------------------- disconnect & cleanup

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

    private void closeRoomBecauseHostLeft(String roomCode) {
        hostByRoom.remove(roomCode);
        engine.removeSession(roomCode);
        lobby.closeRoom(roomCode);

        Set<ClientConnection> members = studentsByRoom.remove(roomCode);
        if (members == null) {
            return;
        }
        Message closed = MessageRouter.errorReply(
                "", "INVALID_ROOM", "The host left, so room " + roomCode + " was closed.");
        for (ClientConnection student : members) {
            student.setRoomCode(null);
            student.setParticipantId(null);
            nioServer.send(student, closed);
        }
    }

    // ---------------------------------------------------------------- broadcasting

    private void broadcastRoster(String roomCode) {
        if (lobby.roomExists(roomCode)) {
            broadcast(roomCode, LobbyMessages.participantsUpdated(roomCode, lobby.getParticipants(roomCode)));
        }
    }

    private void broadcast(String roomCode, Message event) {
        ClientConnection host = hostByRoom.get(roomCode);
        if (host != null) {
            nioServer.send(host, event);
        }
        for (ClientConnection student : studentsByRoom.getOrDefault(roomCode, Set.of())) {
            nioServer.send(student, event);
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
}

