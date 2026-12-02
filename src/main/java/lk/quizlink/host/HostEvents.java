package lk.quizlink.host;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lk.quizlink.common.model.LeaderboardEntry;
import lk.quizlink.common.model.Participant;
import lk.quizlink.common.protocol.Message;
import lk.quizlink.common.protocol.MessageType;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Pure parsing and formatting of the server events the host dashboard displays. There is no
 * Swing and no networking here, so every rule is unit-tested.
 * <p>
 * Every {@code parse*} method throws {@link IllegalArgumentException} for a malformed payload.
 * The dashboard catches it, logs the problem and ignores the event, so a bad message from the
 * server can never crash the UI.
 */
public final class HostEvents {

    private HostEvents() {
    }

    /** PARTICIPANTS_UPDATED: the server's current roster for a room. */
    public record Roster(String roomCode, List<Participant> participants) {
        public Roster {
            participants = List.copyOf(participants);
        }
    }

    /** QUESTION: what students are being asked. It holds a QuestionView, so there is no answer key. */
    public record QuestionShown(String roomCode, int questionNumber, int totalQuestions, String text) {
    }

    /** LEADERBOARD (between questions) or QUIZ_ENDED (final standings). */
    public record Standings(String roomCode, List<LeaderboardEntry> entries, boolean isFinal) {
        public Standings {
            entries = List.copyOf(entries);
        }
    }

    // ---------------------------------------------------------------- parsing

    public static Roster parseRoster(Message message) {
        requireType(message, MessageType.PARTICIPANTS_UPDATED);
        JsonObject payload = payload(message);
        List<Participant> participants = new ArrayList<>();
        for (JsonElement element : array(payload, "participants")) {
            JsonObject item = object(element, "participants[]");
            participants.add(new Participant(string(item, "id"), string(item, "displayName")));
        }
        return new Roster(string(payload, "roomCode"), participants);
    }

    public static QuestionShown parseQuestion(Message message) {
        requireType(message, MessageType.QUESTION);
        JsonObject payload = payload(message);
        JsonObject question = object(payload.get("question"), "question");
        return new QuestionShown(string(payload, "roomCode"),
                integer(payload, "questionNumber"),
                integer(payload, "totalQuestions"),
                string(question, "text"));
    }

    /** Parses LEADERBOARD or QUIZ_ENDED; {@link Standings#isFinal()} tells them apart. */
    public static Standings parseStandings(Message message) {
        if (message == null || (message.type() != MessageType.LEADERBOARD
                && message.type() != MessageType.QUIZ_ENDED)) {
            throw new IllegalArgumentException("Expected LEADERBOARD or QUIZ_ENDED");
        }
        JsonObject payload = payload(message);
        List<LeaderboardEntry> entries = new ArrayList<>();
        for (JsonElement element : array(payload, "entries")) {
            JsonObject item = object(element, "entries[]");
            entries.add(new LeaderboardEntry(string(item, "participantId"), string(item, "displayName"),
                    integer(item, "score"), integer(item, "rank")));
        }
        return new Standings(string(payload, "roomCode"), entries, message.type() == MessageType.QUIZ_ENDED);
    }

    // ---------------------------------------------------------------- formatting

    /** e.g. {@code "Question 2/5: What does UDP stand for?"} */
    public static String formatQuestion(QuestionShown question) {
        return "Question " + question.questionNumber() + "/" + question.totalQuestions() + ": " + question.text();
    }

    /** e.g. {@code "2 participants: Alice, Bob"}, or {@code "No participants yet"}. */
    public static String formatRoster(List<Participant> participants) {
        if (participants.isEmpty()) {
            return "No participants yet";
        }
        String names = participants.stream().map(Participant::displayName).collect(Collectors.joining(", "));
        return participants.size() + (participants.size() == 1 ? " participant: " : " participants: ") + names;
    }

    /** One line for the log, e.g. {@code "#1 Alice (20) | #2 Bob (10) | +3 more"}. */
    public static String formatTop(List<LeaderboardEntry> entries, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        if (entries.isEmpty()) {
            return "(no scores)";
        }
        String top = entries.stream().limit(limit)
                .map(e -> "#" + e.rank() + " " + e.displayName() + " (" + e.score() + ")")
                .collect(Collectors.joining(" | "));
        int hidden = entries.size() - Math.min(limit, entries.size());
        return hidden > 0 ? top + " | +" + hidden + " more" : top;
    }

    // ---------------------------------------------------------------- JSON helpers

    private static void requireType(Message message, MessageType expected) {
        if (message == null || message.type() != expected) {
            throw new IllegalArgumentException("Expected " + expected);
        }
    }

    private static JsonObject payload(Message message) {
        if (message.payload() == null) {
            throw new IllegalArgumentException(message.type() + " has no payload");
        }
        return message.payload();
    }

    private static JsonObject object(JsonElement element, String field) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("'" + field + "' must be an object");
        }
        return element.getAsJsonObject();
    }

    private static JsonArray array(JsonObject payload, String field) {
        JsonElement element = payload.get(field);
        if (element == null || !element.isJsonArray()) {
            throw new IllegalArgumentException("'" + field + "' must be an array");
        }
        return element.getAsJsonArray();
    }

    private static String string(JsonObject object, String field) {
        JsonElement element = object.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()
                || element.getAsString().isBlank()) {
            throw new IllegalArgumentException("'" + field + "' must be a non-blank string");
        }
        return element.getAsString();
    }

    private static int integer(JsonObject object, String field) {
        JsonElement element = object.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("'" + field + "' must be a number");
        }
        try {
            return element.getAsJsonPrimitive().getAsBigDecimal().intValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("'" + field + "' must be a whole number");
        }
    }
}
