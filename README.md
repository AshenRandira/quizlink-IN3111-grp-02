# QuizLink - IN3111 Network Programming

QuizLink is a Java 17 desktop client-server quiz platform for computers on the same LAN. A host creates and manages a quiz, students discover the server, join a room, answer timed questions and view the leaderboard.

## Project status

The core end-to-end workflow is integrated and can be run locally:

1. The server starts a Java NIO TCP service and a UDP discovery service.
2. The Host application connects to the server and creates a quiz room.
3. A Student application discovers the server over UDP or accepts a manually entered address.
4. The Student joins using a room code and display name over a blocking TCP `Socket` client.
5. The server and quiz engine coordinate questions, answers, timers, scoring and leaderboard updates.
6. The Student displays the question, submits answers, leaves the room and returns to the join screen after final results.

The central server, lobby, discovery, quiz engine, Host application, storage and multicast components are integrated through the shared JSON protocol. Integration tests exercise the real socket workflow, including room creation, student joining and quiz-session behavior.

## Technology stack

- Java 17
- Java Swing for the Host and Student desktop interfaces
- Core Java networking: `java.net` and `java.nio`
- Maven
- Gson for JSON serialization
- JUnit 5 for automated tests
- JSON files for quiz definitions and persistence

The project is one Maven module containing the shared classes, server and two desktop clients. It does not use Spring Boot, React or a separate web backend.

## Requirements

Install:

- JDK 17 or newer
- Maven 3.9 or newer
- A graphical desktop environment for the Swing applications

Check the installed versions:

```powershell
java -version
mvn -version
```

Maven must use Java 17 or newer.

## Setup and verification

Clone the repository and run the complete build from the repository root:

```powershell
git clone https://github.com/AshenRandira/quizlink-IN3111-grp-02.git
cd quizlink-IN3111-grp-02
mvn clean verify
```

`mvn clean verify` compiles the project, runs the unit and integration tests, and performs the Maven verification phase. Import `pom.xml` as a Maven project in IntelliJ IDEA, Eclipse or VS Code and select Java 17 as the project language level.

## Run the integrated applications

Run the following commands in three separate terminals from the repository root. In PowerShell, keep the `-Dexec.mainClass` argument in quotes.

### Terminal 1: Server

```powershell
mvn compile exec:java "-Dexec.mainClass=lk.quizlink.server.ServerApplication"
```

`ServerApplication` starts the integrated `QuizLinkServer`, including the NIO TCP server, UDP discovery service, message routing, lobby and quiz engine. The default ports are TCP `5000` and UDP discovery `5001`.

### Terminal 2: Host dashboard

```powershell
mvn compile exec:java "-Dexec.mainClass=lk.quizlink.host.HostApplication"
```

In the Host window:

1. Click **Find server** or enter the server address and port.
2. Select or create a quiz.
3. Click **Create Room**.
4. Share the generated room code with students.
5. Click **Start Quiz** after the students have joined.

### Terminal 3: Student client

```powershell
mvn compile exec:java "-Dexec.mainClass=lk.quizlink.student.StudentApplication"
```

In the Student window:

1. Click **Discover server**, or enter the server address manually.
2. Enter the active room code from the Host.
3. Enter a display name.
4. Click **Join room**.
5. Answer the questions, submit answers and view the leaderboard.

For a same-computer test, `localhost` can be used. For a LAN test, use the address returned by discovery or the host computer's LAN address. The server, Host and Student must be reachable through the configured firewall and network interface.

## Demonstration workflow

The recommended demonstration sequence is:

```text
Server starts
    -> Host discovers and connects
    -> Host creates a room
    -> Server returns a room code
    -> Student discovers the server using UDP
    -> Student sends JOIN_ROOM over TCP
    -> Host starts the quiz
    -> Students answer timed questions
    -> Server sends results and leaderboard updates
```

The Student discovery operation runs away from Swing's Event Dispatch Thread so the interface remains responsive. Manual host and port entry remains available if UDP discovery is unavailable. The Student displays questions through `QuestionView`, so the correct answer is not sent to students before they answer.

## Network configuration

The defaults are declared in `common/protocol/ProtocolConstants.java`.

| Service | Default |
| --- | --- |
| TCP quiz communication | `5000` |
| UDP server discovery | `5001` |
| Announcement multicast | `239.10.10.10:5002` |
| TCP message framing | UTF-8 JSON, one message per line |

The server accepts optional TCP and discovery ports:

```powershell
mvn compile exec:java "-Dexec.mainClass=lk.quizlink.server.ServerApplication" "-Dexec.args=5600 5601"
```

When custom ports are used, enter the matching TCP port in the Host and Student applications. On macOS, AirPlay Receiver may occupy port `5000`; disable it or use custom ports.

## Shared communication protocol

The `common` package is the communication contract shared by the applications:

- `common/model` contains `Quiz`, `Question`, `QuestionView`, `Participant` and `LeaderboardEntry`.
- `Message` contains the common message envelope.
- `MessageType` defines supported protocol messages such as `CREATE_ROOM`, `JOIN_ROOM`, `LEAVE_ROOM`, question events and result events.
- `MessageCodec` converts messages between Java objects and JSON using Gson.
- `ProtocolConstants` contains shared ports, framing and discovery values.

The protocol is documented in [docs/PROTOCOL.md](docs/PROTOCOL.md). The architecture and quiz engine details are available in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) and [docs/QUIZ_ENGINE.md](docs/QUIZ_ENGINE.md).

## Package responsibilities

All paths below are under `src/main/java/lk/quizlink/`.

| Member | Packages | Responsibility |
| --- | --- | --- |
| 1 | `common`, `student` | Shared foundation, protocol coordination, Student Swing UI and blocking TCP Socket client |
| 2 | `server` | Central Java NIO server, client connections and message routing |
| 3 | `discovery`, `lobby` | UDP discovery, room management and participants |
| 4 | `quiz` | Quiz sessions, answers, scoring, timers and worker threads |
| 5 | `host`, `storage`, `multicast` | Host dashboard, JSON persistence and multicast announcements |

`common` is a shared contract. Changes to common models or protocol classes should be reviewed by all affected module owners before merging.

## Standalone quiz engine demo

The quiz engine can also be demonstrated without the network server:

```powershell
mvn compile exec:java "-Dexec.mainClass=lk.quizlink.quiz.QuizEngineDemo"
```

This runs simulated students answering concurrently and demonstrates question timing, answer validation, scoring and leaderboard behavior.

## Testing

Run all tests:

```powershell
mvn test
```

Run the full verification gate:

```powershell
mvn clean verify
```

Tests cover shared message encoding and decoding, model behavior, discovery, Student and Host networking, lobby behavior, quiz engine behavior and integrated socket workflows.

## Project documentation

- [docs/PROTOCOL.md](docs/PROTOCOL.md) - shared JSON message protocol and network framing
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) - module and integration architecture
- [docs/QUIZ_ENGINE.md](docs/QUIZ_ENGINE.md) - quiz engine, timing and scoring behavior
- [docs/QuizLink_Member_1_Demonstration_Guide.pdf](docs/QuizLink_Member_1_Demonstration_Guide.pdf) - demonstration guide for the shared foundation and Student client
- [CONTRIBUTING.md](CONTRIBUTING.md) - team development and contribution rules

## Development workflow

Read the contribution guide and protocol before changing a module. Work on a feature branch, keep changes focused, add or update JUnit tests for new behavior, run `mvn clean verify`, and use a reviewable commit before merging. Do not commit or push changes without the contributor's explicit instruction.
