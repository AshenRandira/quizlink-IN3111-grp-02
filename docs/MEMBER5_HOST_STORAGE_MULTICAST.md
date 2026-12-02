# Member 5: Host application, quiz storage and multicast announcements

This document covers what Member 5 built, how to run it, what the server team still has to wire,
how Member 1 can show announcements in the student app, and exactly what has and has not been
verified.

> **Status in one sentence:** every Member 5 component works and is tested, but the real
> `ServerApplication` on `main` does not yet register the quiz handlers (only `PING` works). A
> live host + student session therefore runs only against the **test-only stand-in server**
> described below, not against `ServerApplication`.

## 1. What I built and where it lives

| Area | Class | Purpose |
| --- | --- | --- |
| Storage | `storage/QuizRepository` | Saves/loads quizzes as JSON files (`data/quizzes/` under the working directory by default; that is, the repository root when started with `mvn exec:java`). Writes to a temp file then moves it into place, so a crash never leaves a half-written quiz. Rejects unsafe IDs (no path traversal) and skips corrupt files instead of failing the whole catalogue. |
| Storage | `storage/StorageException` | Unchecked wrapper for I/O failures. |
| Host networking | `host/HostGateway` | The only interface the dashboard talks to: `createRoom`, `startQuiz`, `endQuiz`, event listener, disconnect listener. |
| Host networking | `host/TcpHostGateway` | Real TCP client. One reader thread, `requestId` correlation, a per-request timeout, unsolicited events routed to the listener. `createRoom` accepts only a correlated `ROOM_CREATED` with a non-blank string `roomCode` (otherwise `INVALID_REPLY`), normalized with `trim()` + `toUpperCase(Locale.ROOT)`. |
| Host networking | `host/MockHostGateway` | Offline demo: simulated room code, a mock participant, a `QUESTION` on start and a `QUIZ_ENDED` on end. It is **not** evidence of networking. |
| Host networking | `host/HostException` | Carries the server's error `code` (e.g. `FORBIDDEN`, `INVALID_ROOM`, `TIMEOUT`). |
| Host UI | `host/HostFrame`, `host/HostApplication` | Swing dashboard: catalogue, editor, connection bar (with **Find server**), session controls, live participants, leaderboard, event log, multicast announcement panel with an **interface chooser**. |
| Host UI logic | `host/HostSessionState` | Explicit state machine `NO_ROOM -> ROOM_CREATED -> RUNNING -> ENDED`, which decides the enabled buttons. |
| Host UI logic | `host/HostEvents` | Pure parsing/formatting of `PARTICIPANTS_UPDATED`, `QUESTION`, `LEADERBOARD`, `QUIZ_ENDED`. Malformed events throw `IllegalArgumentException`, and the UI logs and ignores them. |
| Host UI logic | `host/HostLaunchOptions` | `HostApplication [host] [port] [--offline]`. |
| Host editing | `host/QuizDraft`, `host/QuestionDraft`, `host/QuestionEditorDialog` | Editable drafts, validated into the shared immutable `Quiz`. |
| Multicast | `multicast/Announcement` | `roomCode` + `text` only (max 500 chars, no control characters). |
| Multicast | `multicast/AnnouncementSender` | Sends an `ANNOUNCEMENT` envelope to `239.10.10.10:5002`, TTL = 1, on a chosen interface. |
| Multicast | `multicast/AnnouncementListener` | Joins the group on a background thread, filters by room, calls back off the EDT. |
| Multicast | `multicast/MulticastInterfaces` | Lists usable IPv4 multicast interfaces, picks a default and labels them (`"Wi-Fi (192.168.1.23)"`). |
| Multicast | `multicast/AnnouncementViewerApp` | **Subscriber demo window**: room filter, interface chooser, Subscribe/Unsubscribe, timestamped list. |
| Multicast | `multicast/AnnouncementSenderMain`, `AnnouncementListenerMain` | Two-terminal command-line proof. |
| Test-only | `src/test/java/lk/quizlink/host/integration/StandInServerWiring` | **Stand-in server**: the real `NioServer` + `MessageRouter` + `LobbyService` + `QuizEngine` with test-scope handlers. Not production code. |
| Test-only | `src/test/java/lk/quizlink/host/integration/HostEndToEndTest` | 7 end-to-end scenarios: real `TcpHostGateway` + real `StudentTcpClient` against the stand-in. |

