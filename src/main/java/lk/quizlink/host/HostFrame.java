package lk.quizlink.host;

import lk.quizlink.common.model.LeaderboardEntry;
import lk.quizlink.common.model.Participant;
import lk.quizlink.common.model.Quiz;
import lk.quizlink.common.protocol.Message;
import lk.quizlink.common.protocol.ProtocolConstants;
import lk.quizlink.discovery.DiscoveryResult;
import lk.quizlink.discovery.UdpDiscoveryClient;
import lk.quizlink.multicast.Announcement;
import lk.quizlink.multicast.AnnouncementSender;
import lk.quizlink.multicast.MulticastInterfaces;
import lk.quizlink.multicast.MulticastInterfaces.InterfaceOption;
import lk.quizlink.storage.QuizRepository;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.net.InetAddress;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main administration and dashboard window for the QuizLink host.
 * <p>
 * Integrates quiz authoring and persistence (via {@link QuizRepository}), server communication
 * (via {@link HostGateway}) and multicast room announcements (via {@link AnnouncementSender}).
 * <p>
 * <b>Threading:</b> every Swing component is touched only on the Event Dispatch Thread (EDT).
 * Network work never runs on the EDT. Gateway calls return futures whose callbacks hop back with
 * {@link SwingUtilities#invokeLater}. Server events arrive on the gateway's reader thread and
 * are forwarded the same way. UDP discovery runs on a pooled background thread. Multicast sends
 * run on a dedicated single thread that also owns the {@link AnnouncementSender}, so the sender
 * is never used and closed from two threads at once.
 * <p>
 * <b>Session state machine:</b> see {@link HostSessionState}. The room code stays visible after
 * the quiz ends. The room still exists on the server, so the host can read the code out or send
 * a closing announcement to it. It is replaced when a new room is created and cleared on
 * disconnect.
 */
public final class HostFrame extends JFrame {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int LOG_TOP_N = 5;
    private static final String NO_ROOM_TEXT = "------";

    private final QuizRepository repository;
    private HostGateway gateway;

    private QuizDraft currentDraft = new QuizDraft();
    private String currentRoomCode = null;
    private HostSessionState sessionState = HostSessionState.NO_ROOM;
    private boolean requestInFlight = false;
    private String finalResultsShownForRoom = null;

    /** Owns the AnnouncementSender: only this thread creates, uses or closes it. */
    private final ExecutorService multicastExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "HostFrame-Multicast");
        t.setDaemon(true);
        return t;
    });
    private AnnouncementSender announcementSender;      // multicastExecutor only
    private InterfaceOption announcementSenderInterface; // multicastExecutor only

    // Connection components
    private final JTextField hostField = new JTextField("localhost", 10);
    private final JTextField portField = new JTextField(String.valueOf(ProtocolConstants.TCP_PORT), 5);
    private final JButton findServerButton = new JButton("Find server");
    private final JButton connectButton = new JButton("Connect");
    private final JCheckBox offlineDemoCheckBox = new JCheckBox("Offline demo mode");
    private final JLabel statusLabel = new JLabel("Disconnected");

    // Catalogue components
    private final DefaultListModel<Quiz> catalogueListModel = new DefaultListModel<>();
    private final JList<Quiz> catalogueList = new JList<>(catalogueListModel);
    private final JButton newQuizButton = new JButton("New");
    private final JButton deleteQuizButton = new JButton("Delete");
    private final JButton reloadCatalogueButton = new JButton("Reload");

    // Editor components
    private final JTextField quizTitleField = new JTextField(20);
    private final DefaultTableModel questionTableModel = new DefaultTableModel(
            new Object[]{"#", "Question Text", "Correct Answer", "Time (s)", "Points"}, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable questionTable = new JTable(questionTableModel);
    private final JButton addQuestionButton = new JButton("Add Question");
    private final JButton editQuestionButton = new JButton("Edit Question");
    private final JButton deleteQuestionButton = new JButton("Delete Question");
    private final JButton saveQuizButton = new JButton("Save Quiz");

    // Session components
    private final JButton createRoomButton = new JButton("Create Room");
    private final JLabel roomCodeLabel = new JLabel(NO_ROOM_TEXT, SwingConstants.CENTER);
    private final JLabel sessionStateLabel = new JLabel("", SwingConstants.CENTER);
    private final JButton startQuizButton = new JButton("Start Quiz");
    private final JButton endQuizButton = new JButton("End Quiz");

    // Live room view
    private final DefaultListModel<String> rosterModel = new DefaultListModel<>();
    private final JList<String> rosterList = new JList<>(rosterModel);
    private final JLabel rosterCountLabel = new JLabel("Participants: 0");
    private final DefaultTableModel leaderboardModel = new DefaultTableModel(
            new Object[]{"#", "Name", "Score"}, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable leaderboardTable = new JTable(leaderboardModel);

    // Announcement components
    private final JComboBox<InterfaceOption> interfaceCombo = new JComboBox<>();
    private final JTextField announcementField = new JTextField(18);
    private final JButton sendAnnouncementButton = new JButton("Send Announcement");

    // Event log
    private final JTextArea eventLogArea = new JTextArea(10, 24);

    /** Opens the dashboard with default settings (localhost:5000, online mode). */
    public HostFrame() {
        this(HostLaunchOptions.defaults());
    }

    public HostFrame(HostLaunchOptions options) {
        super("QuizLink Host Dashboard");
        this.repository = new QuizRepository();

        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setMinimumSize(new Dimension(1100, 720));
        setSize(1180, 780);
        setLocationRelativeTo(null);

        hostField.setText(options.host());
        portField.setText(String.valueOf(options.port()));

        initComponents();
        setupListeners();
        reloadCatalogue();
        updateSessionState();
        loadInterfacesInBackground();

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                cleanupResources();
            }
        });

        if (options.offline()) {
            offlineDemoCheckBox.setSelected(true);
            hostField.setEnabled(false);
            portField.setEnabled(false);
            findServerButton.setEnabled(false);
            connectOfflineDemo();
        }
    }

    // =====================================================================================
    // Layout
    // =====================================================================================

    private void initComponents() {
        setLayout(new BorderLayout(5, 5));

        // 1. Connection bar (North)
        add(createConnectionBar(), BorderLayout.NORTH);

        // 2. Main content split into Left (Catalogue), Centre (Editor), Right (Session & Log)
        JPanel mainPanel = new JPanel(new BorderLayout(8, 8));
        mainPanel.setBorder(BorderFactory.createEmptyBorder(6, 8, 8, 8));

        mainPanel.add(createCataloguePanel(), BorderLayout.WEST);
        mainPanel.add(createEditorPanel(), BorderLayout.CENTER);
        mainPanel.add(createSessionPanel(), BorderLayout.EAST);

        add(mainPanel, BorderLayout.CENTER);
    }

    private JPanel createConnectionBar() {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 8));
        bar.setBorder(BorderFactory.createEtchedBorder());

        bar.add(new JLabel("Host:"));
        bar.add(hostField);
        bar.add(new JLabel("Port:"));
        bar.add(portField);
        findServerButton.setToolTipText("Find a QuizLink server on this LAN using UDP discovery (port "
                + ProtocolConstants.DISCOVERY_PORT + "). Manual entry always works.");
        bar.add(findServerButton);
        bar.add(connectButton);
        bar.add(offlineDemoCheckBox);

        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.BOLD));
        statusLabel.setForeground(Color.RED.darker());
        bar.add(Box.createHorizontalStrut(15));
        bar.add(new JLabel("Status:"));
        bar.add(statusLabel);

        return bar;
    }

    private JPanel createCataloguePanel() {
        JPanel panel = new JPanel(new BorderLayout(5, 5));
        panel.setPreferredSize(new Dimension(220, 0));
        panel.setBorder(BorderFactory.createTitledBorder("Quiz Catalogue"));

        catalogueList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        catalogueList.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof Quiz q) {
                    setText(q.title() + " (" + q.questions().size() + " Qs)");
                }
                return this;
            }
        });

        panel.add(new JScrollPane(catalogueList), BorderLayout.CENTER);

        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 4));
        buttonPanel.add(newQuizButton);
        buttonPanel.add(deleteQuizButton);
        buttonPanel.add(reloadCatalogueButton);
        panel.add(buttonPanel, BorderLayout.SOUTH);

        return panel;
    }

    private JPanel createEditorPanel() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBorder(BorderFactory.createTitledBorder("Quiz Editor"));

        // Title row
        JPanel titlePanel = new JPanel(new BorderLayout(6, 6));
        titlePanel.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
        titlePanel.add(new JLabel("Quiz Title:"), BorderLayout.WEST);
        titlePanel.add(quizTitleField, BorderLayout.CENTER);
        panel.add(titlePanel, BorderLayout.NORTH);

        // Questions table
        questionTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        questionTable.getColumnModel().getColumn(0).setPreferredWidth(35);
        questionTable.getColumnModel().getColumn(1).setPreferredWidth(250);
        questionTable.getColumnModel().getColumn(2).setPreferredWidth(120);
        questionTable.getColumnModel().getColumn(3).setPreferredWidth(60);
        questionTable.getColumnModel().getColumn(4).setPreferredWidth(50);
        panel.add(new JScrollPane(questionTable), BorderLayout.CENTER);

        // Buttons under table
        JPanel footerPanel = new JPanel(new BorderLayout());
        JPanel editButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        editButtons.add(addQuestionButton);
        editButtons.add(editQuestionButton);
        editButtons.add(deleteQuestionButton);

        JPanel savePanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 4));
        saveQuizButton.setFont(saveQuizButton.getFont().deriveFont(Font.BOLD));
        savePanel.add(saveQuizButton);

        footerPanel.add(editButtons, BorderLayout.WEST);
        footerPanel.add(savePanel, BorderLayout.EAST);
        panel.add(footerPanel, BorderLayout.SOUTH);

        return panel;
    }

    private JPanel createSessionPanel() {
        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.setPreferredSize(new Dimension(380, 0));
        panel.setBorder(BorderFactory.createTitledBorder("Session & Events"));

        JPanel controls = new JPanel();
        controls.setLayout(new BoxLayout(controls, BoxLayout.Y_AXIS));

        // Room Code block
        JPanel roomCodeBox = new JPanel(new BorderLayout(2, 2));
        roomCodeBox.setBorder(BorderFactory.createTitledBorder("Active Room Code"));
        roomCodeLabel.setFont(new Font(Font.MONOSPACED, Font.BOLD, 26));
        roomCodeLabel.setForeground(new Color(24, 76, 150));
        roomCodeBox.add(roomCodeLabel, BorderLayout.CENTER);
        sessionStateLabel.setFont(sessionStateLabel.getFont().deriveFont(Font.ITALIC, 11f));
        roomCodeBox.add(sessionStateLabel, BorderLayout.SOUTH);
        controls.add(roomCodeBox);
        controls.add(Box.createVerticalStrut(4));

        // Room and quiz buttons
        JPanel buttonBox = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 4));
        buttonBox.add(createRoomButton);
        buttonBox.add(startQuizButton);
        buttonBox.add(endQuizButton);
        controls.add(buttonBox);
        controls.add(Box.createVerticalStrut(4));

        // Live room: participants + leaderboard side by side
        JPanel liveBox = new JPanel(new GridLayout(1, 2, 6, 0));
        liveBox.setPreferredSize(new Dimension(360, 150));
        liveBox.setMaximumSize(new Dimension(Integer.MAX_VALUE, 150));

        JPanel rosterPanel = new JPanel(new BorderLayout(2, 2));
        rosterPanel.setBorder(BorderFactory.createTitledBorder("Participants"));
        rosterPanel.add(rosterCountLabel, BorderLayout.NORTH);
        rosterPanel.add(new JScrollPane(rosterList), BorderLayout.CENTER);
        liveBox.add(rosterPanel);

        JPanel leaderboardPanel = new JPanel(new BorderLayout(2, 2));
        leaderboardPanel.setBorder(BorderFactory.createTitledBorder("Leaderboard"));
        leaderboardTable.getColumnModel().getColumn(0).setPreferredWidth(25);
        leaderboardTable.getColumnModel().getColumn(1).setPreferredWidth(90);
        leaderboardTable.getColumnModel().getColumn(2).setPreferredWidth(40);
        leaderboardPanel.add(new JScrollPane(leaderboardTable), BorderLayout.CENTER);
        liveBox.add(leaderboardPanel);

        controls.add(liveBox);
        controls.add(Box.createVerticalStrut(4));

        // Multicast announcements
        JPanel announcementBox = new JPanel(new BorderLayout(4, 4));
        announcementBox.setBorder(BorderFactory.createTitledBorder("LAN Announcement (Multicast "
                + ProtocolConstants.MULTICAST_GROUP + ":" + ProtocolConstants.MULTICAST_PORT + ")"));
        JPanel interfaceRow = new JPanel(new BorderLayout(4, 4));
        interfaceRow.add(new JLabel("Interface:"), BorderLayout.WEST);
        interfaceCombo.setToolTipText("Network adapter used to send announcements. Pick your Wi-Fi/LAN adapter, "
                + "not a VPN or virtual adapter.");
        interfaceRow.add(interfaceCombo, BorderLayout.CENTER);
        announcementBox.add(interfaceRow, BorderLayout.NORTH);
        announcementBox.add(announcementField, BorderLayout.CENTER);
        announcementBox.add(sendAnnouncementButton, BorderLayout.SOUTH);
        controls.add(announcementBox);
        controls.add(Box.createVerticalStrut(6));

        panel.add(controls, BorderLayout.NORTH);

        // Event log
        JPanel logPanel = new JPanel(new BorderLayout(4, 4));
        logPanel.setBorder(BorderFactory.createTitledBorder("Event Log"));
        eventLogArea.setEditable(false);
        eventLogArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        eventLogArea.setLineWrap(true);
        eventLogArea.setWrapStyleWord(true);
        logPanel.add(new JScrollPane(eventLogArea), BorderLayout.CENTER);
        panel.add(logPanel, BorderLayout.CENTER);

        return panel;
    }

    // =====================================================================================
    // Listeners
    // =====================================================================================

    private void setupListeners() {
        // Connection & Demo mode
        offlineDemoCheckBox.addActionListener(e -> {
            boolean demo = offlineDemoCheckBox.isSelected();
            hostField.setEnabled(!demo);
            portField.setEnabled(!demo);
            findServerButton.setEnabled(!demo);
            if (demo) {
                connectOfflineDemo();
            } else if (gateway instanceof MockHostGateway) {
                disconnectGateway();
            }
        });

        connectButton.addActionListener(e -> {
            if (gateway != null) {
                disconnectGateway();
            } else if (offlineDemoCheckBox.isSelected()) {
                connectOfflineDemo();
            } else {
                connectTcpGateway();
            }
        });

        findServerButton.addActionListener(e -> onFindServer());

        // Catalogue listeners
        catalogueList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                Quiz selected = catalogueList.getSelectedValue();
                if (selected != null) {
                    loadQuizIntoEditor(selected);
                }
            }
        });

        newQuizButton.addActionListener(e -> {
            catalogueList.clearSelection();
            currentDraft = new QuizDraft();
            quizTitleField.setText("");
            refreshQuestionTable();
            logEvent("Started new empty quiz draft.");
        });

        deleteQuizButton.addActionListener(e -> {
            Quiz selected = catalogueList.getSelectedValue();
            if (selected == null) {
                JOptionPane.showMessageDialog(this, "Select a quiz to delete.", "Information", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            int opt = JOptionPane.showConfirmDialog(this,
                    "Are you sure you want to delete quiz \"" + selected.title() + "\"?",
                    "Confirm Deletion", JOptionPane.YES_NO_OPTION);
            if (opt == JOptionPane.YES_OPTION) {
                boolean deleted = repository.delete(selected.id());
                if (deleted) {
                    logEvent("Deleted quiz: " + selected.title());
                    reloadCatalogue();
                    newQuizButton.doClick();
                } else {
                    JOptionPane.showMessageDialog(this, "Could not delete quiz file.", "Error", JOptionPane.ERROR_MESSAGE);
                }
            }
        });

        reloadCatalogueButton.addActionListener(e -> reloadCatalogue());

        // Editor listeners
        addQuestionButton.addActionListener(e -> {
            QuestionDraft newQuestion = new QuestionDraft();
            newQuestion.setId("q" + (currentDraft.getQuestions().size() + 1));
            QuestionEditorDialog dialog = new QuestionEditorDialog(this, newQuestion);
            dialog.setVisible(true);
            if (dialog.isSaved()) {
                currentDraft.getQuestions().add(newQuestion);
                refreshQuestionTable();
                logEvent("Added question: " + newQuestion.getText());
            }
        });

        editQuestionButton.addActionListener(e -> {
            int selectedRow = questionTable.getSelectedRow();
            if (selectedRow < 0 || selectedRow >= currentDraft.getQuestions().size()) {
                JOptionPane.showMessageDialog(this, "Select a question to edit.", "Information", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            QuestionDraft target = currentDraft.getQuestions().get(selectedRow);
            QuestionDraft copy = target.copy();
            QuestionEditorDialog dialog = new QuestionEditorDialog(this, copy);
            dialog.setVisible(true);
            if (dialog.isSaved()) {
                currentDraft.getQuestions().set(selectedRow, copy);
                refreshQuestionTable();
                logEvent("Updated question #" + (selectedRow + 1));
            }
        });

        deleteQuestionButton.addActionListener(e -> {
            int selectedRow = questionTable.getSelectedRow();
            if (selectedRow < 0 || selectedRow >= currentDraft.getQuestions().size()) {
                JOptionPane.showMessageDialog(this, "Select a question to delete.", "Information", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            currentDraft.getQuestions().remove(selectedRow);
            refreshQuestionTable();
            logEvent("Removed question #" + (selectedRow + 1));
        });

        saveQuizButton.addActionListener(e -> saveCurrentQuiz());

        // Session controls
        createRoomButton.addActionListener(e -> onCreateRoom());
        startQuizButton.addActionListener(e -> onStartQuiz());
        endQuizButton.addActionListener(e -> onEndQuiz());

        // Announcements
        interfaceCombo.addActionListener(e -> onInterfaceChanged());
        sendAnnouncementButton.addActionListener(e -> onSendAnnouncement());
        announcementField.addActionListener(e -> {
            if (sendAnnouncementButton.isEnabled()) {
                onSendAnnouncement();
            }
        });
    }

    // =====================================================================================
    // Connection
    // =====================================================================================

    private void connectOfflineDemo() {
        disconnectGateway();
        MockHostGateway mock = new MockHostGateway();
        setGateway(mock, "Offline demo");
        logEvent("Enabled offline demo mode using MockHostGateway (simulated, no network).");
    }

    private void connectTcpGateway() {
        String host = hostField.getText().trim();
        int port;
        try {
            port = Integer.parseInt(portField.getText().trim());
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(this, "Invalid port number.", "Input Error", JOptionPane.ERROR_MESSAGE);
            return;
        }

        connectButton.setEnabled(false);
        statusLabel.setText("Connecting...");
        statusLabel.setForeground(Color.ORANGE.darker());
        logEvent("Connecting to server at " + host + ":" + port + "...");

        CompletableFuture.runAsync(() -> {
            try {
                TcpHostGateway tcpGateway = new TcpHostGateway(host, port);
                SwingUtilities.invokeLater(() -> {
                    setGateway(tcpGateway, "Connected (" + host + ":" + port + ")");
                    logEvent("Connected to server successfully.");
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    disconnectGateway();
                    JOptionPane.showMessageDialog(HostFrame.this,
                            "Failed to connect to " + host + ":" + port + "\n" + ex.getMessage(),
                            "Connection Error", JOptionPane.ERROR_MESSAGE);
                    logEvent("Connection failed: " + ex.getMessage());
                });
            }
        });
    }

    /** Runs one UDP discovery attempt off the EDT and fills the host/port fields if a server answers. */
    private void onFindServer() {
        findServerButton.setEnabled(false);
        logEvent("Searching for a QuizLink server on the LAN (UDP " + ProtocolConstants.DISCOVERY_PORT + ")...");
        CompletableFuture.supplyAsync(() -> {
            try {
                return new UdpDiscoveryClient().discover();
            } catch (java.io.IOException e) {
                throw new CompletionException(e);
            }
        }).whenComplete((result, error) -> SwingUtilities.invokeLater(() -> {
            findServerButton.setEnabled(!offlineDemoCheckBox.isSelected());
            if (error != null) {
                Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
                logEvent("Discovery failed: " + cause.getMessage() + ". Enter the server IP manually.");
                JOptionPane.showMessageDialog(this, "Discovery failed: " + cause.getMessage()
                        + "\nEnter the server IP manually.", "Find server", JOptionPane.WARNING_MESSAGE);
                return;
            }
            Optional<DiscoveryResult> found = result;
            if (found.isPresent()) {
                hostField.setText(found.get().serverIpAddress());
                portField.setText(String.valueOf(found.get().tcpPort()));
                logEvent("Found server at " + found.get().serverIpAddress() + ":" + found.get().tcpPort()
                        + ". Press Connect.");
            } else {
                logEvent("No server found, enter IP manually.");
                JOptionPane.showMessageDialog(this, "No server found, enter IP manually.\n"
                                + "(Discovery needs the server's UDP discovery service and a LAN that allows broadcast.)",
                        "Find server", JOptionPane.INFORMATION_MESSAGE);
            }
        }));
    }

    private void setGateway(HostGateway newGateway, String statusText) {
        this.gateway = newGateway;
        // Events and disconnects are tagged with the gateway they came from, so a late callback
        // from an old connection can never change the state of a newer one.
        newGateway.setEventListener(message -> SwingUtilities.invokeLater(() -> {
            if (gateway == newGateway) {
                handleServerEvent(message);
            }
        }));
        newGateway.setDisconnectListener(() -> SwingUtilities.invokeLater(() -> {
            if (gateway == newGateway) {
                logEvent("Disconnected from server.");
                disconnectGateway();
            }
        }));

        connectButton.setText("Disconnect");
        connectButton.setEnabled(true);
        statusLabel.setText(statusText);
        statusLabel.setForeground(new Color(20, 130, 40));
        updateSessionState();
    }

    private void disconnectGateway() {
        if (gateway != null) {
            try {
                gateway.close();
            } catch (Exception ignored) {
            }
            gateway = null;
        }

        requestInFlight = false;
        currentRoomCode = null;
        roomCodeLabel.setText(NO_ROOM_TEXT);
        clearLiveRoomView();
        setSessionState(HostSessionState.NO_ROOM);

        connectButton.setText("Connect");
        connectButton.setEnabled(true);
        statusLabel.setText("Disconnected");
        statusLabel.setForeground(Color.RED.darker());
    }

    // =====================================================================================
    // Server events (always on the EDT: see setGateway)
    // =====================================================================================

    private void handleServerEvent(Message message) {
        try {
            switch (message.type()) {
                case PARTICIPANTS_UPDATED -> onRoster(HostEvents.parseRoster(message));
                case QUESTION -> onQuestion(HostEvents.parseQuestion(message));
                case LEADERBOARD, QUIZ_ENDED -> onStandings(HostEvents.parseStandings(message));
                default -> logEvent("Ignored unexpected server event: " + message.type());
            }
        } catch (RuntimeException ex) {
            logEvent("Ignored malformed " + message.type() + " event: " + ex.getMessage());
        }
    }

    private boolean isForCurrentRoom(String roomCode, String eventName) {
        if (currentRoomCode != null && currentRoomCode.equalsIgnoreCase(roomCode)) {
            return true;
        }
        logEvent("Ignored " + eventName + " for room " + roomCode + " (current room: "
                + (currentRoomCode == null ? "none" : currentRoomCode) + ").");
        return false;
    }

    private void onRoster(HostEvents.Roster roster) {
        if (!isForCurrentRoom(roster.roomCode(), "PARTICIPANTS_UPDATED")) {
            return;
        }
        rosterModel.clear();
        for (Participant participant : roster.participants()) {
            rosterModel.addElement(participant.displayName());
        }
        rosterCountLabel.setText("Participants: " + roster.participants().size());
        logEvent("Roster: " + HostEvents.formatRoster(roster.participants()));
    }

    private void onQuestion(HostEvents.QuestionShown question) {
        if (!isForCurrentRoom(question.roomCode(), "QUESTION")) {
            return;
        }
        logEvent(HostEvents.formatQuestion(question));
    }

    private void onStandings(HostEvents.Standings standings) {
        String eventName = standings.isFinal() ? "QUIZ_ENDED" : "LEADERBOARD";
        if (!isForCurrentRoom(standings.roomCode(), eventName)) {
            return;
        }
        showLeaderboard(standings.entries());
        if (!standings.isFinal()) {
            logEvent("Leaderboard: " + HostEvents.formatTop(standings.entries(), LOG_TOP_N));
            return;
        }

        logEvent("Quiz ended. Final leaderboard: " + HostEvents.formatTop(standings.entries(), 10));
        setSessionState(HostSessionState.ENDED);
        if (!standings.roomCode().equalsIgnoreCase(finalResultsShownForRoom)) {
            finalResultsShownForRoom = standings.roomCode();
            showFinalResultsDialog(standings);
        }
    }

    private void showLeaderboard(List<LeaderboardEntry> entries) {
        leaderboardModel.setRowCount(0);
        for (LeaderboardEntry entry : entries) {
            leaderboardModel.addRow(new Object[]{entry.rank(), entry.displayName(), entry.score()});
        }
    }

    private void showFinalResultsDialog(HostEvents.Standings standings) {
        StringBuilder text = new StringBuilder("Final results for room " + standings.roomCode() + ":\n\n");
        if (standings.entries().isEmpty()) {
            text.append("(no participants)\n");
        }
        for (LeaderboardEntry entry : standings.entries()) {
            text.append("#").append(entry.rank()).append("  ").append(entry.displayName())
                    .append("  -  ").append(entry.score()).append(" pts\n");
        }
        text.append("\nYou can now create a new room.");
        // Shown after the current event finishes so the log/table update is painted first.
        SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, text.toString(),
                "Quiz Ended", JOptionPane.INFORMATION_MESSAGE));
    }

    private void clearLiveRoomView() {
        rosterModel.clear();
        rosterCountLabel.setText("Participants: 0");
        leaderboardModel.setRowCount(0);
    }

    // =====================================================================================
    // Quiz storage
    // =====================================================================================

    private void saveCurrentQuiz() {
        currentDraft.setTitle(quizTitleField.getText().trim());
        try {
            Quiz quiz = currentDraft.toQuiz();
            repository.save(quiz);
            reloadCatalogue();
            logEvent("Saved quiz: \"" + quiz.title() + "\" [ID: " + quiz.id() + "]");
            JOptionPane.showMessageDialog(this, "Quiz saved successfully!", "Success", JOptionPane.INFORMATION_MESSAGE);
        } catch (IllegalArgumentException ex) {
            JOptionPane.showMessageDialog(this, ex.getMessage(), "Validation Error", JOptionPane.WARNING_MESSAGE);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Failed to save quiz: " + ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    // =====================================================================================
    // Session commands
    // =====================================================================================

    private void onCreateRoom() {
        if (gateway == null || !sessionState.canCreateRoom()) {
            JOptionPane.showMessageDialog(this, "Connect to a server or enable offline demo mode first.", "Notice", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        currentDraft.setTitle(quizTitleField.getText().trim());
        Quiz quiz;
        try {
            quiz = currentDraft.toQuiz();
            repository.save(quiz);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Please fix quiz errors before creating a room:\n" + ex.getMessage(),
                    "Validation Error", JOptionPane.WARNING_MESSAGE);
            return;
        }

        HostGateway source = gateway;
        setRequestInFlight(true);
        logEvent("Requesting room creation for \"" + quiz.title() + "\"...");

        source.createRoom(quiz).whenComplete((code, error) -> SwingUtilities.invokeLater(() -> {
            if (gateway != source) {
                return; // disconnected meanwhile; disconnectGateway() already reset the UI
            }
            setRequestInFlight(false);
            if (error != null) {
                handleGatewayError("Create Room Failed", error);
                return;
            }
            currentRoomCode = code;
            finalResultsShownForRoom = null;
            roomCodeLabel.setText(code);
            clearLiveRoomView();
            setSessionState(HostSessionState.ROOM_CREATED);
            logEvent("Room created! Room Code: " + code + " (share it with students)");
        }));
    }

    private void onStartQuiz() {
        if (gateway == null || currentRoomCode == null || !sessionState.canStartQuiz()) {
            return;
        }
        HostGateway source = gateway;
        String room = currentRoomCode;
        setRequestInFlight(true);
        logEvent("Starting quiz in room " + room + "...");

        source.startQuiz(room).whenComplete((res, error) -> SwingUtilities.invokeLater(() -> {
            if (gateway != source) {
                return;
            }
            setRequestInFlight(false);
            if (error != null) {
                handleGatewayError("Start Quiz Failed", error);
                return;
            }
            // A fast QUIZ_ENDED could already have moved us to ENDED: never go backwards.
            if (sessionState == HostSessionState.ROOM_CREATED && room.equals(currentRoomCode)) {
                setSessionState(HostSessionState.RUNNING);
            }
            logEvent("Quiz is now RUNNING in room: " + room);
        }));
    }

    private void onEndQuiz() {
        if (gateway == null || currentRoomCode == null || !sessionState.canEndQuiz()) {
            return;
        }
        HostGateway source = gateway;
        String room = currentRoomCode;
        setRequestInFlight(true);
        logEvent("Ending quiz in room " + room + "...");

        source.endQuiz(room).whenComplete((res, error) -> SwingUtilities.invokeLater(() -> {
            if (gateway != source) {
                return;
            }
            setRequestInFlight(false);
            if (error != null) {
                handleGatewayError("End Quiz Failed", error);
                return;
            }
            if (room.equals(currentRoomCode)) {
                setSessionState(HostSessionState.ENDED);
            }
            logEvent("End of quiz confirmed for room " + room + ". Waiting for final results (QUIZ_ENDED).");
        }));
    }

    // =====================================================================================
    // Multicast announcements
    // =====================================================================================

    /** Enumerates network interfaces off the EDT (it can be slow on Windows), then fills the combo. */
    private void loadInterfacesInBackground() {
        interfaceCombo.setEnabled(false);
        CompletableFuture.supplyAsync(MulticastInterfaces::usableInterfaceOptions, multicastExecutor)
                .whenComplete((options, error) -> SwingUtilities.invokeLater(() -> {
                    interfaceCombo.removeAllItems();
                    if (options != null) {
                        for (InterfaceOption option : options) {
                            interfaceCombo.addItem(option);
                        }
                    }
                    // Last resort: let the operating system's routing table pick the adapter.
                    interfaceCombo.addItem(new InterfaceOption(null, "System default (OS routing)"));
                    interfaceCombo.setSelectedIndex(0); // usableInterfaceOptions() puts the default first
                    interfaceCombo.setEnabled(true);
                }));
    }

    private void onInterfaceChanged() {
        InterfaceOption selected = (InterfaceOption) interfaceCombo.getSelectedItem();
        if (selected == null || !interfaceCombo.isEnabled()) {
            return;
        }
        // Close the old sender; the next announcement lazily creates one bound to the new adapter.
        multicastExecutor.execute(this::closeAnnouncementSender);
        logEvent("Multicast interface: " + selected.label());
    }

    private void onSendAnnouncement() {
        if (currentRoomCode == null || !sessionState.canAnnounce()) {
            JOptionPane.showMessageDialog(this, "Cannot send announcement without an active room.", "Notice", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        String text = announcementField.getText().trim();
        if (text.isEmpty()) {
            return;
        }

        Announcement announcement;
        try {
            announcement = new Announcement(currentRoomCode, text);
        } catch (IllegalArgumentException ex) {
            JOptionPane.showMessageDialog(this, ex.getMessage(), "Announcement Validation Error", JOptionPane.WARNING_MESSAGE);
            return;
        }
        InterfaceOption option = (InterfaceOption) interfaceCombo.getSelectedItem();
        String via = option == null ? "System default" : option.label();

        multicastExecutor.execute(() -> {
            try {
                senderFor(option).send(announcement);
                SwingUtilities.invokeLater(() -> {
                    logEvent("Multicast announcement sent via " + via + " to room "
                            + announcement.roomCode() + ": \"" + announcement.text() + "\"");
                    announcementField.setText("");
                });
            } catch (Exception ex) {
                closeAnnouncementSender();
                SwingUtilities.invokeLater(() -> {
                    logEvent("Announcement error (via " + via + "): " + ex.getMessage());
                    JOptionPane.showMessageDialog(this, "Failed to send announcement via " + via + ":\n"
                            + ex.getMessage(), "Network Error", JOptionPane.ERROR_MESSAGE);
                });
            }
        });
    }

    /** multicastExecutor only: returns a sender bound to {@code option}, recreating it if needed. */
    private AnnouncementSender senderFor(InterfaceOption option) throws java.io.IOException {
        if (announcementSender == null || announcementSender.isClosed() || announcementSenderInterface != option) {
            closeAnnouncementSender();
            announcementSender = new AnnouncementSender(
                    InetAddress.getByName(ProtocolConstants.MULTICAST_GROUP),
                    ProtocolConstants.MULTICAST_PORT,
                    option == null ? null : option.networkInterface());
            announcementSenderInterface = option;
        }
        return announcementSender;
    }

    /** multicastExecutor only. */
    private void closeAnnouncementSender() {
        if (announcementSender != null) {
            try {
                announcementSender.close();
            } catch (Exception ignored) {
            }
            announcementSender = null;
            announcementSenderInterface = null;
        }
    }

    // =====================================================================================
    // State and helpers
    // =====================================================================================

    private void handleGatewayError(String title, Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        String message = cause.getMessage();
        if (cause instanceof HostException hostException) {
            message = message + " [" + hostException.getCode() + "]";
        }
        logEvent(title + ": " + message);
        JOptionPane.showMessageDialog(this, message, title, JOptionPane.ERROR_MESSAGE);
    }

    private void setSessionState(HostSessionState newState) {
        if (sessionState != newState) {
            sessionState = newState;
        }
        updateSessionState();
    }

    private void setRequestInFlight(boolean inFlight) {
        requestInFlight = inFlight;
        updateSessionState();
    }

    private void updateSessionState() {
        boolean connected = gateway != null;
        boolean idle = !requestInFlight;

        createRoomButton.setEnabled(connected && idle && sessionState.canCreateRoom());
        startQuizButton.setEnabled(connected && idle && sessionState.canStartQuiz());
        endQuizButton.setEnabled(connected && idle && sessionState.canEndQuiz());
        sendAnnouncementButton.setEnabled(sessionState.canAnnounce());

        String stateText = switch (sessionState) {
            case NO_ROOM -> connected ? "No room yet: create one" : "Not connected";
            case ROOM_CREATED -> "Waiting for students: press Start";
            case RUNNING -> "Quiz running";
            case ENDED -> "Quiz ended: create a new room when ready";
        };
        sessionStateLabel.setText("State: " + sessionState + " (" + stateText + ")");
    }

    private void loadQuizIntoEditor(Quiz quiz) {
        currentDraft = QuizDraft.fromQuiz(quiz);
        quizTitleField.setText(quiz.title());
        refreshQuestionTable();
        logEvent("Loaded quiz: " + quiz.title() + " (" + quiz.questions().size() + " questions)");
    }

    private void refreshQuestionTable() {
        questionTableModel.setRowCount(0);
        List<QuestionDraft> questions = currentDraft.getQuestions();
        for (int i = 0; i < questions.size(); i++) {
            QuestionDraft q = questions.get(i);
            String correctOptionText = "";
            if (q.getCorrectOptionIndex() >= 0 && q.getCorrectOptionIndex() < q.getOptions().size()) {
                correctOptionText = q.getOptions().get(q.getCorrectOptionIndex());
            }
            questionTableModel.addRow(new Object[]{
                    (i + 1),
                    q.getText(),
                    correctOptionText,
                    q.getTimeLimitSeconds(),
                    q.getPoints()
            });
        }
    }

    private void reloadCatalogue() {
        catalogueListModel.clear();
        List<Quiz> quizzes = repository.list();
        for (Quiz q : quizzes) {
            catalogueListModel.addElement(q);
        }
        logEvent("Catalogue refreshed (" + quizzes.size() + " quizzes available).");
    }

    private void logEvent(String message) {
        String timestamp = LocalTime.now().format(TIME_FMT);
        eventLogArea.append("[" + timestamp + "] " + message + "\n");
        eventLogArea.setCaretPosition(eventLogArea.getDocument().getLength());
    }

    private void cleanupResources() {
        if (gateway != null) {
            try {
                gateway.close();
            } catch (Exception ignored) {
            }
            gateway = null;
        }
        multicastExecutor.execute(this::closeAnnouncementSender);
        multicastExecutor.shutdown();
    }
}
