package lk.quizlink.host;

import lk.quizlink.common.protocol.ProtocolConstants;

import java.util.ArrayList;
import java.util.List;

/**
 * Command-line options for {@link HostApplication}:
 * <pre>
 *   HostApplication [host] [port] [--offline]
 * </pre>
 * {@code host} and {@code port} pre-fill the connection bar; {@code --offline} pre-ticks
 * Offline demo mode. With no arguments the dashboard behaves exactly as before
 * ({@code localhost}, port 5000, online mode, not connected).
 *
 * @param host    server host to pre-fill
 * @param port    server TCP port to pre-fill
 * @param offline whether to start in Offline demo mode
 */
public record HostLaunchOptions(String host, int port, boolean offline) {

    public static final String DEFAULT_HOST = "localhost";
    public static final String OFFLINE_FLAG = "--offline";

    public HostLaunchOptions {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        host = host.trim();
    }

    public static HostLaunchOptions defaults() {
        return new HostLaunchOptions(DEFAULT_HOST, ProtocolConstants.TCP_PORT, false);
    }

    /**
     * Parses the arguments. The flag may appear anywhere; the remaining values are read as
     * host then port.
     *
     * @throws IllegalArgumentException for an unknown flag, a bad port or too many values
     */
    public static HostLaunchOptions parse(String[] args) {
        boolean offline = false;
        List<String> positional = new ArrayList<>();
        for (String arg : args == null ? new String[0] : args) {
            if (arg == null || arg.isBlank()) {
                continue;
            }
            if (arg.equalsIgnoreCase(OFFLINE_FLAG)) {
                offline = true;
            } else if (arg.startsWith("--")) {
                throw new IllegalArgumentException("Unknown option: " + arg);
            } else {
                positional.add(arg.trim());
            }
        }
        if (positional.size() > 2) {
            throw new IllegalArgumentException("Expected at most [host] [port] but got " + positional);
        }
        String host = positional.isEmpty() ? DEFAULT_HOST : positional.get(0);
        int port = ProtocolConstants.TCP_PORT;
        if (positional.size() == 2) {
            try {
                port = Integer.parseInt(positional.get(1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Port must be a number: " + positional.get(1));
            }
        }
        return new HostLaunchOptions(host, port, offline);
    }

    public static String usage() {
        return "Usage: HostApplication [host] [port] [" + OFFLINE_FLAG + "]";
    }
}