### Dashboard state machine

| State | Create Room | Start Quiz | End Quiz | Send Announcement |
| --- | --- | --- | --- | --- |
| `NO_ROOM` | yes (if connected) | no | no | no |
| `ROOM_CREATED` | no | yes | no | yes |
| `RUNNING` | no | no | yes | yes |
| `ENDED` | yes (new room) | no | no | yes |

`ENDED` is reached by a successful End Quiz **or** by a `QUIZ_ENDED` event (the quiz can also
finish on its own after the last question). The room code **stays visible** after the quiz ends:
the room still exists on the server, so the host can read it out or send a closing announcement.
It is replaced when a new room is created and cleared on disconnect. A disconnect returns the UI
to `Disconnected` / `NO_ROOM` from any state.

## 2. How to run everything

Build and test once: `mvn clean verify`. All commands run from the repository root. PowerShell
needs the `-D...` arguments in double quotes; the same quoted form also works in bash/zsh.

### 2a. Three-terminal live demo (server, host, student)

`ServerApplication` cannot run a quiz yet (Section 4), so terminal 1 runs the
**test-only stand-in**. It binds TCP 5000 (the student app always uses 5000) and UDP discovery 5001.

**Windows PowerShell**

```powershell
# Terminal 1: TEST-ONLY stand-in server (real NioServer + LobbyService + QuizEngine)
mvn -q test-compile exec:java "-Dexec.mainClass=lk.quizlink.host.integration.StandInServerWiring" "-Dexec.classpathScope=test"

# Terminal 2: host dashboard (pre-filled to localhost:5000)
mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.host.HostApplication" "-Dexec.args=localhost 5000"

# Terminal 3: student app
mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.student.StudentApplication"

# Terminal 4 (optional): announcement subscriber window, following one room
mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.multicast.AnnouncementViewerApp" "-Dexec.args=AB12CD"
```

**Linux / macOS (bash/zsh)**: identical commands. The quotes are harmless:

```bash
mvn -q test-compile exec:java "-Dexec.mainClass=lk.quizlink.host.integration.StandInServerWiring" "-Dexec.classpathScope=test"
mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.host.HostApplication" "-Dexec.args=localhost 5000"
mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.student.StudentApplication"
mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.multicast.AnnouncementViewerApp"
```

Once Member 2 wires the real handlers, replace terminal 1 with
`mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.server.ServerApplication"`.

Host options: `HostApplication [host] [port] [--offline]`, e.g.
`"-Dexec.args=192.168.1.20 5000"` or `"-Dexec.args=--offline"`.

### 2b. Two-terminal multicast proof (no server needed)

```powershell
# Terminal A: listen (room filter optional; omit to see every room)
mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.multicast.AnnouncementListenerMain" "-Dexec.args=AB12CD"

# Terminal B: send one announcement
mvn -q compile exec:java "-Dexec.mainClass=lk.quizlink.multicast.AnnouncementSenderMain" "-Dexec.args=AB12CD 'Quiz starts in 2 minutes'"
```

Terminal A prints `[AB12CD] -> Quiz starts in 2 minutes`. The CLI tools use the default
interface. When the wrong adapter is picked, use `AnnouncementViewerApp` and the host dashboard,
which both have an interface chooser.

## 3. Message flows

### Host: create room -> students join -> start -> end

