package lk.quizlink.server;

import lk.quizlink.common.protocol.ProtocolConstants;

import java.io.IOException;

/**
 * Starts the central QuizLink server (Member 2).
 *
 * Usage: ServerApplication [tcpPort] [discoveryPort]
 *   defaults: tcpPort = ProtocolConstants.TCP_PORT (5000),
 *             discoveryPort = ProtocolConstants.DISCOVERY_PORT (5001)
 */
public final class ServerApplication {
    public static void main(String[] args) {
        int tcpPort = ProtocolConstants.TCP_PORT;
        int discoveryPort = ProtocolConstants.DISCOVERY_PORT;

        if (args.length > 0) {
            tcpPort = parsePort(args[0], "tcpPort");
        }
        if (args.length > 1) {
            discoveryPort = parsePort(args[1], "discoveryPort");
        }

        QuizLinkServer server = new QuizLinkServer(tcpPort, discoveryPort);
        try {
            server.open();
        } catch (IOException e) {
            System.err.println("Could not start server on port " + tcpPort + ": " + e.getMessage());
            server.close();
            System.exit(1);
        }

        // Ctrl+C stops UDP discovery, closes client connections, and shuts down quiz workers.
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "quizlink-server-shutdown"));

        server.run(); // blocks here until stop()
    }

    private static int parsePort(String raw, String name) {
        try {
            int port = Integer.parseInt(raw);
            if (port < 1 || port > 65_535) {
                throw new IllegalArgumentException("Port out of range");
            }
            return port;
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid " + name + " '" + raw + "'. Usage: ServerApplication [tcpPort] [discoveryPort]");
            System.exit(1);
            return -1;
        }
    }
}
