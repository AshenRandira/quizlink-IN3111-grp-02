package lk.quizlink.multicast;

import lk.quizlink.common.protocol.ProtocolConstants;
import lk.quizlink.multicast.MulticastInterfaces.InterfaceOption;

import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A small subscriber window that proves "subscribed clients receive announcements".
 * <p>
 * It joins the QuizLink multicast group ({@value ProtocolConstants#MULTICAST_GROUP}:{@value
 * ProtocolConstants#MULTICAST_PORT}) through an {@link AnnouncementListener} and shows each
 * announcement with a timestamp. The student application can embed the same listener in the
 * same way; see {@code docs/MEMBER5_HOST_STORAGE_MULTICAST.md}.
 * <p>
 * <b>Threading:</b> announcements arrive on the listener's own background thread, so every UI
 * update goes through {@link SwingUtilities#invokeLater}. Subscribing and unsubscribing (socket
 * bind, group join and leave) run on a dedicated background thread, never on the EDT. Closing
 * the window closes the listener.
 * <p>
 * Usage: {@code AnnouncementViewerApp [roomCode]}. A blank room code receives every room.
 */
public final class AnnouncementViewerApp extends JFrame {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final JTextField roomField = new JTextField(8);
    private final JComboBox<InterfaceOption> interfaceCombo = new JComboBox<>();
    private final JButton subscribeButton = new JButton("Subscribe");
    private final JLabel statusLabel = new JLabel("Not subscribed");
    private final DefaultListModel<String> received = new DefaultListModel<>();
    private final JList<String> receivedList = new JList<>(received);

    /** Owns the listener: only this thread starts or closes it. */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AnnouncementViewer-Worker");
        t.setDaemon(true);
        return t;
    });
    private AnnouncementListener listener; // worker thread only
    private boolean subscribed;            // EDT only

    public AnnouncementViewerApp(String initialRoom) {
        super("QuizLink Announcement Viewer");
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setSize(560, 400);
        setMinimumSize(new Dimension(480, 300));
        setLocationRelativeTo(null);

        roomField.setText(initialRoom == null ? "" : initialRoom);
        roomField.setToolTipText("Room code to follow. Leave blank to receive announcements for every room.");

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 6));
        top.add(new JLabel("Room:"));
        top.add(roomField);
        top.add(new JLabel("Interface:"));
        interfaceCombo.setPrototypeDisplayValue(new InterfaceOption(null, "Wireless LAN adapter (192.168.100.100)"));
        top.add(interfaceCombo);
        top.add(subscribeButton);

        receivedList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane scroll = new JScrollPane(receivedList);
        scroll.setBorder(BorderFactory.createTitledBorder("Received announcements ("
                + ProtocolConstants.MULTICAST_GROUP + ":" + ProtocolConstants.MULTICAST_PORT + ")"));

        statusLabel.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));

        setLayout(new BorderLayout(4, 4));
        add(top, BorderLayout.NORTH);
        add(scroll, BorderLayout.CENTER);
        add(statusLabel, BorderLayout.SOUTH);

        subscribeButton.addActionListener(e -> {
            if (subscribed) {
                unsubscribe();
            } else {
                subscribe();
            }
        });
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                worker.execute(AnnouncementViewerApp.this::closeListener);
                worker.shutdown();
            }
        });

        loadInterfaces();
    }

    private void loadInterfaces() {
        subscribeButton.setEnabled(false);
        statusLabel.setText("Detecting network interfaces...");
        CompletableFuture.supplyAsync(MulticastInterfaces::usableInterfaceOptions, worker)
                .whenComplete((options, error) -> SwingUtilities.invokeLater(() -> {
                    List<InterfaceOption> list = options == null ? List.of() : options;
                    list.forEach(interfaceCombo::addItem);
                    interfaceCombo.addItem(new InterfaceOption(null, "System default"));
                    interfaceCombo.setSelectedIndex(0);
                    subscribeButton.setEnabled(true);
                    statusLabel.setText("Not subscribed. Pick the adapter on the same LAN as the host.");
                }));
    }

    private void subscribe() {
        String roomFilter = normalizeRoomFilter(roomField.getText());
        InterfaceOption option = (InterfaceOption) interfaceCombo.getSelectedItem();
        String via = option == null ? "System default" : option.label();
        setControlsBusy(true);
        statusLabel.setText("Subscribing...");

        worker.execute(() -> {
            try {
                closeListener();
                AnnouncementListener newListener = new AnnouncementListener(roomFilter,
                        announcement -> SwingUtilities.invokeLater(() -> append(announcement)),
                        ProtocolConstants.MULTICAST_GROUP, ProtocolConstants.MULTICAST_PORT,
                        option == null ? null : option.networkInterface());
                newListener.start();
                listener = newListener;
                SwingUtilities.invokeLater(() -> {
                    subscribed = true;
                    setControlsBusy(false);
                    statusLabel.setText("Subscribed to " + (roomFilter == null ? "ALL rooms" : "room " + roomFilter)
                            + " via " + via);
                });
            } catch (Exception ex) {
                closeListener();
                SwingUtilities.invokeLater(() -> {
                    subscribed = false;
                    setControlsBusy(false);
                    statusLabel.setText("Could not subscribe via " + via + ": " + ex.getMessage());
                });
            }
        });
    }

    private void unsubscribe() {
        setControlsBusy(true);
        worker.execute(() -> {
            closeListener();
            SwingUtilities.invokeLater(() -> {
                subscribed = false;
                setControlsBusy(false);
                statusLabel.setText("Not subscribed");
            });
        });
    }

    /** EDT only. Room field and interface can only change while not subscribed. */
    private void setControlsBusy(boolean busy) {
        subscribeButton.setEnabled(!busy);
        subscribeButton.setText(subscribed ? "Unsubscribe" : "Subscribe");
        roomField.setEnabled(!busy && !subscribed);
        interfaceCombo.setEnabled(!busy && !subscribed);
    }

    /** EDT only. */
    private void append(Announcement announcement) {
        received.addElement(formatLine(LocalTime.now(), announcement));
        receivedList.ensureIndexIsVisible(received.size() - 1);
    }

    /** Worker thread only. */
    private void closeListener() {
        if (listener != null) {
            listener.close();
            listener = null;
        }
    }

    // ---------------------------------------------------------------- pure helpers (unit-tested)

    /**
     * Turns the room field into the listener's filter. A blank value means all rooms ({@code null}).
     * Anything else is trimmed and upper-cased, because server room codes are upper case.
     */
    static String normalizeRoomFilter(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        return input.trim().toUpperCase(Locale.ROOT);
    }

    /** One list line, e.g. {@code "[14:03:07] AB12CD  Quiz starts in 2 minutes"}. */
    static String formatLine(LocalTime time, Announcement announcement) {
        return "[" + time.format(TIME_FMT) + "] " + announcement.roomCode() + "  " + announcement.text();
    }

    public static void main(String[] args) {
        String room = args.length > 0 ? args[0] : "";
        SwingUtilities.invokeLater(() -> new AnnouncementViewerApp(room).setVisible(true));
    }
}