```mermaid
sequenceDiagram
    participant H as Host (TcpHostGateway)
    participant S as Server (NioServer + handlers)
    participant L as LobbyService
    participant Q as QuizEngine
    participant St as Student

    H->>S: CREATE_ROOM {quiz}  requestId=host-1
    S->>L: createRoom(quiz)
    S->>Q: createSession(code, quiz)
    S-->>H: ROOM_CREATED {roomCode}  requestId=host-1
    St->>S: JOIN_ROOM {roomCode, displayName}  requestId=r1
    S->>L: joinRoom -> Participant (server-assigned id)
    S->>Q: addParticipant
    S-->>St: ROOM_JOINED {roomCode, participant}  requestId=r1
    S-->>H: PARTICIPANTS_UPDATED {roomCode, participants}  requestId=""
    S-->>St: PARTICIPANTS_UPDATED  requestId=""
    H->>S: START_QUIZ {roomCode}  requestId=host-2
    Note over S: only the room's host connection, else ERROR FORBIDDEN
    S->>Q: startQuiz (worker thread, future)
    Q-->>S: sink: QUESTION (QuestionView, no answer key)
    S-->>H: QUESTION  requestId=""
    S-->>St: QUESTION  requestId=""
    S-->>H: PONG  requestId=host-2   (ack: no ack MessageType exists)
    St->>S: SUBMIT_ANSWER {questionId, selectedOptionIndex}
    S-->>St: ANSWER_RESULT {accepted}  (identity from the connection, not the payload)
    Q-->>S: sink: LEADERBOARD
    S-->>H: LEADERBOARD  requestId=""
    S-->>St: LEADERBOARD  requestId=""
    H->>S: END_QUIZ {roomCode}  requestId=host-3
    Q-->>S: sink: QUIZ_ENDED (final entries)
    S-->>H: QUIZ_ENDED  requestId=""
    S-->>St: QUIZ_ENDED  requestId=""
    S-->>H: PONG  requestId=host-3
```

The host tells replies and events apart by `requestId`. A non-empty ID completes the matching
pending future (an `ERROR` fails it); an empty ID is an event and goes to the event listener.

### Multicast announcement

```mermaid
sequenceDiagram
    participant H as Host dashboard
    participant N as LAN (239.10.10.10:5002, TTL=1)
    participant V1 as Subscriber, room AB12CD
    participant V2 as Subscriber, room ZZ99ZZ
    H->>N: UDP datagram: ANNOUNCEMENT {roomCode:"AB12CD", text}
    N-->>V1: delivered, room matches -> shown
    N-->>V2: delivered, room differs -> silently dropped
    Note over H,N: No server involved. Best effort: no retries, no acks.
```

Announcements never pass through the TCP server. The host sends them straight to the multicast
group, so `SEND_ANNOUNCEMENT` is not used by the host.

## 4. Server integration requirements (for Members 2, 3 and 4)

| # | Requirement | On `main`? | In my test-only stand-in? |
| --- | --- | --- | --- |
| 1 | Register `CREATE_ROOM`: `LobbyMessages.parseCreateRoomPayload` -> `lobbyService.createRoom` -> `quizEngine.createSession`. Roll back the lobby room if session creation fails. Reply `LobbyMessages.roomCreated(requestId, room)`. | **No** | Yes |
| 2 | Record the creating connection as the room's **host**. | **No** | Yes |
| 3 | Register `START_QUIZ` / `END_QUIZ`: **only the room's host connection** may do it, otherwise `ERROR FORBIDDEN`. Room codes are not credentials: any student knows the code. | **No** | Yes |
| 4 | Acknowledge a successful `START_QUIZ` / `END_QUIZ` with a **`PONG` carrying the same `requestId`** (no ack `MessageType` exists and `common` is frozen). Map failures with `QuizMessages.error`. Use `whenComplete`; never block the Selector thread. | **No** | Yes |
| 5 | Register `JOIN_ROOM`: parse, `lobbyService.joinRoom`, `quizEngine.addParticipant`, then `connection.setRoomCode/setParticipantId` from the server's own data, reply `ROOM_JOINED`, broadcast `PARTICIPANTS_UPDATED` to everyone in the room **including the host**. Invalid room -> `ERROR INVALID_ROOM`. | **No** | Yes |
| 6 | Register `SUBMIT_ANSWER`: use the participant ID stored on the connection, never one from the payload. Reply `QuizMessages.answerResult`. | **No** | Yes (tested with a forged `participantId`) |
| 7 | Register `LEAVE_ROOM` and an `router.onDisconnect` handler: remove the participant from the lobby and engine, broadcast the new roster. | **No** | Yes |
| 8 | Create `QuizEngine` with a `QuizEventSink` that broadcasts `QUESTION` / `LEADERBOARD` / `QUIZ_ENDED` to the host and every student in the room. These events carry `requestId: ""`. | **No** | Yes |
| 9 | When the host disconnects, close the room: `quizEngine.removeSession` + `lobbyService.closeRoom`. The stand-in tells students with an uncorrelated `ERROR INVALID_ROOM` because no `ROOM_CLOSED` type exists; the team should confirm this choice. | **No** | Yes |
| 10 | Start `UdpDiscoveryServer` after the TCP port binds (Member 3 handoff), so **Find server** works. | **No** | Yes (`main` only) |
| 11 | `SEND_ANNOUNCEMENT`: the host does not use it (multicast goes direct). It can stay unregistered. | n/a | n/a |
| 12 | `TcpHostGateway` strictly requires `ROOM_CREATED` with a non-blank string `roomCode`. | Yes (host side) | Yes |

