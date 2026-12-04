# Quiz engine (Member 4)

Package `lk.quizlink.quiz` runs live quiz sessions: question progression, countdown timers, answer validation, scoring and leaderboards. It has no network code of its own. The NIO server (Member 2) calls it and forwards the messages it produces.

## Threading model

| Work | Runs on |
| --- | --- |
| `startQuiz`, `submitAnswer`, `endQuiz` | `quiz-worker-N` fixed pool (`ExecutorService`), returns `CompletableFuture` |
| Question timeouts, pause between questions, closing early | `quiz-timer-1` (`ScheduledExecutorService`) |
| Per-room state changes | Guarded by that room's lock, so rooms run independently |

The Selector thread only calls methods that return immediately. It never waits on a future (no `join()` or `get()`). It reacts to completion callbacks and `QuizEventSink` calls by enqueueing the outgoing message for the right connection(s) and calling `selector.wakeup()`.

## Server integration

```java
QuizEngine engine = new QuizEngine((roomCode, event) -> {
    // Called from quiz threads. Must be thread-safe, non-blocking, and must not call back into the engine.
    outbound.broadcastToRoom(roomCode, event);   // enqueue + selector.wakeup()
});

// CREATE_ROOM (after the lobby assigns a room code)
engine.createSession(roomCode, quiz);

// ROOM_JOINED / LEAVE_ROOM / disconnect (from the lobby)
engine.addParticipant(roomCode, participant);
engine.removeParticipant(roomCode, participantId);

// START_QUIZ / END_QUIZ (only after checking the sender is the room's host)
engine.startQuiz(roomCode).whenComplete((ok, error) -> reply(requestId, error));
engine.endQuiz(roomCode).whenComplete((finalBoard, error) -> reply(requestId, error));

// SUBMIT_ANSWER: participantId is the one bound to this connection, never taken from the payload
engine.submitAnswer(roomCode, participantId, questionId, selectedOptionIndex)
      .whenComplete((result, error) -> send(connection, error == null
              ? QuizMessages.answerResult(requestId, result)
              : QuizMessages.error(requestId, error)));
```

`QuizMessages.error` converts a `QuizException` into the matching protocol `ERROR` code and message. Any other failure becomes `INTERNAL_ERROR` without exposing details.

## Events published through the sink

| Event | When |
| --- | --- |
| `QUESTION` | Quiz starts, and after each intermission (`QuestionView` only, no answer key) |
| `LEADERBOARD` | A question closes and more questions remain |
| `QUIZ_ENDED` | The last question closes, or the host ends the quiz (final entries) |

Payloads match `docs/PROTOCOL.md`; events have an empty `requestId` and include `roomCode`.

## Rules implemented

- A question closes when its time limit expires **or** as soon as every active participant has answered.
- One accepted answer per participant per question. Later attempts get `ALREADY_ANSWERED`.
- Rejections: `QUIZ_NOT_STARTED` before start; `QUESTION_EXPIRED` after the deadline, after closing, or for an earlier question; `INVALID_MESSAGE` for an unknown question or an out-of-range option (this does not use up the participant's answer); `FORBIDDEN` for participants not in the session.
- Scoring follows the agreed starting rule: full question points for a correct answer, zero otherwise. `ANSWER_RESULT` acknowledges receipt only. Correctness shows up in the next leaderboard.
- Leaderboard order: score (highest first), then display name, then ID. Equal scores share a rank (1, 2, 2, 4).
- A participant who leaves before the start is removed. One who leaves during the quiz keeps their score but no longer holds up early closing.
- `startQuiz` requires at least one participant and can only run once. `endQuiz` is idempotent. `removeSession` cancels a room's timers.

Defaults: 4 worker threads and a 3-second intermission. Both can be set through the four-argument constructor.

## Testing and demonstration

```bash
mvn -Dtest='lk.quizlink.quiz.*Test' test
mvn compile exec:java -Dexec.mainClass=lk.quizlink.quiz.QuizEngineDemo
```

The unit tests cover scoring, every rejection reason, deadline expiry (with a controllable clock), timer-driven and early closing, 40 participants answering at once, 20 simultaneous duplicate submissions (exactly one accepted), the host ending a quiz early, and timers being cancelled.

`QuizEngineServerIntegrationTest` checks the same rules end to end through the production `QuizLinkServer` over real TCP sockets. It covers:

- scoring and shared ranks
- `QUIZ_NOT_STARTED`, `ALREADY_ANSWERED`, `INVALID_MESSAGE` and late `QUESTION_EXPIRED`
- early close when everyone has answered, and timer close when someone hasn't
- no answer key in `QUESTION` events
- a disconnected student keeping their score without holding up the question

## Two-minute live demonstration

1. Start the server: `mvn compile exec:java -Dexec.mainClass=lk.quizlink.server.ServerApplication`. On macOS, port 5000 is taken by AirPlay Receiver; see the README.
2. Start the host app, connect, select **Member 4 Demo - Quiz Engine** (`data/quizzes/member4-demo.json`) and create a room. Its questions are timed for the demo: Q1 and Q3 allow 20 s, Q2 only 6 s. The answers are TCP, Selector and UDP.
3. Start two student apps, discover the server, and join with the room code.
4. Start the quiz. On Q1, both students answer. The **worker threads** accept both answers, and the question closes **early** without waiting for the timer. Equal scores share rank 1.
5. On Q2, only one student answers. When the 6 s limit runs out, the **timer thread** closes the question and the leaderboard updates.
6. On Q3, close one student window. The other student answers and the quiz ends. The disconnected student keeps their score in the final results.

If the network is unavailable, `QuizEngineDemo` shows the same engine behaviour without any sockets.
