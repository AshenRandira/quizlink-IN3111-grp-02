package lk.quizlink.host;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lk.quizlink.common.model.LeaderboardEntry;
import lk.quizlink.common.model.Participant;
import lk.quizlink.common.protocol.Message;
import lk.quizlink.common.protocol.MessageType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostEventsTest {

    private static Message event(MessageType type, String payloadJson) {
        return Message.of(type, "", JsonParser.parseString(payloadJson).getAsJsonObject());
    }

    // ---------------------------------------------------------------- PARTICIPANTS_UPDATED

    @Test
    void parsesRoster() {
        HostEvents.Roster roster = HostEvents.parseRoster(event(MessageType.PARTICIPANTS_UPDATED,
                "{\"roomCode\":\"AB12CD\",\"participants\":[{\"id\":\"p1\",\"displayName\":\"Alice\"},"
                        + "{\"id\":\"p2\",\"displayName\":\"Bob\"}]}"));
        assertEquals("AB12CD", roster.roomCode());
        assertEquals(List.of(new Participant("p1", "Alice"), new Participant("p2", "Bob")), roster.participants());
    }

    @Test
    void parsesEmptyRoster() {
        HostEvents.Roster roster = HostEvents.parseRoster(event(MessageType.PARTICIPANTS_UPDATED,
                "{\"roomCode\":\"AB12CD\",\"participants\":[]}"));
        assertTrue(roster.participants().isEmpty());
    }

    @Test
    void rejectsMalformedRoster() {
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseRoster(
                event(MessageType.PARTICIPANTS_UPDATED, "{\"roomCode\":\"AB12CD\"}")));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseRoster(
                event(MessageType.PARTICIPANTS_UPDATED, "{\"participants\":[]}")));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseRoster(
                event(MessageType.PARTICIPANTS_UPDATED, "{\"roomCode\":\"AB12CD\",\"participants\":[{\"id\":\"p1\"}]}")));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseRoster(
                event(MessageType.PARTICIPANTS_UPDATED, "{\"roomCode\":\"AB12CD\",\"participants\":[\"Alice\"]}")));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseRoster(
                event(MessageType.QUESTION, "{\"roomCode\":\"AB12CD\",\"participants\":[]}")));
    }

    // ---------------------------------------------------------------- QUESTION

    @Test
    void parsesAndFormatsQuestion() {
        HostEvents.QuestionShown question = HostEvents.parseQuestion(event(MessageType.QUESTION,
                "{\"roomCode\":\"AB12CD\",\"questionNumber\":2,\"totalQuestions\":5,"
                        + "\"question\":{\"id\":\"q2\",\"text\":\"What is UDP?\",\"options\":[\"a\",\"b\"],"
                        + "\"timeLimitSeconds\":10,\"points\":5}}"));
        assertEquals("AB12CD", question.roomCode());
        assertEquals("Question 2/5: What is UDP?", HostEvents.formatQuestion(question));
    }

    @Test
    void rejectsMalformedQuestion() {
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseQuestion(event(MessageType.QUESTION,
                "{\"roomCode\":\"AB12CD\",\"questionNumber\":\"two\",\"totalQuestions\":5,\"question\":{\"text\":\"x\"}}")));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseQuestion(event(MessageType.QUESTION,
                "{\"roomCode\":\"AB12CD\",\"questionNumber\":1,\"totalQuestions\":5}")));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseQuestion(event(MessageType.QUESTION,
                "{\"roomCode\":\"AB12CD\",\"questionNumber\":1.5,\"totalQuestions\":5,\"question\":{\"text\":\"x\"}}")));
    }

    // ---------------------------------------------------------------- LEADERBOARD / QUIZ_ENDED

    private static JsonObject standingsPayload() {
        JsonObject payload = new JsonObject();
        payload.addProperty("roomCode", "AB12CD");
        JsonArray entries = new JsonArray();
        entries.add(JsonParser.parseString("{\"participantId\":\"p1\",\"displayName\":\"Alice\",\"score\":20,\"rank\":1}"));
        entries.add(JsonParser.parseString("{\"participantId\":\"p2\",\"displayName\":\"Bob\",\"score\":10,\"rank\":2}"));
        payload.add("entries", entries);
        return payload;
    }

    @Test
    void parsesLeaderboardAndQuizEnded() {
        HostEvents.Standings mid = HostEvents.parseStandings(Message.of(MessageType.LEADERBOARD, "", standingsPayload()));
        assertFalse(mid.isFinal());
        assertEquals(2, mid.entries().size());
        assertEquals(new LeaderboardEntry("p1", "Alice", 20, 1), mid.entries().get(0));

        HostEvents.Standings fin = HostEvents.parseStandings(Message.of(MessageType.QUIZ_ENDED, "", standingsPayload()));
        assertTrue(fin.isFinal());
        assertEquals("AB12CD", fin.roomCode());
    }

    @Test
    void rejectsMalformedStandings() {
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseStandings(
                event(MessageType.LEADERBOARD, "{\"roomCode\":\"AB12CD\",\"entries\":[{\"participantId\":\"p1\","
                        + "\"displayName\":\"A\",\"score\":-1,\"rank\":1}]}")));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseStandings(
                event(MessageType.QUIZ_ENDED, "{\"roomCode\":\"AB12CD\",\"entries\":{}}")));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.parseStandings(
                event(MessageType.PARTICIPANTS_UPDATED, "{\"roomCode\":\"AB12CD\",\"entries\":[]}")));
    }

    // ---------------------------------------------------------------- formatting

    @Test
    void formatsRoster() {
        assertEquals("No participants yet", HostEvents.formatRoster(List.of()));
        assertEquals("1 participant: Alice", HostEvents.formatRoster(List.of(new Participant("p1", "Alice"))));
        assertEquals("2 participants: Alice, Bob", HostEvents.formatRoster(
                List.of(new Participant("p1", "Alice"), new Participant("p2", "Bob"))));
    }

    @Test
    void formatsTopN() {
        List<LeaderboardEntry> entries = List.of(
                new LeaderboardEntry("p1", "Alice", 20, 1),
                new LeaderboardEntry("p2", "Bob", 10, 2),
                new LeaderboardEntry("p3", "Cara", 10, 2));
        assertEquals("(no scores)", HostEvents.formatTop(List.of(), 3));
        assertEquals("#1 Alice (20) | #2 Bob (10) | #2 Cara (10)", HostEvents.formatTop(entries, 3));
        assertEquals("#1 Alice (20) | +2 more", HostEvents.formatTop(entries, 1));
        assertThrows(IllegalArgumentException.class, () -> HostEvents.formatTop(entries, 0));
    }
}
