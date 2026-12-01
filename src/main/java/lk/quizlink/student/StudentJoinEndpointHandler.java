package lk.quizlink.student;

/** Receives the TCP endpoint selected by a student before a room join is sent. */
@FunctionalInterface
public interface StudentJoinEndpointHandler {
    void join(String serverHost, int serverPort, StudentJoinRequest request);
}
