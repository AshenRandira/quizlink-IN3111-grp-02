package lk.quizlink.host;

import javax.swing.SwingUtilities;

/**
 * Main application launcher for the QuizLink host and administration dashboard.
 * <p>
 * Usage: {@code HostApplication [host] [port] [--offline]}. See {@link HostLaunchOptions}.
 */
public final class HostApplication {

    private HostApplication() {
    }

    public static void main(String[] args) {
        HostLaunchOptions options;
        try {
            options = HostLaunchOptions.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println(HostLaunchOptions.usage());
            System.exit(1);
            return;
        }
        SwingUtilities.invokeLater(() -> {
            HostFrame frame = new HostFrame(options);
            frame.setVisible(true);
        });
    }
}