`StandInServerWiring` is about 370 lines (much of it comments) and is written as a reference for the server owners.
Everything in it uses public APIs only, so it can be moved into `ServerApplication` almost as is.

## 5. Handoff for Member 1: showing announcements in the student app

The student app does not use `AnnouncementListener` yet, and I did not change student code. To
add it, subscribe after `ROOM_JOINED` with the **joined room code** as the filter and close the
listener when the student leaves or the window closes:

```java
// Field in the student screen/controller
private AnnouncementListener announcementListener;

// After ROOM_JOINED (call from a background thread: start() binds a socket)
void subscribeToAnnouncements(String joinedRoomCode, NetworkInterface chosenInterface) {
    try {
        announcementListener = new AnnouncementListener(
                joinedRoomCode,                                   // filter: only this room
                announcement -> SwingUtilities.invokeLater(() ->  // callback is NOT on the EDT
                        view.showAnnouncement(announcement.text())),
                ProtocolConstants.MULTICAST_GROUP,
                ProtocolConstants.MULTICAST_PORT,
                chosenInterface);                                 // null = MulticastInterfaces.defaultInterface()
        announcementListener.start();
    } catch (IOException e) {
        // Announcements are best effort: log it and keep the quiz working.
    }
}

// On LEAVE_ROOM, disconnect or window close
void unsubscribeFromAnnouncements() {
    if (announcementListener != null) {
        announcementListener.close();
        announcementListener = null;
    }
}
```

For machines with VPN or virtual adapters, offer a combo box filled from
`MulticastInterfaces.usableInterfaceOptions()` (default first; `toString()` is the label) and pass
`option.networkInterface()`. `AnnouncementViewerApp` is a complete working example of this.

## 6. Network troubleshooting

- **Firewall:** allow inbound **TCP 5000** (server), **UDP 5001** (discovery) and **UDP 5002**
  (announcements) for Java. The automated tests use UDP **5099** on group `239.10.10.11`. On
  Windows, accept the "Allow access" prompt for *Private* networks, or add rules in Windows
  Defender Firewall for `java.exe`.
- **Wi-Fi AP/client isolation:** many campus, guest and hotspot networks block device-to-device
  traffic. Then TCP between laptops, broadcast discovery and multicast all fail. Use a phone
  hotspot or a home router without isolation.
- **VPN and virtual adapters (VirtualBox, Hyper-V, WSL, Docker, VPN clients):** the OS may send or
  join multicast on the wrong adapter. Pick the real Wi-Fi/Ethernet adapter in the host's
  **Interface** combo and in `AnnouncementViewerApp`, or disconnect the VPN.
- **TTL = 1:** announcements never cross a router. Host and subscribers must be on the **same LAN
  segment**. This is intentional.
- **Discovery finds nothing:** discovery needs the server's UDP discovery service (not started by
  `ServerApplication` yet) and a network that passes broadcast. Manual IP entry always works.
- **Room code mismatch:** the subscriber filter is exact. The viewer upper-cases what you type;
  server codes are upper case.

## 7. Verified vs not verified

Evidence is from `mvn clean verify` on one Windows 11 machine (JDK 17, loopback and the default
network interface), plus one manual smoke check of the stand-in's command-line entry point.

