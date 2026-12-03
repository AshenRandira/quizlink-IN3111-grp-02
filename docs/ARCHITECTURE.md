# Architecture and module boundaries

## Runtime design

Student and host Swing applications connect to one central server over TCP. Clients use blocking `Socket` calls on background threads. The server uses `ServerSocketChannel`, `SocketChannel`, `Selector` and per-connection buffers. Supporting services handle UDP discovery, lobby state, concurrent quiz processing, JSON persistence and multicast announcements.

| Package | Owns | Coordinates with |
| --- | --- | --- |
| `common` | Wire envelope, message types, shared data models | All members |
| `student` | Join, quiz, results UI and student TCP client | Server and discovery |
| `server` | Connections, framing, outbound queues and routing | Lobby and quiz engine |
| `discovery` | UDP request/response and client discovery | Server startup and student UI |
| `lobby` | Room codes, room membership and participant IDs | Server and quiz engine |
| `quiz` | Active sessions, timers, validation, scores and workers | Lobby, server and quiz definitions |
| `host` | Quiz editor, catalogue and host session controls | Storage and server |
| `storage` | Quiz definitions and result files | Host and quiz engine |
| `multicast` | Announcement sender and subscribed client listener | Host actions and both clients |

## Foundation decisions

- One repository and one Maven project; separate Java entry points for each process.
- `Question` includes the stored answer key; `QuestionView` excludes it and is the only question model sent to students.
- Option indexes are zero-based. Question duration is expressed in seconds and scores are integers.
- The server owns participant identity, session timing and score calculation. Client-supplied IDs must be checked against the associated connection.
- The lobby owns room membership; the quiz engine owns active question and score state.
- JSON files under `data/quizzes/` and `data/results/` are resolved relative to the repository root. Only the sample quiz is tracked.
- Multicast is for announcements. Questions, answers and authoritative scores remain on TCP.

## Implementation status and integration handoff

The shared `common` foundation is implemented: validated models, the JSON message envelope and codec, message types, protocol constants, and Gson compatibility tests are in place. The Student client is also implemented: its Swing interface uses a blocking TCP `Socket` on background threads to join a room, receive lobby/question/leaderboard events, submit answers, leave a room, and recover from a lost server connection. The client validates correlated replies and room-scoped events before updating the UI.

The quiz engine is implemented in `lk.quizlink.quiz`. It processes commands on a worker pool and question timers on a scheduler, and delivers results back to the server through a thread-safe `QuizEventSink` and `CompletableFuture`s. See `docs/QUIZ_ENGINE.md` for the integration contract.

The central NIO server, UDP discovery and lobby services are implemented and wired together in `QuizLinkServer`, following `docs/PROTOCOL.md` as the shared payload contract:

- The host connection that sends `CREATE_ROOM` owns the room. Only that connection may start or end its quiz.
- The quiz definition arrives in the `CREATE_ROOM` payload and is registered with both the lobby and the quiz engine.
- Each student connection is bound to the participant ID the lobby assigned. That ID, never a payload value, is passed to the quiz engine.
- Quiz workers return results through futures and `QuizEventSink`. The server queues the outgoing message and wakes the Selector, so only the Selector thread touches connection buffers.