| Item | Status | Evidence |
| --- | --- | --- |
| Quiz JSON save/load/delete, safe IDs, corrupt-file handling | **Verified** | `QuizRepositoryTest` |
| `TcpHostGateway` correlation, ERROR mapping, timeouts, disconnect, garbage lines | **Verified** | `TcpHostGatewayTest` |
| Strict `ROOM_CREATED` (wrong type, missing, blank, non-string `roomCode`) and normalization | **Verified** | `TcpHostGatewayTest` |
| Event parsing/formatting, state machine rules, launch options | **Verified** | `HostEventsTest`, `HostSessionStateTest`, `HostLaunchOptionsTest` |
| Host create room -> student joins -> host roster (real NioServer, stand-in handlers) | **Verified** | `HostEndToEndTest` #1 |
| Start -> QUESTION without `correctOptionIndex` -> answer -> LEADERBOARD -> end -> QUIZ_ENDED to host and student | **Verified** | `HostEndToEndTest` #2 |
| Forged `participantId` in SUBMIT_ANSWER is ignored | **Verified** | `HostEndToEndTest` #2 |
| Invalid room -> `INVALID_ROOM`, server keeps serving | **Verified** | `HostEndToEndTest` #3 |
| Non-host START/END -> `FORBIDDEN` | **Verified (stand-in only)** | `HostEndToEndTest` #4. **Not implemented on `main`.** |
| Abrupt student disconnect -> host gets updated roster | **Verified** | `HostEndToEndTest` #5 |
| Host disconnect closes room | **Verified (stand-in only)** | `HostEndToEndTest` #7 |
| Multicast same-machine delivery, room filtering, payload is only `roomCode` + `text` | **Verified on one machine** | `AnnouncementMulticastTest`, `HostEndToEndTest` #6 (test group/port; skipped if multicast is unavailable) |
| Stand-in starts via `exec:java`, answers PING and rejects an unknown room | **Verified (manual, no GUI)** | smoke check |
| Any of the above against the real `ServerApplication` | **Not verified: not possible yet** | handlers not registered on `main` |
| `HostFrame` GUI behaviour (buttons per state, roster/leaderboard panes, final dialog, interface combo, Find server) | **Not verified** | no Swing UI tests; needs a manual run |
| `AnnouncementViewerApp` GUI | **Not verified** | needs a manual run |
| Full GUI-driven host + student session | **Not verified** | needs a manual run |
| Two-computer LAN multicast on the production group `239.10.10.10:5002` | **Not verified** | needs two machines |
| Two-computer TCP session and UDP discovery | **Not verified** | needs two machines |
| Student app displaying announcements | **Not implemented** | Member 1 (Section 5) |

Update this table only after you have actually seen each item work.

## 8. Two-minute individual demo script

Assignment line: *"Create and save a quiz, start a session and send an announcement received by
subscribed clients."*

**Before you start:** terminal 1 runs the stand-in server, terminal 2 runs the host
(`"-Dexec.args=localhost 5000"`), terminal 4 runs `AnnouncementViewerApp` (Subscribe = all rooms).
Optionally terminal 3 runs the student app.

| Time | Do | Say |
| --- | --- | --- |
| 0:00 | Host: **New**, title "Networks Quiz", **Add Question** twice (e.g. 15 s, 10 pts). **Save Quiz**. | "Quizzes are drafts until they validate; saving writes JSON atomically, so the file is never half-written." |
| 0:25 | Click **Reload** and show the quiz in the catalogue. Optionally show the `.json` file in `data/quizzes/`. | "The catalogue is read back from disk, and corrupt files are skipped, not fatal." |
| 0:35 | **Connect**, then **Create Room**. Point at the 6-character code and the State line. | "The server generates the room code. The gateway only accepts a correlated ROOM_CREATED." |
| 0:50 | (Optional) Student joins with the code. Point at the **Participants** list. | "PARTICIPANTS_UPDATED is an event, requestId empty, so it goes to the listener, not a pending request." |
| 1:05 | Pick the Wi-Fi adapter in **Interface**, type "Quiz starts in 1 minute", **Send Announcement**. The viewer window shows it with a timestamp. | "That's UDP multicast to 239.10.10.10:5002, TTL 1. It never goes through the server and never carries answers or scores." |
| 1:25 | **Start Quiz**. Log shows `Question 1/2: ...`. (Student answers; leaderboard updates.) **End Quiz**. The final results dialog appears and Create Room is enabled again. | "Start/End are authorized server-side to the room's host connection; the UI never blocks while waiting." |
| 1:50 | Wrap up. | "Storage, host networking and multicast are mine; the live server wiring is still with Member 2, and my stand-in shows exactly what it needs." |

**Fallback if the server is unavailable:** start the host with `"-Dexec.args=--offline"` (or tick
**Offline demo mode**). Create/save the quiz, Create Room (simulated code + "Alice (Demo)"), Start
(a QUESTION appears in the log), End (final results dialog). The announcement step is **real
multicast** even in offline mode, so the viewer still receives it. Say clearly that the room and
participant are simulated.
