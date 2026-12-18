package com.rarchives.ripme.ui;

import java.awt.*;
import java.awt.TrayIcon.MessageType;
import java.awt.event.*;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.IllegalFormatException;
import java.util.List;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.event.ListDataEvent;
import javax.swing.event.ListDataListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableCellEditor;
import javax.swing.table.TableRowSorter;
import javax.swing.text.*;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;

import org.json.JSONArray;
import org.json.JSONException;

import com.rarchives.ripme.ripper.AbstractRipper;
import com.rarchives.ripme.uiUtils.ContextActionProtections;
import com.rarchives.ripme.utils.HeapPolicy;
import com.rarchives.ripme.utils.RipUtils;
import com.rarchives.ripme.utils.Utils;

import org.apache.commons.io.IOUtils;

/**
 * Everything UI-related starts and ends here.
 */
public final class MainWindow implements Runnable, RipStatusHandler {

    private static final Logger LOGGER = LogManager.getLogger(MainWindow.class);

    private static final Set<String> MANAGED_CONFIG_KEYS = new HashSet<>(Arrays.asList(
            "threads.size", "download.timeout", "download.retries", "download.retry.sleep", "file.overwrite",
            "auto.update", "play.sound", "download.show_popup", "download.save_order", "log.save",
            "urls_only.save", "album_titles.save", "clipboard.autorip", "descriptions.save", "prefer.mp4",
            "coomer.download.videos", "coomer.enabled",
            "window.position", "remember.url_history", "skip.already_downloaded", "ssl.verify.off", "lang", "log.level",
            "rips.directory",
            "page.timeout", "download.max_size", "maxdownloads", "error.skip404",
            "errors.consecutive_http.failures", "queue.max_per_domain",
            "reddit.rip_by_upvote", "reddit.min_upvotes", "reddit.max_upvotes", "reddit.use_sub_dirs",
            "facebook.photos_doc_id", "facebook.photos_query_name", "facebook.photos_page_size",
            "facebook.max_listing_pages", "facebook.max_photo_pages", "facebook.photo_page_delay_ms",
            "deviantart.firefox.cookies",
            "twitter.auth", "twitter.access_token", "twitter.max_requests", "twitter.rip_retweets",
            "twitter.exclude_replies", "twitter.graphql.user_by_screen_name", "twitter.graphql.user_tweets",
            "twitter.graphql.search_timeline", "tumblr.auth", "gw.api",
            "proxy.http", "proxy.socks", "download.allow_duplicates",
            "bluesky.username", "bluesky.apppassword"));

    /* not static! */
    private boolean isRipping = false; // Flag to indicate if we're ripping something
    private volatile boolean queuePaused = false;
    private final Map<AbstractRipper, ActiveDownloadEntry> activeRippers = new ConcurrentHashMap<>();
    /*
     * Rippers that have reached a terminal state (complete/errored/no-album/stopped/finished).
     * Prevents late or out-of-order status messages (e.g. a DOWNLOAD_COMPLETE that a racing
     * download thread enqueues after RIP_COMPLETE) from resurrecting an already-removed active
     * entry via ensureActiveRipperEntry(). Weak keys let finished rippers be GC'd once no queued
     * StatusEvent still references them, so this never grows unbounded across a session.
     */
    private final Set<AbstractRipper> finishedRippers =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    /**
     * Rippers whose per-domain concurrency slot has already been released.
     * Prevents cancel + executor-finally from releasing the same slot twice.
     */
    private final Set<AbstractRipper> releasedDomainSlots =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    /** Count of in-flight album rips keyed by hostname (lowercased). */
    private final ConcurrentHashMap<String, AtomicInteger> activeDomainCounts = new ConcurrentHashMap<>();
    /** Transient-failure retry count per normalized URL, cleared once the rip completes. */
    private final ConcurrentHashMap<String, Integer> ripRetryAttempts = new ConcurrentHashMap<>();
    /** Rate-limit throttles keyed by domain. In-memory only, so they never outlive the session. */
    private final ConcurrentHashMap<String, DomainThrottle> domainThrottles = new ConcurrentHashMap<>();
    private volatile LongSupplier clock = System::currentTimeMillis;
    /**
     * How long a newly queued URL waits before it may auto-start, so Force and a folder
     * prefix can be set without pausing the queue.
     */
    static final long QUEUE_AUTOSTART_DELAY_MS = 10_000L;
    static final int APPROVED_MARKER_MIN_DOWNLOADS = 10;
    static final String APPROVED_MARKER_FILENAME = ".approved";
    /** Bumped to invalidate a pending auto-start callback. */
    private int queueStartGeneration;
    private static final int QUEUE_COL_URL = 0;
    /** Times this URL was already downloaded (history D#). */
    static final int QUEUE_COL_TIMES = 1;
    /** Total files previously downloaded for this URL (history #). */
    static final int QUEUE_COL_FILES = 2;
    private static final int QUEUE_COL_FORCE = 3;
    private static final int QUEUE_COL_OVERWRITE = 4;
    static final int QUEUE_COL_PREFIX = 5;
    private static final int QUEUE_COL_MAX = 6;
    private static final int QUEUE_COLUMN_COUNT = 7;
    private static final ScheduledExecutorService RETRY_SCHEDULER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "ripme-rip-retry");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService ripExecutor = Executors.newCachedThreadPool();
    /** One idle collection at a time, so a burst of finished rips does not stack full GCs. */
    private final AtomicBoolean idleGcScheduled = new AtomicBoolean(false);
    private QueueRipLauncher ripperLauncher = this::launchRipper;

    @FunctionalInterface
    interface QueueRipLauncher {
        void launch(String url, String domain, boolean forceRip, Integer maxDownloads, String folderPrefix,
                boolean overwriteExisting);
    }

    private static JFrame mainFrame;

    private static JTextField ripTextfield;
    private static JButton ripButton, stopButton, pauseButton;

    private static JLabel statusLabel;
    private static JButton openButton;
    private static JProgressBar statusProgress;

    // Put an empty JPanel on the bottom of the window to keep components
    // anchored to the top when there is no open lower panel
    private static JPanel emptyPanel;

    // Log
    /** On-screen log only. Older lines are dropped so a long rip cannot retain every one. */
    private static final int MAX_LOG_LINES = 5000;
    private static JButton optionLog;
    private static JPanel logPanel;
    private static JTextPane logText;

    // History
    private static JButton optionHistory;
    private static final History HISTORY = new History();
    private static JPanel historyPanel;
    private static JTable historyTable;
    private static AbstractTableModel historyTableModel;
    private static TableRowSorter<AbstractTableModel> historyTableSorter;
    private static JButton historyButtonRemove, historyButtonClear, historyButtonRerip;
    private static JTextField historySearchField;

    // Queue
    public static JButton optionQueue;
    private static JPanel queuePanel;
    private static DefaultListModel<Object> queueListModel;
    private static JTable queueTable;
    private static AbstractTableModel queueTableModel;
    private static QueueMenuMouseListener queueMenuMouseListener;
    private static JButton queueButtonTop, queueButtonUp, queueButtonDown, queuePauseButton;

    // Active downloads
    private static JButton optionActive;
    private static JPanel activePanel;
    private static JPanel activeListPanel;
    private static JButton activePauseAllButton;
    private static JButton activeResumeAllButton;
    private static JButton activeQueuePauseButton;
    private static final String PAUSED_DOWNLOADS_FILENAME = "paused_downloads.json";
    private final List<String> pausedDownloadUrls = Collections.synchronizedList(new ArrayList<>());

    // Configuration
    private static JButton optionConfiguration;
    private static JPanel configurationPanel;
    private static JPanel configMainPanel;
    private static JPanel configOtherPanel;
    private static JTabbedPane configTabbedPane;
    private static JButton configUpdateButton;
    private static JLabel configUpdateLabel;
    private static JTextField configTimeoutText;
    private static JTextField configThreadsText;
    private static JLabel configSaveDirLabel;
    private static JButton configSaveDirButton;
    private static JTextField configRetriesText;

    /* not static */
    private JTextField configRetrySleepText;

    private static JCheckBox configAutoupdateCheckbox;
    private static JComboBox<String> configLogLevelCombobox;
    private static JCheckBox configURLHistoryCheckbox;
    private static JCheckBox configSSLVerifyOff;
    private static JCheckBox configPlaySound;
    private static JCheckBox configSaveOrderCheckbox;
    private static JCheckBox configShowPopup;
    private static JCheckBox configSaveLogs;
    private static JCheckBox configSaveURLsOnly;
    private static JCheckBox configSaveAlbumTitles;
    private static JCheckBox configClipboardAutorip;
    private static JCheckBox configSaveDescriptions;
    private static JCheckBox configPreferMp4;
    private static JCheckBox configWindowPosition;
    private static JComboBox<String> configSelectLangComboBox;
    private static JLabel configThreadsLabel;
    private static JLabel configTimeoutLabel;
    private static JLabel configRetriesLabel;
    private static JLabel configRetrySleepLabel;
    // This doesn't really belong here but I have no idea where else to put it
    private static JButton configUrlFileChooserButton;
    private static JTextField configMaxPerDomainText;

    private static TrayIcon trayIcon;
    private static MenuItem trayMenuMain;
    private static CheckboxMenuItem trayMenuAutorip;

    private static Image mainIcon;

    private static AbstractRipper ripper;

    private void updateQueue(DefaultListModel<Object> model) {
        if (model == null)
            model = queueListModel;

        if (model.size() > 0) {
            List<Object> serialized = new ArrayList<>();
            for (int i = 0; i < model.size(); i++) {
                QueueEntry entry = QueueEntry.from(model.get(i));
                if (entry != null) {
                    serialized.add(entry.toConfigString());
                }
            }
            Utils.setConfigList("queue", serialized);
            // Headless tests share this process with a real config file. Don't write it.
            if (mainFrame != null) {
                Utils.saveConfig();
            }
        }

        MainWindow.optionQueue.setText(String.format("%s%s", Utils.getLocalizedString("queue"),
                model.size() == 0 ? "" : "(" + model.size() + ")"));
        if (queueTableModel != null) {
            queueTableModel.fireTableDataChanged();
        }
    }

    private void updateQueue() {
        updateQueue(null);
    }

    private void updateQueuePauseButtonLabel() {
        String label = Utils.getLocalizedString(queuePaused ? "queue.resume" : "queue.pause");
        if (queuePauseButton != null) {
            queuePauseButton.setText(label);
        }
        if (activeQueuePauseButton != null) {
            activeQueuePauseButton.setText(label);
        }
    }

    synchronized void setQueuePaused(boolean paused) {
        queuePaused = paused;
        updateQueuePauseButtonLabel();
        if (!queuePaused) {
            ripNextAlbum();
        }
    }

    private static void applyHistoryFilter() {
        if (historyTableSorter == null || historySearchField == null) {
            return;
        }
        String query = historySearchField.getText();
        if (query == null || query.trim().isEmpty()) {
            historyTableSorter.setRowFilter(null);
            return;
        }
        historyTableSorter.setRowFilter(RowFilter.regexFilter("(?i)" + wildcardToRegex(query.trim())));
    }

    private static String wildcardToRegex(String wildcard) {
        StringBuilder regex = new StringBuilder();
        for (char c : wildcard.toCharArray()) {
            switch (c) {
            case '*':
                regex.append(".*");
                break;
            case '?':
                regex.append('.');
                break;
            case '\\':
            case '.':
            case '^':
            case '$':
            case '|':
            case '(':
            case ')':
            case '[':
            case ']':
            case '{':
            case '}':
            case '+':
                regex.append('\\').append(c);
                break;
            default:
                regex.append(c);
                break;
            }
        }
        return regex.toString();
    }

    private void refreshActivePanel() {
        SwingUtilities.invokeLater(() -> {
            activeListPanel.removeAll();

            activePauseAllButton.setEnabled(!activeRippers.isEmpty());
            activeResumeAllButton.setEnabled(activeRippers.keySet().stream().anyMatch(AbstractRipper::isPaused));

            if (activeRippers.isEmpty() && pausedDownloadUrls.isEmpty()) {
                JLabel emptyLabel = new JLabel(Utils.getLocalizedString("active.none"));
                emptyLabel.setBorder(new EmptyBorder(5, 5, 5, 5));
                activeListPanel.add(emptyLabel);
            } else {
                activeRippers.forEach((ripperEntry, entry) -> {
                    JPanel rowPanel = new JPanel(new GridBagLayout());
                    rowPanel.setBorder(new CompoundBorder(
                            new MatteBorder(0, 0, 1, 0, new Color(220, 220, 220)),
                            new EmptyBorder(4, 6, 4, 6)));
                    rowPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
                    GridBagConstraints rowGbc = new GridBagConstraints();
                    rowGbc.gridy = 0;
                    rowGbc.insets = new Insets(0, 0, 0, 5);
                    rowGbc.fill = GridBagConstraints.HORIZONTAL;
                    rowGbc.weightx = 1;
                    String urlText = ripperEntry.getURL().toString();
                    JLabel urlLabel = new JLabel(htmlWithWrap(urlText, 280));
                    urlLabel.setToolTipText(urlText);
                    rowPanel.add(urlLabel, rowGbc);

                    rowGbc.gridx = 1;
                    rowGbc.weightx = 0;
                    JLabel domainLabel = new JLabel(
                            String.format("%s: %s", Utils.getLocalizedString("active.domain"), entry.domain));
                    rowPanel.add(domainLabel, rowGbc);

                    rowGbc.gridx = 2;
                    JLabel filesLabel = new JLabel(
                            String.format("%s: %d", Utils.getLocalizedString("active.files_downloaded"), entry.filesDownloaded));
                    rowPanel.add(filesLabel, rowGbc);

                    rowGbc.gridx = 3;
                    boolean circuitBroken = ripperEntry.isCircuitBroken();
                    String pauseResumeLabel = circuitBroken
                            ? Utils.getLocalizedString("active.restart")
                            : (ripperEntry.isPaused()
                                    ? Utils.getLocalizedString("active.resume")
                                    : Utils.getLocalizedString("active.pause"));
                    JButton pauseResumeButton = new JButton(pauseResumeLabel);
                    pauseResumeButton.addActionListener(e -> {
                        if (ripperEntry.isPaused() || ripperEntry.isCircuitBroken()) {
                            ripperEntry.resume();
                        } else {
                            ripperEntry.pause();
                        }
                        refreshActivePanel();
                    });
                    rowPanel.add(pauseResumeButton, rowGbc);

                    rowGbc.gridx = 4;
                    JButton cancelButton = new JButton(Utils.getLocalizedString("cancel"));
                    cancelButton.addActionListener(e -> cancelRipper(ripperEntry));
                    rowPanel.add(cancelButton, rowGbc);

                    if (entry.currentItem != null && !entry.currentItem.isEmpty()) {
                        rowGbc.gridx = 0;
                        rowGbc.gridy = 1;
                        rowGbc.gridwidth = 5;
                        rowGbc.insets = new Insets(4, 0, 0, 0);
                        JLabel currentItemLabel = new JLabel(htmlWithWrap(
                                String.format("%s %s", Utils.getLocalizedString("active.current_file"),
                                        entry.currentItem), 600));
                        currentItemLabel
                                .setFont(currentItemLabel.getFont().deriveFont(Font.ITALIC,
                                        currentItemLabel.getFont().getSize2D() - 1f));
                        rowPanel.add(currentItemLabel, rowGbc);
                    }

                    if (circuitBroken) {
                        rowGbc.gridx = 0;
                        rowGbc.gridy = entry.currentItem != null && !entry.currentItem.isEmpty() ? 2 : 1;
                        rowGbc.gridwidth = 5;
                        rowGbc.insets = new Insets(4, 0, 0, 0);
                        JLabel circuitLabel = new JLabel(Utils.getLocalizedString("active.circuit_break"));
                        circuitLabel.setForeground(Color.RED);
                        circuitLabel.setFont(circuitLabel.getFont().deriveFont(Font.ITALIC,
                                circuitLabel.getFont().getSize2D() - 1f));
                        rowPanel.add(circuitLabel, rowGbc);
                    }

                    activeListPanel.add(rowPanel);
                });

                // Paused downloads from previous session
                List<String> urlsCopy;
                synchronized (pausedDownloadUrls) {
                    urlsCopy = new ArrayList<>(pausedDownloadUrls);
                }
                for (String pausedUrl : urlsCopy) {
                    JPanel pausedRow = new JPanel(new FlowLayout(FlowLayout.LEFT));
                    JLabel pausedUrlLabel = new JLabel(htmlWithWrap(pausedUrl, 280));
                    pausedUrlLabel.setToolTipText(pausedUrl);
                    pausedRow.add(pausedUrlLabel);
                    JButton resumeButton = new JButton(Utils.getLocalizedString("active.resume"));
                    resumeButton.addActionListener(e -> {
                        removePausedUrl(pausedUrl);
                        String domain = getDomainFromUrl(pausedUrl);
                        if (domain == null) {
                            refreshActivePanel();
                            return;
                        }
                        if (getActiveDomainCount(domain) >= getMaxRipsForDomain(domain)) {
                            // At capacity for this domain — put it back on the queue instead.
                            addUrlToQueue(pausedUrl, false, null, null, false, false);
                            statusWithColor("Domain at concurrent limit; queued " + pausedUrl, Color.ORANGE);
                        } else {
                            acquireDomain(domain);
                            ripperLauncher.launch(pausedUrl, domain, false, null, "", false);
                        }
                        refreshActivePanel();
                    });
                    pausedRow.add(resumeButton);
                    JLabel pausedHint = new JLabel(" (" + Utils.getLocalizedString("active.paused_from_previous") + ")");
                    pausedHint.setFont(pausedHint.getFont().deriveFont(Font.ITALIC, pausedHint.getFont().getSize2D() - 1f));
                    pausedRow.add(pausedHint);
                    activeListPanel.add(pausedRow);
                }
            }
            activeListPanel.revalidate();
            activeListPanel.repaint();
            pack();
        });
    }

    private void cancelRipper(AbstractRipper ripper) {
        ActiveDownloadEntry entry = activeRippers.get(ripper);
        if (entry != null) {
            removePausedUrl(ripper.getURL().toExternalForm());
            ripper.stop();
            onRipperFinished(entry.domain, ripper);
        }
        refreshActivePanel();
    }

    private void pauseAll() {
        activeRippers.keySet().forEach(AbstractRipper::pause);
        refreshActivePanel();
    }

    private void resumeAll() {
        activeRippers.keySet().forEach(AbstractRipper::resume);
        refreshActivePanel();
    }

    private static String htmlEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String htmlWithWrap(String text, int widthPx) {
        return "<html><body style='width: " + widthPx + "px;'>"
                + addSoftWrapPoints(htmlEscape(text))
                + "</body></html>";
    }

    private static String addSoftWrapPoints(String text) {
        final int maxUnbrokenRun = 20;
        StringBuilder wrapped = new StringBuilder(text.length() + (text.length() / 3));
        int unbrokenRunLength = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            wrapped.append(c);
            unbrokenRunLength++;
            if (isNaturalWrapPoint(c)) {
                wrapped.append("<wbr>");
                unbrokenRunLength = 0;
            } else if (unbrokenRunLength >= maxUnbrokenRun) {
                wrapped.append("<wbr>");
                unbrokenRunLength = 0;
            }
        }
        return wrapped.toString();
    }

    private static boolean isNaturalWrapPoint(char c) {
        return c == '/' || c == '?' || c == '&' || c == '=' || c == '#' || c == '-' || c == '_' || c == '.'
                || c == ':' || c == '%' || c == '+' || c == '~';
    }

    private void addPausedUrl(String url) {
        if (url == null || url.isEmpty()) {
            return;
        }
        synchronized (pausedDownloadUrls) {
            if (!pausedDownloadUrls.contains(url)) {
                pausedDownloadUrls.add(url);
            }
        }
    }

    private void removePausedUrl(String url) {
        if (url == null) {
            return;
        }
        synchronized (pausedDownloadUrls) {
            pausedDownloadUrls.remove(url);
        }
        savePausedDownloads();
    }

    private void loadPausedDownloads() {
        Path path = Paths.get(Utils.getConfigDir(), PAUSED_DOWNLOADS_FILENAME);
        if (!Files.exists(path)) {
            return;
        }
        try {
            String json = IOUtils.toString(new FileInputStream(path.toFile()), "UTF-8");
            JSONArray arr = new JSONArray(json);
            synchronized (pausedDownloadUrls) {
                pausedDownloadUrls.clear();
                for (int i = 0; i < arr.length(); i++) {
                    pausedDownloadUrls.add(arr.getString(i));
                }
            }
        } catch (IOException | JSONException e) {
            LOGGER.warn("Could not load paused downloads from {}", path, e);
        }
    }

    private void savePausedDownloads() {
        Path path = Paths.get(Utils.getConfigDir(), PAUSED_DOWNLOADS_FILENAME);
        try {
            JSONArray arr = new JSONArray();
            synchronized (pausedDownloadUrls) {
                pausedDownloadUrls.forEach(arr::put);
            }
            try (FileOutputStream fos = new FileOutputStream(path.toFile())) {
                IOUtils.write(arr.toString(2), fos, "UTF-8");
            }
        } catch (IOException e) {
            LOGGER.warn("Could not save paused downloads to {}", path, e);
        }
    }

    private void setActiveRipperCurrentItem(AbstractRipper ripper, Object item) {
        if (ripper == null || item == null) {
            return;
        }
        ActiveDownloadEntry entry = activeRippers.get(ripper);
        if (entry != null) {
            entry.currentItem = item.toString();
            refreshActivePanel();
        }
    }

    private void ensureActiveRipperEntry(AbstractRipper ripper) {
        if (ripper == null || activeRippers.containsKey(ripper) || finishedRippers.contains(ripper)) {
            // Never re-create an entry for a ripper that has already finished; doing so would
            // leave a completed rip stuck in the active-downloads list forever.
            return;
        }
        String domain = "unknown";
        try {
            URL ripperUrl = ripper.getURL();
            if (ripperUrl != null) {
                // Must match the bucket ripNextAlbum() acquired, or cancelRipper() would release
                // a slot that was never taken and leave the real one held forever.
                String normalized = normalizeDomain(ripperUrl.getHost());
                if (normalized != null) {
                    domain = normalized;
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Unable to determine domain for active ripper", e);
        }
        ActiveDownloadEntry entry = new ActiveDownloadEntry(domain);
        entry.filesDownloaded = ripper.getDownloadedCount();
        activeRippers.put(ripper, entry);
        refreshActivePanel();
    }

    private void removeActiveRipperEntry(AbstractRipper ripper) {
        if (ripper == null) {
            return;
        }
        // Mark finished first so any status message still queued behind this terminal event
        // cannot resurrect the entry via ensureActiveRipperEntry().
        finishedRippers.add(ripper);
        if (activeRippers.remove(ripper) != null) {
            refreshActivePanel();
        }
    }

    private static void addCheckboxListener(JCheckBox checkBox, String configString) {
        checkBox.addActionListener(arg0 -> {
            Utils.setConfigBoolean(configString, checkBox.isSelected());
            Utils.configureLogger();
        });
    }

    private static JCheckBox addNewCheckbox(String text, String configString, Boolean configBool) {
        JCheckBox checkbox = new JCheckBox(text, Utils.getConfigBoolean(configString, configBool));
        checkbox.setHorizontalAlignment(JCheckBox.RIGHT);
        checkbox.setHorizontalTextPosition(JCheckBox.LEFT);
        return checkbox;
    }

    public static void addUrlToQueue(String url) {
        addUrlToQueue(url, false, null, null, false, true);
    }

    public static void addUrlToQueue(String url, boolean forceRip) {
        addUrlToQueue(url, forceRip, null, null, false, true);
    }

    public static void addUrlToQueue(String url, boolean forceRip, Integer maxDownloads) {
        addUrlToQueue(url, forceRip, maxDownloads, null, false, true);
    }

    /**
     * @param delayStart when true, the new item waits {@link #QUEUE_AUTOSTART_DELAY_MS} before it can auto-start
     */
    static void addUrlToQueue(String url, boolean forceRip, Integer maxDownloads, String folderPrefix,
            boolean delayStart) {
        addUrlToQueue(url, forceRip, maxDownloads, folderPrefix, false, delayStart);
    }

    /**
     * @param overwriteExisting when true, this item re-downloads files already in URL history
     * @param delayStart when true, the new item waits {@link #QUEUE_AUTOSTART_DELAY_MS} before it can auto-start
     */
    static void addUrlToQueue(String url, boolean forceRip, Integer maxDownloads, String folderPrefix,
            boolean overwriteExisting, boolean delayStart) {
        String normalized = normalizeQueueUrl(url);
        if (normalized == null || normalized.isEmpty()) {
            return;
        }
        Integer effectiveMax = maxDownloads != null ? maxDownloads : Utils.getConfigInteger("maxdownloads", 250);
        String prefix = Utils.normalizeFolderPrefix(folderPrefix);
        long startAfter = delayStart ? System.currentTimeMillis() + QUEUE_AUTOSTART_DELAY_MS : 0L;
        for (int i = 0; i < queueListModel.size(); i++) {
            QueueEntry existing = QueueEntry.from(queueListModel.get(i));
            if (existing != null && normalized.equals(existing.getUrl())) {
                boolean changed = false;
                if (forceRip && !existing.isForceRip()) {
                    existing.setForceRip(true);
                    changed = true;
                }
                if (overwriteExisting && !existing.isOverwriteExisting()) {
                    existing.setOverwriteExisting(true);
                    changed = true;
                }
                if (!prefix.isEmpty() && !prefix.equals(existing.getFolderPrefix())) {
                    existing.setFolderPrefix(prefix);
                    changed = true;
                }
                if (maxDownloads != null && !Objects.equals(maxDownloads, existing.getMaxDownloads())) {
                    existing.setMaxDownloads(maxDownloads);
                    changed = true;
                }
                if (delayStart && startAfter > existing.getStartAfterMillis()) {
                    existing.setStartAfterMillis(startAfter);
                    changed = true;
                }
                if (changed) {
                    queueListModel.set(i, existing);
                }
                return;
            }
        }
        queueListModel.addElement(
                new QueueEntry(normalized, forceRip, effectiveMax, prefix, startAfter, overwriteExisting));
    }

    /**
     * Queues every checked history row with Force enabled and the auto-start grace period.
     *
     * @return how many checked rows were seen
     */
    static int enqueueCheckedHistory(List<HistoryEntry> entries) {
        int added = 0;
        if (entries == null) {
            return 0;
        }
        for (HistoryEntry entry : entries) {
            if (entry != null && entry.selected) {
                String normalized = normalizeQueueUrl(entry.url);
                if (normalized == null || normalized.isEmpty()) {
                    continue;
                }
                addUrlToQueue(entry.url, true);
                entry.selected = false;
                added++;
            }
        }
        return added;
    }

    public static String normalizeQueueUrl(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        String trimmed = rawUrl.trim().replace("&amp;", "&");
        if (trimmed.isEmpty()) {
            return trimmed;
        }
        try {
            String candidate = trimmed.startsWith("http://") || trimmed.startsWith("https://")
                    ? trimmed
                    : "http://" + trimmed;
            URL parsed = new URI(candidate).toURL();
            String host = parsed.getHost().toLowerCase(Locale.ROOT);
            if (host.equals("instagram.com") || host.equals("www.instagram.com")) {
                String path = parsed.getPath();
                while (path.endsWith("/") && path.length() > 1) {
                    path = path.substring(0, path.length() - 1);
                }
                URL sanitized = new URI(parsed.getProtocol(), parsed.getUserInfo(), parsed.getHost(), parsed.getPort(),
                        path, null, null).toURL();
                return sanitized.toExternalForm();
            }
            String strippedQuery = stripTrackingQueryParameters(parsed.getQuery());
            if ((strippedQuery == null && parsed.getQuery() == null) || parsed.getQuery().equals(strippedQuery)) {
                return trimmed;
            }
            URL sanitized = new URI(parsed.getProtocol(), parsed.getUserInfo(), parsed.getHost(), parsed.getPort(),
                    parsed.getPath(), strippedQuery, null).toURL();
            return sanitized.toExternalForm();
        } catch (URISyntaxException | MalformedURLException ignored) {
            // Fall back to original input for any unparsable values.
        }
        return trimmed;
    }

    private static String stripTrackingQueryParameters(String query) {
        if (query == null || query.isEmpty()) {
            return null;
        }

        Set<String> trackingKeys = new HashSet<>(Arrays.asList(
                "fbclid", "gclid", "dclid", "yclid", "mc_cid", "mc_eid", "igshid", "ref", "ref_src"));
        StringBuilder out = new StringBuilder();
        for (String pair : query.split("&")) {
            if (pair == null || pair.isEmpty()) {
                continue;
            }
            int equalsIdx = pair.indexOf('=');
            String key = equalsIdx >= 0 ? pair.substring(0, equalsIdx) : pair;
            if (key.startsWith("amp;")) {
                key = key.substring(4);
            }
            String loweredKey = key.toLowerCase(Locale.ROOT);
            String decodedKey = URLDecoder.decode(loweredKey, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (decodedKey.startsWith("utm_") || trackingKeys.contains(decodedKey)) {
                continue;
            }
            if (out.length() > 0) {
                out.append("&");
            }
            out.append(pair);
        }
        return out.length() == 0 ? null : out.toString();
    }

    private void normalizeAndDeduplicateQueue() {
        LinkedHashMap<String, QueueEntry> normalized = new LinkedHashMap<>();
        for (int i = 0; i < queueListModel.size(); i++) {
            QueueEntry entry = QueueEntry.from(queueListModel.get(i));
            if (entry == null) {
                continue;
            }
            String normalizedUrl = normalizeQueueUrl(entry.getUrl());
            if (normalizedUrl == null || normalizedUrl.isEmpty()) {
                continue;
            }
            QueueEntry existing = normalized.get(normalizedUrl);
            if (existing == null) {
                normalized.put(normalizedUrl, new QueueEntry(normalizedUrl, entry.isForceRip(), entry.getMaxDownloads(),
                        entry.getFolderPrefix(), entry.getStartAfterMillis(), entry.isOverwriteExisting()));
            } else {
                if (entry.isForceRip()) {
                    existing.setForceRip(true);
                }
                if (entry.isOverwriteExisting()) {
                    existing.setOverwriteExisting(true);
                }
                if (existing.getFolderPrefix().isEmpty() && !entry.getFolderPrefix().isEmpty()) {
                    existing.setFolderPrefix(entry.getFolderPrefix());
                }
                if (existing.getMaxDownloads() == null && entry.getMaxDownloads() != null) {
                    existing.setMaxDownloads(entry.getMaxDownloads());
                }
                if (entry.getStartAfterMillis() > existing.getStartAfterMillis()) {
                    existing.setStartAfterMillis(entry.getStartAfterMillis());
                }
            }
        }
        queueListModel.clear();
        for (QueueEntry value : normalized.values()) {
            queueListModel.addElement(value);
        }
    }

    public MainWindow() throws IOException {
        this(false);
    }

    MainWindow(boolean headless) throws IOException {
        if (headless) {
            initializeHeadlessComponents();
            return;
        }

        mainFrame = new JFrame("RipMe v" + UpdateUtils.getThisJarVersion());
        mainFrame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        mainFrame.setLayout(new GridBagLayout());

        createUI(mainFrame.getContentPane());
        mainFrame.setMinimumSize(new Dimension(350, 120));
        mainFrame.pack();

        loadHistory();
        loadPausedDownloads();
        setupHandlers();
        refreshActivePanel();

        // Queue is restored during createUI before the ListDataListener exists, so kick
        // processing once handlers are ready.
        if (!queueListModel.isEmpty()) {
            ripNextAlbum();
        }

        Thread shutdownThread = new Thread(this::shutdownCleanup);
        Runtime.getRuntime().addShutdownHook(shutdownThread);

        if (Utils.getConfigBoolean("auto.update", true)) {
            upgradeProgram();
        }

        boolean autoripEnabled = Utils.getConfigBoolean("clipboard.autorip", false);
        ClipboardUtils.setClipboardAutoRip(autoripEnabled);
        trayMenuAutorip.setState(autoripEnabled);
    }

    private void initializeHeadlessComponents() {
        queueListModel = new DefaultListModel<>();
        queueTableModel = createQueueTableModel();
        queueTable = new JTable(queueTableModel);
        optionQueue = new JButton(Utils.getLocalizedString("queue"));
        queuePauseButton = new JButton();
        updateQueuePauseButtonLabel();
        stopButton = new JButton();
        pauseButton = new JButton();
        statusProgress = new JProgressBar();
    }

    private AbstractTableModel createQueueTableModel() {
        return new AbstractTableModel() {
            private static final long serialVersionUID = 1L;

            @Override
            public int getRowCount() {
                return queueListModel == null ? 0 : queueListModel.size();
            }

            @Override
            public int getColumnCount() {
                return QUEUE_COLUMN_COUNT;
            }

            @Override
            public String getColumnName(int col) {
                switch (col) {
                case QUEUE_COL_URL:
                    return "URL";
                case QUEUE_COL_TIMES:
                    return Utils.getLocalizedString("queue.times");
                case QUEUE_COL_FILES:
                    return Utils.getLocalizedString("queue.files");
                case QUEUE_COL_FORCE:
                    return Utils.getLocalizedString("queue.force");
                case QUEUE_COL_OVERWRITE:
                    return Utils.getLocalizedString("queue.overwrite");
                case QUEUE_COL_PREFIX:
                    return Utils.getLocalizedString("queue.prefix");
                case QUEUE_COL_MAX:
                    return Utils.getLocalizedString("queue.max");
                default:
                    return "";
                }
            }

            @Override
            public Class<?> getColumnClass(int col) {
                if (col == QUEUE_COL_FORCE || col == QUEUE_COL_OVERWRITE) {
                    return Boolean.class;
                }
                if (col == QUEUE_COL_TIMES || col == QUEUE_COL_FILES || col == QUEUE_COL_MAX) {
                    return Integer.class;
                }
                return String.class;
            }

            @Override
            public boolean isCellEditable(int row, int col) {
                return col == QUEUE_COL_FORCE || col == QUEUE_COL_OVERWRITE || col == QUEUE_COL_PREFIX
                        || col == QUEUE_COL_MAX;
            }

            @Override
            public Object getValueAt(int row, int col) {
                QueueEntry entry = QueueEntry.from(queueListModel.get(row));
                HistoryEntry prior = entry == null ? null : priorDownload(entry.getUrl());
                if (col == QUEUE_COL_TIMES) {
                    return prior == null ? 0 : prior.timesDownloaded;
                }
                if (col == QUEUE_COL_FILES) {
                    return prior == null ? 0 : prior.count;
                }
                if (entry == null) {
                    if (col == QUEUE_COL_URL || col == QUEUE_COL_PREFIX) {
                        return "";
                    }
                    if (col == QUEUE_COL_FORCE || col == QUEUE_COL_OVERWRITE) {
                        return Boolean.FALSE;
                    }
                    return Utils.getConfigInteger("maxdownloads", 250);
                }
                if (col == QUEUE_COL_URL) {
                    return entry.getUrl();
                }
                if (col == QUEUE_COL_FORCE) {
                    return entry.isForceRip();
                }
                if (col == QUEUE_COL_OVERWRITE) {
                    return entry.isOverwriteExisting();
                }
                if (col == QUEUE_COL_PREFIX) {
                    return entry.getFolderPrefix();
                }
                return entry.getEffectiveMaxDownloads();
            }

            @Override
            public void setValueAt(Object value, int row, int col) {
                if (row < 0 || row >= queueListModel.size() || !isCellEditable(row, col)) {
                    return;
                }
                QueueEntry entry = QueueEntry.from(queueListModel.get(row));
                if (entry == null) {
                    return;
                }
                if (col == QUEUE_COL_FORCE) {
                    entry.setForceRip(Boolean.TRUE.equals(value));
                } else if (col == QUEUE_COL_OVERWRITE) {
                    entry.setOverwriteExisting(Boolean.TRUE.equals(value));
                } else if (col == QUEUE_COL_PREFIX) {
                    entry.setFolderPrefix(value == null ? "" : value.toString());
                } else if (col == QUEUE_COL_MAX) {
                    Integer parsed = parseMaxDownloads(value);
                    if (parsed == null) {
                        return;
                    }
                    entry.setMaxDownloads(parsed);
                } else {
                    return;
                }
                queueListModel.set(row, entry);
                fireTableCellUpdated(row, col);
                updateQueue();
            }
        };
    }

    static JTextField createFolderPrefixEditor() {
        JTextField field = new JTextField();
        field.setHorizontalAlignment(JTextField.CENTER);
        ((AbstractDocument) field.getDocument()).setDocumentFilter(new DocumentFilter() {
            @Override
            public void insertString(DocumentFilter.FilterBypass fb, int offset, String string, AttributeSet attr)
                    throws BadLocationException {
                replace(fb, offset, 0, string, attr);
            }

            @Override
            public void remove(DocumentFilter.FilterBypass fb, int offset, int length) throws BadLocationException {
                replace(fb, offset, length, "", null);
            }

            @Override
            public void replace(DocumentFilter.FilterBypass fb, int offset, int length, String text, AttributeSet attrs)
                    throws BadLocationException {
                Document doc = fb.getDocument();
                StringBuilder next = new StringBuilder(doc.getText(0, doc.getLength()));
                int start = Math.min(Math.max(0, offset), next.length());
                int end = Math.min(next.length(), start + Math.max(0, length));
                next.replace(start, end, text == null ? "" : text);
                String normalized = Utils.normalizeFolderPrefix(next.toString());
                super.replace(fb, 0, doc.getLength(), normalized, attrs);
            }
        });
        // The rip can start while this cell is still being edited. Keep the queue entry
        // in step with the field, including when the letter is deleted.
        field.getDocument().addDocumentListener(new DocumentListener() {
            private void changed() {
                if (queueTable == null || !queueTable.isEditing()) {
                    return;
                }
                if (queueTable.convertColumnIndexToModel(queueTable.getEditingColumn()) != QUEUE_COL_PREFIX) {
                    return;
                }
                int viewRow = queueTable.getEditingRow();
                if (viewRow < 0) {
                    return;
                }
                applyQueuedFolderPrefix(queueTable.convertRowIndexToModel(viewRow), field.getText());
            }

            @Override
            public void insertUpdate(DocumentEvent e) {
                changed();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                changed();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                changed();
            }
        });
        return field;
    }

    /**
     * Writes the prefix currently shown in the editor onto the queued item.
     * An empty value clears a prefix that was set earlier.
     */
    static void applyQueuedFolderPrefix(int row, String raw) {
        if (queueListModel == null || row < 0 || row >= queueListModel.size()) {
            return;
        }
        QueueEntry entry = QueueEntry.from(queueListModel.get(row));
        if (entry == null) {
            return;
        }
        String prefix = Utils.normalizeFolderPrefix(raw);
        if (prefix.equals(entry.getFolderPrefix())) {
            return;
        }
        entry.setFolderPrefix(prefix);
        queueListModel.set(row, entry);
    }

    /**
     * Saves an in-progress queue edit before a rip reads the row. Otherwise a cleared
     * prefix still looks empty on screen but the folder is created with the old letter.
     */
    private void commitQueueEdits() {
        if (!SwingUtilities.isEventDispatchThread() || queueTable == null || !queueTable.isEditing()) {
            return;
        }
        TableCellEditor editor = queueTable.getCellEditor();
        if (editor != null) {
            editor.stopCellEditing();
        }
    }

    /**
     * History row for a queued URL. Uses the same normalization as skip-already-downloaded,
     * so the counts match the album the queue will actually rip.
     */
    private static HistoryEntry priorDownload(String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        String normalized = normalizeQueueUrl(url);
        if (normalized == null || normalized.isEmpty()) {
            return null;
        }
        return HISTORY.findByUrl(normalized);
    }

    /**
     * Repaints the queue's download-count columns. A full table refresh would cancel
     * an in-progress prefix or max edit, and these cells are read from history on paint.
     */
    private static void refreshQueueHistoryColumns() {
        if (queueTable != null) {
            queueTable.repaint();
        }
    }

    private static Integer parseMaxDownloads(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void upgradeProgram() {
        if (!configurationPanel.isVisible()) {
            optionConfiguration.doClick();
        }
        Runnable r = () -> UpdateUtils.updateProgramGUI(configUpdateLabel);
        new Thread(r).start();
    }

    public void run() {
        restoreWindowPosition(mainFrame);
        mainFrame.setVisible(true);
    }

    private void shutdownCleanup() {
        Utils.setConfigInteger("threads.size", Integer.parseInt(configThreadsText.getText()));
        Utils.setConfigInteger("download.retries", Integer.parseInt(configRetriesText.getText()));
        Utils.setConfigInteger("download.timeout", Integer.parseInt(configTimeoutText.getText()));
        Utils.setConfigBoolean("clipboard.autorip", ClipboardUtils.getClipboardAutoRip());
        Utils.setConfigBoolean("auto.update", configAutoupdateCheckbox.isSelected());
        Utils.setConfigString("log.level", configLogLevelCombobox.getSelectedItem().toString());
        Utils.setConfigBoolean("play.sound", configPlaySound.isSelected());
        Utils.setConfigBoolean("download.save_order", configSaveOrderCheckbox.isSelected());
        Utils.setConfigBoolean("download.show_popup", configShowPopup.isSelected());
        Utils.setConfigBoolean("log.save", configSaveLogs.isSelected());
        Utils.setConfigBoolean("urls_only.save", configSaveURLsOnly.isSelected());
        Utils.setConfigBoolean("album_titles.save", configSaveAlbumTitles.isSelected());
        Utils.setConfigBoolean("clipboard.autorip", configClipboardAutorip.isSelected());
        Utils.setConfigBoolean("descriptions.save", configSaveDescriptions.isSelected());
        Utils.setConfigBoolean("prefer.mp4", configPreferMp4.isSelected());
        Utils.setConfigBoolean("remember.url_history", configURLHistoryCheckbox.isSelected());
        Utils.setConfigBoolean("ssl.verify.off", configSSLVerifyOff.isSelected());
        Utils.setConfigString("lang", configSelectLangComboBox.getSelectedItem().toString());
        if (configMaxPerDomainText != null) {
            try {
                int maxPerDomain = Integer.parseInt(configMaxPerDomainText.getText().trim());
                if (maxPerDomain > 0) {
                    Utils.setConfigInteger("queue.max_per_domain", maxPerDomain);
                }
            } catch (NumberFormatException ignored) {
                // Keep the last valid value already stored in config.
            }
        }
        saveWindowPosition(mainFrame);
        // Persist any currently paused rippers so user can resume after re-launch
        activeRippers.keySet().stream().filter(AbstractRipper::isPaused).forEach(r -> addPausedUrl(r.getURL().toExternalForm()));
        savePausedDownloads();
        saveHistory();
        Utils.saveConfig();
    }

    private void status(String text) {
        statusWithColor(text, Color.BLACK);
    }

    private void error(String text) {
        statusWithColor(text, Color.RED);
    }

    private void statusWithColor(String text, Color color) {
        statusLabel.setForeground(color);
        statusLabel.setText(text);
    }

    private void pack() {
        SwingUtilities.invokeLater(() -> {
            mainFrame.revalidate();
            mainFrame.repaint();
        });
    }

    private void createUI(Container pane) {
        // If creating the tray icon fails, ignore it.
        try {
            setupTrayIcon();
        } catch (Exception e) {
            LOGGER.warn(e.getMessage());
        }

        EmptyBorder emptyBorder = new EmptyBorder(5, 5, 5, 5);
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1;
        gbc.ipadx = 2;
        gbc.gridx = 0;
        gbc.weighty = 0;
        gbc.ipady = 2;
        gbc.gridy = 0;
        gbc.anchor = GridBagConstraints.PAGE_START;

        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (ClassNotFoundException | InstantiationException | UnsupportedLookAndFeelException
                | IllegalAccessException e) {
            LOGGER.error("[!] Exception setting system theme:", e);
        }

        ripTextfield = new JTextField("", 20);
        ripTextfield.addMouseListener(new ContextMenuMouseListener(ripTextfield));

        // Add keyboard protection of Ctrl+V for pasting.
        ripTextfield.addKeyListener(new KeyAdapter() {
            @Override
            public void keyTyped(KeyEvent e) {
                if (e.getKeyChar() == 22) { // ASCII code for Ctrl+V
                    ContextActionProtections.pasteFromClipboard(ripTextfield);
                }
            }
        });

        /*
        Alternatively, just set this, and use
        ((AbstractDocument) ripTextfield.getDocument()).setDocumentFilter(new LengthLimitDocumentFilter(256));
            private static class LengthLimitDocumentFilter extends DocumentFilter {
                private final int maxLength;

                public LengthLimitDocumentFilter(int maxLength) {
                    this.maxLength = maxLength;
                }

                @Override
                public void insertString(FilterBypass fb, int offset, String string, AttributeSet attr) throws BadLocationException {
        //            if ((fb.getDocument().getLength() + string.length()) <= maxLength) {
                        super.insertString(fb, offset, string.substring(0, maxLength), attr);
        //            }
                }

                @Override
                public void replace(FilterBypass fb, int offset, int length, String text, AttributeSet attrs) throws BadLocationException {
                    int currentLength = fb.getDocument().getLength();
                    int newLength = currentLength - length + text.length();

        //            if (newLength <= maxLength) {
                    super.replace(fb, offset, length, text.substring(0, maxLength), attrs);
        //            }
                }
            }
         */

        ImageIcon ripIcon = new ImageIcon(mainIcon);
        ripButton = new JButton("<html><font size=\"5\"><b>Rip</b></font></html>", ripIcon);
        stopButton = new JButton("<html><font size=\"5\"><b>Stop</b></font></html>");
        pauseButton = new JButton(Utils.getLocalizedString("active.pause"));
        stopButton.setEnabled(false);
        pauseButton.setEnabled(false);
        try {
            Image stopIcon = ImageIO.read(getClass().getClassLoader().getResource("stop.png"));
            stopButton.setIcon(new ImageIcon(stopIcon));
        } catch (Exception ignored) {
        }
        JPanel ripPanel = new JPanel(new GridBagLayout());
        ripPanel.setBorder(emptyBorder);

        gbc.fill = GridBagConstraints.BOTH;
        gbc.weightx = 0;
        gbc.gridx = 0;
        ripPanel.add(new JLabel("URL:", JLabel.RIGHT), gbc);
        gbc.weightx = 1;
        gbc.weighty = 1;
        gbc.gridx = 1;
        ripPanel.add(ripTextfield, gbc);
        gbc.weighty = 0;
        gbc.weightx = 0;
        gbc.gridx = 2;
        ripPanel.add(ripButton, gbc);
        gbc.gridx = 3;
        ripPanel.add(pauseButton, gbc);
        gbc.gridx = 4;
        ripPanel.add(stopButton, gbc);
        gbc.weightx = 1;

        statusLabel = new JLabel(Utils.getLocalizedString("inactive"));
        statusLabel.setHorizontalAlignment(JLabel.CENTER);
        openButton = new JButton();
        openButton.setVisible(false);
        JPanel statusPanel = new JPanel(new GridBagLayout());
        statusPanel.setBorder(emptyBorder);

        gbc.gridx = 0;
        statusPanel.add(statusLabel, gbc);
        gbc.gridy = 1;
        statusPanel.add(openButton, gbc);
        gbc.gridy = 0;

        JPanel progressPanel = new JPanel(new GridBagLayout());
        progressPanel.setBorder(emptyBorder);
        statusProgress = new JProgressBar(0, 100);
        progressPanel.add(statusProgress, gbc);

        JPanel optionsPanel = new JPanel(new GridBagLayout());
        optionsPanel.setBorder(emptyBorder);
        optionLog = new JButton(Utils.getLocalizedString("Log"));
        optionHistory = new JButton(Utils.getLocalizedString("History"));
        optionQueue = new JButton(Utils.getLocalizedString("queue"));
        optionActive = new JButton(Utils.getLocalizedString("active.downloads"));
        optionConfiguration = new JButton(Utils.getLocalizedString("Configuration"));
        optionLog.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
        optionHistory.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
        optionQueue.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
        optionActive.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
        optionConfiguration.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
        try {
            Image icon;
            icon = ImageIO.read(getClass().getClassLoader().getResource("comment.png"));
            optionLog.setIcon(new ImageIcon(icon));
            icon = ImageIO.read(getClass().getClassLoader().getResource("time.png"));
            optionHistory.setIcon(new ImageIcon(icon));
            icon = ImageIO.read(getClass().getClassLoader().getResource("list.png"));
            optionQueue.setIcon(new ImageIcon(icon));
            icon = ImageIO.read(getClass().getClassLoader().getResource("wrench.png"));
            optionActive.setIcon(new ImageIcon(icon));
            icon = ImageIO.read(getClass().getClassLoader().getResource("gear.png"));
            optionConfiguration.setIcon(new ImageIcon(icon));
        } catch (Exception e) {
            LOGGER.warn(e.getMessage());
        }
        gbc.gridx = 0;
        optionsPanel.add(optionLog, gbc);
        gbc.gridx = 1;
        optionsPanel.add(optionHistory, gbc);
        gbc.gridx = 2;
        optionsPanel.add(optionQueue, gbc);
        gbc.gridx = 3;
        optionsPanel.add(optionActive, gbc);
        gbc.gridx = 4;
        optionsPanel.add(optionConfiguration, gbc);

        logPanel = new JPanel(new GridBagLayout());
        logPanel.setBorder(emptyBorder);
        logText = new JTextPane();
        logText.setEditable(false);
        JScrollPane logTextScroll = new JScrollPane(logText);
        logTextScroll.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_ALWAYS);
        logTextScroll.setPreferredSize(new Dimension(300, 250));
        logPanel.setVisible(false);
        gbc.fill = GridBagConstraints.BOTH;
        gbc.weighty = 1;
        logPanel.add(logTextScroll, gbc);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weighty = 0;

        historyPanel = new JPanel(new GridBagLayout());
        historyPanel.setBorder(emptyBorder);
        historyPanel.setVisible(false);

        historyTableModel = new AbstractTableModel() {
            private static final long serialVersionUID = 1L;

            @Override
            public String getColumnName(int col) {
                return HISTORY.getColumnName(col);
            }

            @Override
            public Class<?> getColumnClass(int c) {
                return HISTORY.getColumnClass(c);
            }

            @Override
            public Object getValueAt(int row, int col) {
                return HISTORY.getValueAt(row, col);
            }

            @Override
            public int getRowCount() {
                return HISTORY.toList().size();
            }

            @Override
            public int getColumnCount() {
                return HISTORY.getColumnCount();
            }

            @Override
            public boolean isCellEditable(int row, int col) {
                return (col == 0 || col == HISTORY.getSelectedColumnIndex());
            }

            @Override
            public void setValueAt(Object value, int row, int col) {
                if (col == HISTORY.getSelectedColumnIndex()) {
                    HISTORY.get(row).selected = (Boolean) value;
                    historyTableModel.fireTableDataChanged();
                }
            }
        };

        historyTable = new JTable(historyTableModel);
        historyTable.addMouseListener(new HistoryMenuMouseListener());
        historyTableSorter = new TableRowSorter<>(historyTableModel);
        historyTable.setRowSorter(historyTableSorter);

        int selectedCol = HISTORY.getSelectedColumnIndex();
        for (int i = 0; i < historyTable.getColumnModel().getColumnCount(); i++) {
            int width = 130; // Default
            switch (i) {
            case 0: // URL
                width = 270;
                break;
            case 3: // Skipped
            case 4: // Failed
            case 5: // D#
            case 6: // latest
            case 7: // #
                width = 40;
                break;
            default:
                if (i == selectedCol) {
                    width = 15;
                }
                break;
            }
            historyTable.getColumnModel().getColumn(i).setPreferredWidth(width);
        }

        JScrollPane historyTableScrollPane = new JScrollPane(historyTable);
        historySearchField = new JTextField(30);
        historySearchField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                applyHistoryFilter();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                applyHistoryFilter();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                applyHistoryFilter();
            }
        });
        JPanel historySearchPanel = new JPanel(new GridBagLayout());
        GridBagConstraints historySearchGbc = new GridBagConstraints();
        historySearchGbc.gridx = 0;
        historySearchGbc.gridy = 0;
        historySearchGbc.anchor = GridBagConstraints.WEST;
        historySearchPanel.add(new JLabel("Search (*, ?)"), historySearchGbc);
        historySearchGbc.gridx = 1;
        historySearchGbc.weightx = 1;
        historySearchGbc.fill = GridBagConstraints.HORIZONTAL;
        historySearchGbc.insets = new Insets(0, 8, 0, 0);
        historySearchPanel.add(historySearchField, historySearchGbc);
        historyButtonRemove = new JButton(Utils.getLocalizedString("remove"));
        historyButtonClear = new JButton(Utils.getLocalizedString("clear"));
        historyButtonRerip = new JButton(Utils.getLocalizedString("re-rip.checked"));
        gbc.gridx = 0;
        // History List Panel
        JPanel historyTablePanel = new JPanel(new GridBagLayout());
        gbc.weighty = 0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        historyTablePanel.add(historySearchPanel, gbc);
        gbc.gridy = 1;
        gbc.fill = GridBagConstraints.BOTH;
        gbc.weighty = 1;
        historyTablePanel.add(historyTableScrollPane, gbc);
        gbc.gridy = 0;
        historyPanel.add(historyTablePanel, gbc);
        JPanel historyButtonPanel = new JPanel(new GridBagLayout());
        historyButtonPanel.setBorder(emptyBorder);
        gbc.gridx = 0;
        historyButtonPanel.add(historyButtonRemove, gbc);
        gbc.gridx = 1;
        historyButtonPanel.add(historyButtonClear, gbc);
        gbc.gridx = 2;
        historyButtonPanel.add(historyButtonRerip, gbc);
        gbc.gridy = 1;
        gbc.gridx = 0;
        gbc.weighty = 0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        historyPanel.add(historyButtonPanel, gbc);

        queuePanel = new JPanel(new GridBagLayout());
        queuePanel.setBorder(emptyBorder);
        queuePanel.setVisible(false);
        queueListModel = new DefaultListModel<>();
        queueTableModel = createQueueTableModel();
        queueTable = new JTable(queueTableModel);
        queueTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        queueTable.setFillsViewportHeight(true);
        queueTable.getColumnModel().getColumn(QUEUE_COL_URL).setPreferredWidth(300);
        queueTable.getColumnModel().getColumn(QUEUE_COL_TIMES).setPreferredWidth(40);
        queueTable.getColumnModel().getColumn(QUEUE_COL_TIMES).setMaxWidth(56);
        queueTable.getColumnModel().getColumn(QUEUE_COL_FILES).setPreferredWidth(52);
        queueTable.getColumnModel().getColumn(QUEUE_COL_FILES).setMaxWidth(80);
        DefaultTableCellRenderer countRenderer = new DefaultTableCellRenderer();
        countRenderer.setHorizontalAlignment(SwingConstants.CENTER);
        queueTable.getColumnModel().getColumn(QUEUE_COL_TIMES).setCellRenderer(countRenderer);
        queueTable.getColumnModel().getColumn(QUEUE_COL_FILES).setCellRenderer(countRenderer);
        queueTable.getColumnModel().getColumn(QUEUE_COL_FORCE).setPreferredWidth(50);
        queueTable.getColumnModel().getColumn(QUEUE_COL_FORCE).setMaxWidth(70);
        queueTable.getColumnModel().getColumn(QUEUE_COL_OVERWRITE).setPreferredWidth(80);
        queueTable.getColumnModel().getColumn(QUEUE_COL_OVERWRITE).setMaxWidth(100);
        queueTable.getColumnModel().getColumn(QUEUE_COL_PREFIX).setPreferredWidth(55);
        queueTable.getColumnModel().getColumn(QUEUE_COL_PREFIX).setMaxWidth(70);
        DefaultTableCellRenderer prefixRenderer = new DefaultTableCellRenderer();
        prefixRenderer.setHorizontalAlignment(SwingConstants.CENTER);
        queueTable.getColumnModel().getColumn(QUEUE_COL_PREFIX).setCellRenderer(prefixRenderer);
        DefaultCellEditor prefixEditor = new DefaultCellEditor(createFolderPrefixEditor());
        prefixEditor.setClickCountToStart(1);
        queueTable.getColumnModel().getColumn(QUEUE_COL_PREFIX).setCellEditor(prefixEditor);
        queueTable.getColumnModel().getColumn(QUEUE_COL_MAX).setPreferredWidth(55);
        queueTable.getColumnModel().getColumn(QUEUE_COL_MAX).setMaxWidth(80);
        queueTable.getTableHeader().setReorderingAllowed(false);
        queueTable.getTableHeader().addMouseMotionListener(new MouseMotionAdapter() {
            @Override
            public void mouseMoved(MouseEvent e) {
                int viewColumn = queueTable.columnAtPoint(e.getPoint());
                String tip = null;
                if (viewColumn == QUEUE_COL_TIMES) {
                    tip = Utils.getLocalizedString("queue.times.tooltip");
                } else if (viewColumn == QUEUE_COL_FILES) {
                    tip = Utils.getLocalizedString("queue.files.tooltip");
                } else if (viewColumn == QUEUE_COL_FORCE) {
                    tip = Utils.getLocalizedString("queue.force.tooltip");
                } else if (viewColumn == QUEUE_COL_OVERWRITE) {
                    tip = Utils.getLocalizedString("queue.overwrite.tooltip");
                } else if (viewColumn == QUEUE_COL_PREFIX) {
                    tip = Utils.getLocalizedString("queue.prefix.tooltip");
                } else if (viewColumn == QUEUE_COL_MAX) {
                    tip = Utils.getLocalizedString("queue.max.tooltip");
                }
                queueTable.getTableHeader().setToolTipText(tip);
            }
        });
        queueMenuMouseListener = new QueueMenuMouseListener(d -> updateQueue(queueListModel));
        queueTable.addMouseListener(queueMenuMouseListener);
        JScrollPane queueListScroll = new JScrollPane(queueTable, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);

        activePanel = new JPanel(new GridBagLayout());
        activePanel.setBorder(emptyBorder);
        activePanel.setVisible(false);
        activeListPanel = new JPanel();
        activeListPanel.setLayout(new BoxLayout(activeListPanel, BoxLayout.Y_AXIS));
        JScrollPane activeListScroll = new JScrollPane(activeListPanel, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);

        for (String item : Utils.getConfigList("queue")) {
            QueueEntry entry = QueueEntry.fromConfigString(item);
            if (entry != null) {
                addUrlToQueue(entry.getUrl(), entry.isForceRip(), entry.getMaxDownloads(), entry.getFolderPrefix(),
                        entry.isOverwriteExisting(), false);
            }
        }
        normalizeAndDeduplicateQueue();
        updateQueue();

        gbc.gridx = 0;
        gbc.fill = GridBagConstraints.BOTH;
        gbc.weightx = 1;
        gbc.weighty = 1;
        JPanel queueListPanel = new JPanel(new GridBagLayout());
        GridBagConstraints queueGbc = new GridBagConstraints();
        queueGbc.fill = GridBagConstraints.BOTH;
        queueGbc.weighty = 1;
        queueGbc.weightx = 1;
        queueListPanel.add(queueListScroll, queueGbc);

        queueButtonUp = new JButton("\u2191");
        queueButtonUp.setToolTipText(Utils.getLocalizedString("queue.move.up"));
        queueButtonUp.addActionListener(e -> {
            int[] indices = queueTable.getSelectedRows();
            if (indices.length == 0) {
                return;
            }
            for (int i = 0; i < indices.length; i++) {
                int index = indices[i];
                if (index > 0) {
                    Object element = queueListModel.get(index);
                    queueListModel.remove(index);
                    queueListModel.add(index - 1, element);
                    indices[i] = index - 1;
                }
            }
            queueTableModel.fireTableDataChanged();
            queueTable.clearSelection();
            for (int index : indices) {
                queueTable.addRowSelectionInterval(index, index);
            }
            queueMenuMouseListener.updateUI();
        });

        queueButtonDown = new JButton("\u2193");
        queueButtonDown.setToolTipText(Utils.getLocalizedString("queue.move.down"));
        queueButtonDown.addActionListener(e -> {
            int[] indices = queueTable.getSelectedRows();
            if (indices.length == 0) {
                return;
            }
            for (int i = indices.length - 1; i >= 0; i--) {
                int index = indices[i];
                if (index < queueListModel.getSize() - 1) {
                    Object element = queueListModel.get(index);
                    queueListModel.remove(index);
                    queueListModel.add(index + 1, element);
                    indices[i] = index + 1;
                }
            }
            queueTableModel.fireTableDataChanged();
            queueTable.clearSelection();
            for (int index : indices) {
                queueTable.addRowSelectionInterval(index, index);
            }
            queueMenuMouseListener.updateUI();
        });

        queueButtonTop = new JButton("\u21A5");
        queueButtonTop.setToolTipText(Utils.getLocalizedString("queue.move.top"));
        queueButtonTop.addActionListener(e -> {
            int[] indices = queueTable.getSelectedRows();
            if (indices.length == 0) {
                return;
            }
            List<Object> selected = new ArrayList<>();
            for (int index : indices) {
                selected.add(queueListModel.get(index));
            }
            for (int i = indices.length - 1; i >= 0; i--) {
                queueListModel.remove(indices[i]);
            }
            for (int i = 0; i < selected.size(); i++) {
                queueListModel.add(i, selected.get(i));
            }
            queueTableModel.fireTableDataChanged();
            queueTable.clearSelection();
            for (int i = 0; i < selected.size(); i++) {
                queueTable.addRowSelectionInterval(i, i);
            }
            queueMenuMouseListener.updateUI();
        });

        JPanel queueButtonPanel = new JPanel(new GridBagLayout());
        GridBagConstraints buttonGbc = new GridBagConstraints();
        buttonGbc.gridx = 0;
        buttonGbc.fill = GridBagConstraints.HORIZONTAL;
        buttonGbc.gridy = 0;
        queueButtonPanel.add(queueButtonTop, buttonGbc);
        buttonGbc.gridy = 1;
        queueButtonPanel.add(queueButtonUp, buttonGbc);
        buttonGbc.gridy = 2;
        queueButtonPanel.add(queueButtonDown, buttonGbc);
        buttonGbc.gridy = 3;
        queuePauseButton = new JButton();
        updateQueuePauseButtonLabel();
        queuePauseButton.addActionListener(e -> setQueuePaused(!queuePaused));
        queueButtonPanel.add(queuePauseButton, buttonGbc);

        queueGbc.gridx = 1;
        queueGbc.weightx = 0;
        queueGbc.fill = GridBagConstraints.VERTICAL;
        queueListPanel.add(queueButtonPanel, queueGbc);

        queuePanel.add(queueListPanel, gbc);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weighty = 0;
        gbc.weightx = 0;

        GridBagConstraints activeGbc = new GridBagConstraints();
        activeGbc.fill = GridBagConstraints.BOTH;
        activeGbc.weightx = 1;
        activeGbc.weighty = 0;
        activeGbc.gridy = 0;
        activePauseAllButton = new JButton(Utils.getLocalizedString("active.pause_all"));
        activeResumeAllButton = new JButton(Utils.getLocalizedString("active.resume_all"));
        activeQueuePauseButton = new JButton();
        updateQueuePauseButtonLabel();
        JPanel activeTopPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        activeTopPanel.add(activePauseAllButton);
        activeTopPanel.add(activeResumeAllButton);
        activeTopPanel.add(activeQueuePauseButton);
        activePanel.add(activeTopPanel, activeGbc);
        activeGbc.gridy = 1;
        activeGbc.weighty = 1;
        activePanel.add(activeListScroll, activeGbc);

        configMainPanel = new JPanel(new GridBagLayout());
        configMainPanel.setBorder(emptyBorder);

        // TODO Configuration components
        configUpdateButton = new JButton(Utils.getLocalizedString("check.for.updates"));
        configUpdateLabel = new JLabel(
                Utils.getLocalizedString("current.version") + ": " + UpdateUtils.getThisJarVersion(), JLabel.RIGHT);
        configThreadsLabel = new JLabel(Utils.getLocalizedString("max.download.threads"), JLabel.RIGHT);
        configTimeoutLabel = new JLabel(Utils.getLocalizedString("timeout.mill"), JLabel.RIGHT);
        configRetriesLabel = new JLabel(Utils.getLocalizedString("retry.download.count"), JLabel.RIGHT);
        configRetrySleepLabel = new JLabel(Utils.getLocalizedString("retry.sleep.mill"), JLabel.RIGHT);
        configThreadsText = configField("threads.size", 3);
        configTimeoutText = configField("download.timeout", 60000);
        configRetriesText = configField("download.retries", 3);
        configRetrySleepText = configField("download.retry.sleep", 5000);

        configAutoupdateCheckbox = addNewCheckbox(Utils.getLocalizedString("auto.update"), "auto.update", true);
        configPlaySound = addNewCheckbox(Utils.getLocalizedString("sound.when.rip.completes"), "play.sound", false);
        configShowPopup = addNewCheckbox(Utils.getLocalizedString("notification.when.rip.starts"),
                "download.show_popup", false);
        configSaveOrderCheckbox = addNewCheckbox(Utils.getLocalizedString("preserve.order"), "download.save_order",
                true);
        configSaveLogs = addNewCheckbox(Utils.getLocalizedString("save.logs"), "log.save", false);
        configSaveURLsOnly = addNewCheckbox(Utils.getLocalizedString("save.urls.only"), "urls_only.save", false);
        configSaveAlbumTitles = addNewCheckbox(Utils.getLocalizedString("save.album.titles"), "album_titles.save",
                true);
        configClipboardAutorip = addNewCheckbox(Utils.getLocalizedString("autorip.from.clipboard"), "clipboard.autorip",
                false);
        configSaveDescriptions = addNewCheckbox(Utils.getLocalizedString("save.descriptions"), "descriptions.save",
                true);
        configPreferMp4 = addNewCheckbox(Utils.getLocalizedString("prefer.mp4.over.gif"), "prefer.mp4", false);
        configWindowPosition = addNewCheckbox(Utils.getLocalizedString("restore.window.position"), "window.position",
                true);
        configURLHistoryCheckbox = addNewCheckbox(Utils.getLocalizedString("remember.url.history"),
                "remember.url_history", true);
        configSSLVerifyOff = addNewCheckbox(Utils.getLocalizedString("ssl.verify.off"),
                "ssl.verify.off", false);
        configUrlFileChooserButton = new JButton(Utils.getLocalizedString("download.url.list"));

        configLogLevelCombobox = new JComboBox<>(
                new String[] { "Log level: Error", "Log level: Warn", "Log level: Info", "Log level: Debug" });
        configSelectLangComboBox = new JComboBox<>(Utils.getSupportedLanguages());
        configSelectLangComboBox.setSelectedItem(Utils.getConfigString("lang", Utils.getSelectedLanguage()));
        configLogLevelCombobox.setSelectedItem(Utils.getConfigString("log.level", "Log level: Debug"));
        setLogLevel(configLogLevelCombobox.getSelectedItem().toString());
        configSaveDirLabel = new JLabel();
        try {
            String workingDir = (Utils.shortenPath(Utils.getWorkingDirectory()));
            configSaveDirLabel.setText(workingDir);
            configSaveDirLabel.setForeground(Color.BLUE);
            configSaveDirLabel.setCursor(new Cursor(Cursor.HAND_CURSOR));
        } catch (Exception e) {
            LOGGER.error(e);
        }

        configSaveDirLabel.setToolTipText(configSaveDirLabel.getText());
        configSaveDirLabel.setHorizontalAlignment(JLabel.RIGHT);
        configSaveDirButton = new JButton(Utils.getLocalizedString("select.save.dir") + "...");

        GridBagConstraints configGbc = new GridBagConstraints();
        configGbc.insets = new Insets(2, 2, 2, 2);
        configGbc.fill = GridBagConstraints.HORIZONTAL;
        configGbc.anchor = GridBagConstraints.LINE_START;
        configGbc.weighty = 0;
        var idx = 0;
        addItemToConfigGridBagConstraints(configGbc, idx++, configUpdateLabel, configUpdateButton);
        addItemToConfigGridBagConstraints(configGbc, idx++, configAutoupdateCheckbox, configLogLevelCombobox);
        addItemToConfigGridBagConstraints(configGbc, idx++, configThreadsLabel, configThreadsText);
        addItemToConfigGridBagConstraints(configGbc, idx++, configTimeoutLabel, configTimeoutText);
        addItemToConfigGridBagConstraints(configGbc, idx++, configRetriesLabel, configRetriesText);
        addItemToConfigGridBagConstraints(configGbc, idx++, configRetrySleepLabel, configRetrySleepText);
        addItemToConfigGridBagConstraints(configGbc, idx++, configSaveOrderCheckbox, configPlaySound);
        addItemToConfigGridBagConstraints(configGbc, idx++, configSaveLogs, configShowPopup);
        addItemToConfigGridBagConstraints(configGbc, idx++, configSaveURLsOnly, configClipboardAutorip);
        addItemToConfigGridBagConstraints(configGbc, idx++, configSaveAlbumTitles, configSaveDescriptions);
        addItemToConfigGridBagConstraints(configGbc, idx++, configPreferMp4, configWindowPosition);
        addItemToConfigGridBagConstraints(configGbc, idx++, configURLHistoryCheckbox, configSSLVerifyOff);
        addItemToConfigGridBagConstraints(configGbc, idx++, configSelectLangComboBox, configUrlFileChooserButton);
        addItemToConfigGridBagConstraints(configGbc, idx++, configSaveDirLabel, configSaveDirButton);
        configGbc.gridx = 0;
        configGbc.gridy = idx;
        configGbc.gridwidth = 2;
        configGbc.weightx = 1;
        configGbc.weighty = 1;
        configGbc.fill = GridBagConstraints.BOTH;
        configMainPanel.add(new JPanel(), configGbc);

        configOtherPanel = buildOtherConfigPanel(emptyBorder);

        configTabbedPane = new JTabbedPane();
        configTabbedPane.addTab(Utils.getLocalizedString("config.tab.general"), scrollableConfigPanel(configMainPanel));
        configTabbedPane.addTab(Utils.getLocalizedString("config.tab.downloads"), scrollableConfigPanel(buildDownloadsConfigPanel(emptyBorder)));
        configTabbedPane.addTab(Utils.getLocalizedString("config.tab.reddit"), scrollableConfigPanel(buildRedditConfigPanel(emptyBorder)));
        configTabbedPane.addTab(Utils.getLocalizedString("config.tab.sites"), scrollableConfigPanel(buildSitesConfigPanel(emptyBorder)));
        configTabbedPane.addTab(Utils.getLocalizedString("config.tab.api"), scrollableConfigPanel(buildApiConfigPanel(emptyBorder)));
        configTabbedPane.addTab(Utils.getLocalizedString("config.tab.other"), scrollableConfigPanel(configOtherPanel));

        configurationPanel = new JPanel(new BorderLayout());
        configurationPanel.setBorder(emptyBorder);
        configurationPanel.setVisible(false);
        configurationPanel.add(configTabbedPane, BorderLayout.CENTER);

        emptyPanel = new JPanel();
        emptyPanel.setPreferredSize(new Dimension(0, 0));
        emptyPanel.setSize(0, 0);

        gbc.anchor = GridBagConstraints.PAGE_START;
        gbc.weightx = 1;
        gbc.gridy = 0;
        pane.add(ripPanel, gbc);
        gbc.gridy = 1;
        pane.add(statusPanel, gbc);
        gbc.gridy = 2;
        pane.add(progressPanel, gbc);
        gbc.gridy = 3;
        pane.add(optionsPanel, gbc);
        gbc.weighty = 1;
        gbc.weightx = 1;
        gbc.fill = GridBagConstraints.BOTH;
        gbc.gridy = 4;
        pane.add(logPanel, gbc);
        pane.add(historyPanel, gbc);
        pane.add(queuePanel, gbc);
        pane.add(activePanel, gbc);
        pane.add(configurationPanel, gbc);
        pane.add(emptyPanel, gbc);
        gbc.weighty = 0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        refreshActivePanel();
    }

    private JTextField configField(String key, int defaultValue) {
        final var field = new JTextField(Integer.toString(Utils.getConfigInteger(key, defaultValue)));
        field.setColumns(8);
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                checkAndUpdate();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                checkAndUpdate();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                checkAndUpdate();
            }

            private void checkAndUpdate() {
                final var txt = field.getText();
                if (txt == null || txt.isBlank()) {
                    return;
                }
                try {
                    final var newValue = Integer.parseInt(txt.trim());
                    if (newValue > 0) {
                        Utils.setConfigInteger(key, newValue);
                    }
                } catch (final Exception e) {
                    LOGGER.debug("Ignoring invalid integer for {}: {}", key, e.getMessage());
                }
            }
        });
        return field;
    }

    private JTextField configLongField(String key, long defaultValue) {
        final var field = new JTextField(Long.toString(Utils.getConfigLong(key, defaultValue)));
        field.setColumns(12);
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                checkAndUpdate();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                checkAndUpdate();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                checkAndUpdate();
            }

            private void checkAndUpdate() {
                final var txt = field.getText();
                if (txt == null || txt.isBlank()) {
                    return;
                }
                try {
                    final var newValue = Long.parseLong(txt.trim());
                    if (newValue > 0) {
                        Utils.setConfigLong(key, newValue);
                    }
                } catch (final Exception e) {
                    LOGGER.debug("Ignoring invalid long for {}: {}", key, e.getMessage());
                }
            }
        });
        return field;
    }

    private static String getConfigLabel(String key) {
        try {
            return Utils.getLocalizedString(key);
        } catch (MissingResourceException e) {
            return key;
        }
    }

    private static JPanel scrollableConfigPanel(JPanel content) {
        JScrollPane scroll = new JScrollPane(content);
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(scroll, BorderLayout.CENTER);
        return wrapper;
    }

    private JPanel buildDownloadsConfigPanel(EmptyBorder emptyBorder) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(emptyBorder);
        GridBagConstraints gbc = newConfigGridBagConstraints();
        int row = 0;
        row = addConfigLabelFieldRow(panel, gbc, row, "page.timeout", configField("page.timeout", 5000));
        row = addConfigLabelFieldRow(panel, gbc, row, "download.max_size", configLongField("download.max_size", 104857600L));
        row = addConfigLabelFieldRow(panel, gbc, row, "maxdownloads", configField("maxdownloads", 250));
        configMaxPerDomainText = configField("queue.max_per_domain", 1);
        row = addConfigLabelFieldRow(panel, gbc, row, "queue.max_per_domain", configMaxPerDomainText);
        row = addConfigCheckBoxPairRow(panel, gbc, row, "error.skip404", false, "download.allow_duplicates", false);
        row = addConfigCheckBoxPairRow(panel, gbc, row, "skip.already_downloaded", false, "file.overwrite", false);
        row = addConfigCheckBoxPairRow(panel, gbc, row, "coomer.enabled", false, "coomer.download.videos", true);
        row = addConfigLabelFieldRow(panel, gbc, row, "errors.consecutive_http.failures",
                configField("errors.consecutive_http.failures", 50));
        addConfigFiller(panel, gbc, row);
        return panel;
    }

    private JPanel buildRedditConfigPanel(EmptyBorder emptyBorder) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(emptyBorder);
        GridBagConstraints gbc = newConfigGridBagConstraints();
        int row = 0;
        row = addConfigCheckBoxPairRow(panel, gbc, row, "reddit.rip_by_upvote", false, null, null);
        row = addConfigLabelFieldRow(panel, gbc, row, "reddit.min_upvotes", configField("reddit.min_upvotes", 0));
        row = addConfigLabelFieldRow(panel, gbc, row, "reddit.max_upvotes", configField("reddit.max_upvotes", 10000));
        row = addConfigCheckBoxPairRow(panel, gbc, row, "reddit.use_sub_dirs", true, null, null);
        addConfigFiller(panel, gbc, row);
        return panel;
    }

    private JPanel buildSitesConfigPanel(EmptyBorder emptyBorder) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(emptyBorder);
        GridBagConstraints gbc = newConfigGridBagConstraints();
        int row = 0;
        row = addConfigLabelFieldRow(panel, gbc, row, "facebook.photos_doc_id",
                configStringField("facebook.photos_doc_id", "27028962643386672"));
        row = addConfigLabelFieldRow(panel, gbc, row, "facebook.photos_query_name",
                configStringField("facebook.photos_query_name", "ProfileCometAppCollectionPhotosRendererPaginationQuery"));
        row = addConfigLabelFieldRow(panel, gbc, row, "facebook.photos_page_size",
                configField("facebook.photos_page_size", 8));
        row = addConfigLabelFieldRow(panel, gbc, row, "facebook.max_listing_pages",
                configField("facebook.max_listing_pages", 400));
        row = addConfigLabelFieldRow(panel, gbc, row, "facebook.max_photo_pages",
                configField("facebook.max_photo_pages", 1000));
        row = addConfigLabelFieldRow(panel, gbc, row, "facebook.photo_page_delay_ms",
                configField("facebook.photo_page_delay_ms", 300));
        row = addConfigCheckBoxPairRow(panel, gbc, row, "deviantart.firefox.cookies", true, null, null);
        addConfigFiller(panel, gbc, row);
        return panel;
    }

    private JPanel buildApiConfigPanel(EmptyBorder emptyBorder) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(emptyBorder);
        GridBagConstraints gbc = newConfigGridBagConstraints();
        int row = 0;
        row = addConfigLabelFieldRow(panel, gbc, row, "twitter.access_token", configStringField("twitter.access_token", ""));
        row = addConfigLabelFieldRow(panel, gbc, row, "twitter.max_requests", configField("twitter.max_requests", 40));
        row = addConfigCheckBoxPairRow(panel, gbc, row, "twitter.rip_retweets", false, "twitter.exclude_replies", true);
        row = addConfigLabelFieldRow(panel, gbc, row, "tumblr.auth", configStringField("tumblr.auth", ""));
        row = addConfigLabelFieldRow(panel, gbc, row, "gw.api", configStringField("gw.api", "gonewild"));
        row = addConfigLabelFieldRow(panel, gbc, row, "proxy.http", configStringField("proxy.http", ""));
        row = addConfigLabelFieldRow(panel, gbc, row, "proxy.socks", configStringField("proxy.socks", ""));
        row = addConfigLabelFieldRow(panel, gbc, row, "bluesky.username", configStringField("bluesky.username", ""));
        row = addConfigLabelFieldRow(panel, gbc, row, "bluesky.apppassword", configStringField("bluesky.apppassword", ""));
        addConfigFiller(panel, gbc, row);
        return panel;
    }

    private JPanel buildOtherConfigPanel(EmptyBorder emptyBorder) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(emptyBorder);
        GridBagConstraints gbc = newConfigGridBagConstraints();
        int row = 0;
        for (String key : Utils.getMergedConfigKeys()) {
            if (MANAGED_CONFIG_KEYS.contains(key)) {
                continue;
            }
            String value = Utils.getConfigString(key, "");
            gbc.gridy = row++;
            gbc.gridx = 0;
            gbc.weightx = 0;
            panel.add(new JLabel(key, JLabel.RIGHT), gbc);
            gbc.gridx = 1;
            gbc.weightx = 1;
            if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
                JCheckBox checkbox = new JCheckBox("", Utils.getConfigBoolean(key, false));
                checkbox.addActionListener(e -> Utils.setConfigBoolean(key, checkbox.isSelected()));
                panel.add(checkbox, gbc);
            } else {
                JTextField field = new JTextField(value);
                field.setColumns(24);
                field.getDocument().addDocumentListener(new DocumentListener() {
                    @Override public void insertUpdate(DocumentEvent e) { Utils.setConfigString(key, field.getText()); }
                    @Override public void removeUpdate(DocumentEvent e) { Utils.setConfigString(key, field.getText()); }
                    @Override public void changedUpdate(DocumentEvent e) { Utils.setConfigString(key, field.getText()); }
                });
                panel.add(field, gbc);
            }
        }
        addConfigFiller(panel, gbc, row);
        return panel;
    }

    private static GridBagConstraints newConfigGridBagConstraints() {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 2, 2, 2);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.anchor = GridBagConstraints.LINE_START;
        gbc.weighty = 0;
        return gbc;
    }

    private int addConfigLabelFieldRow(JPanel panel, GridBagConstraints gbc, int row, String key, JTextField field) {
        gbc.gridy = row;
        gbc.gridx = 0;
        gbc.weightx = 0;
        panel.add(new JLabel(getConfigLabel(key), JLabel.RIGHT), gbc);
        gbc.gridx = 1;
        gbc.weightx = 1;
        panel.add(field, gbc);
        return row + 1;
    }

    private int addConfigCheckBoxPairRow(JPanel panel, GridBagConstraints gbc, int row, String leftKey,
            boolean leftDefault, String rightKey, Boolean rightDefault) {
        gbc.gridy = row;
        gbc.gridwidth = 1;
        gbc.gridx = 0;
        gbc.weightx = 1;
        JCheckBox left = addNewCheckbox(getConfigLabel(leftKey), leftKey, leftDefault);
        addCheckboxListener(left, leftKey);
        panel.add(left, gbc);
        gbc.gridx = 1;
        if (rightKey != null) {
            JCheckBox right = addNewCheckbox(getConfigLabel(rightKey), rightKey, rightDefault);
            addCheckboxListener(right, rightKey);
            panel.add(right, gbc);
        } else {
            panel.add(new JPanel(), gbc);
        }
        return row + 1;
    }

    private static void addConfigFiller(JPanel panel, GridBagConstraints gbc, int row) {
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.gridwidth = 2;
        gbc.weightx = 1;
        gbc.weighty = 1;
        gbc.fill = GridBagConstraints.BOTH;
        panel.add(new JPanel(), gbc);
    }

    private JTextField configStringField(String key, String defaultValue) {
        final var field = new JTextField(Utils.getConfigString(key, defaultValue));
        field.setColumns(24);
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { Utils.setConfigString(key, field.getText()); }
            @Override public void removeUpdate(DocumentEvent e) { Utils.setConfigString(key, field.getText()); }
            @Override public void changedUpdate(DocumentEvent e) { Utils.setConfigString(key, field.getText()); }
        });
        return field;
    }

    private void addItemToConfigGridBagConstraints(GridBagConstraints gbc, int gbcYValue, JLabel thing1ToAdd,
            JButton thing2ToAdd) {
        gbc.gridy = gbcYValue;
        gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.gridx = 0;
        gbc.weightx = 1;
        configMainPanel.add(thing1ToAdd, gbc);
        gbc.gridx = 1;
        gbc.weightx = 0;
        configMainPanel.add(thing2ToAdd, gbc);
    }

    private void addItemToConfigGridBagConstraints(GridBagConstraints gbc, int gbcYValue, JLabel thing1ToAdd,
            JTextField thing2ToAdd) {
        gbc.gridy = gbcYValue;
        gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.gridx = 0;
        gbc.weightx = 0;
        configMainPanel.add(thing1ToAdd, gbc);
        gbc.gridx = 1;
        gbc.weightx = 1;
        configMainPanel.add(thing2ToAdd, gbc);
    }

    private void addItemToConfigGridBagConstraints(GridBagConstraints gbc, int gbcYValue, JCheckBox thing1ToAdd,
            JCheckBox thing2ToAdd) {
        gbc.gridy = gbcYValue;
        gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.gridx = 0;
        gbc.weightx = 1;
        configMainPanel.add(thing1ToAdd, gbc);
        gbc.gridx = 1;
        gbc.weightx = 1;
        configMainPanel.add(thing2ToAdd, gbc);
    }

    @SuppressWarnings("rawtypes")
    private void addItemToConfigGridBagConstraints(GridBagConstraints gbc, int gbcYValue, JCheckBox thing1ToAdd,
            JComboBox thing2ToAdd) {
        gbc.gridy = gbcYValue;
        gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.gridx = 0;
        gbc.weightx = 1;
        configMainPanel.add(thing1ToAdd, gbc);
        gbc.gridx = 1;
        gbc.weightx = 1;
        configMainPanel.add(thing2ToAdd, gbc);
    }

    @SuppressWarnings("rawtypes")
    private void addItemToConfigGridBagConstraints(GridBagConstraints gbc, int gbcYValue, JComboBox thing1ToAdd,
            JButton thing2ToAdd) {
        gbc.gridy = gbcYValue;
        gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.gridx = 0;
        gbc.weightx = 1;
        configMainPanel.add(thing1ToAdd, gbc);
        gbc.gridx = 1;
        gbc.weightx = 0;
        configMainPanel.add(thing2ToAdd, gbc);
    }

    private void addItemToConfigGridBagConstraints(GridBagConstraints gbc, int gbcYValue, JCheckBox thing1ToAdd) {
        gbc.gridy = gbcYValue;
        gbc.gridx = 0;
        gbc.gridwidth = 2;
        gbc.weightx = 1;
        configMainPanel.add(thing1ToAdd, gbc);
    }

    @SuppressWarnings({ "unused", "rawtypes" })
    private void addItemToConfigGridBagConstraints(GridBagConstraints gbc, int gbcYValue, JComboBox thing1ToAdd) {
        gbc.gridy = gbcYValue;
        gbc.gridx = 0;
        configMainPanel.add(thing1ToAdd, gbc);
    }

    private void changeLocale() {
        statusLabel.setText(Utils.getLocalizedString("inactive"));
        configUpdateButton.setText(Utils.getLocalizedString("check.for.updates"));
        configUpdateLabel.setText(Utils.getLocalizedString("current.version") + ": " + UpdateUtils.getThisJarVersion());
        configThreadsLabel.setText(Utils.getLocalizedString("max.download.threads"));
        configTimeoutLabel.setText(Utils.getLocalizedString("timeout.mill"));
        configRetriesLabel.setText(Utils.getLocalizedString("retry.download.count"));
        configAutoupdateCheckbox.setText(Utils.getLocalizedString("auto.update"));
        configPlaySound.setText(Utils.getLocalizedString("sound.when.rip.completes"));
        configShowPopup.setText(Utils.getLocalizedString("notification.when.rip.starts"));
        configSaveOrderCheckbox.setText(Utils.getLocalizedString("preserve.order"));
        configSaveLogs.setText(Utils.getLocalizedString("save.logs"));
        configSaveURLsOnly.setText(Utils.getLocalizedString("save.urls.only"));
        configSaveAlbumTitles.setText(Utils.getLocalizedString("save.album.titles"));
        configClipboardAutorip.setText(Utils.getLocalizedString("autorip.from.clipboard"));
        configSaveDescriptions.setText(Utils.getLocalizedString("save.descriptions"));
        configUrlFileChooserButton.setText(Utils.getLocalizedString("download.url.list"));
        configSaveDirButton.setText(Utils.getLocalizedString("select.save.dir") + "...");
        configPreferMp4.setText(Utils.getLocalizedString("prefer.mp4.over.gif"));
        configWindowPosition.setText(Utils.getLocalizedString("restore.window.position"));
        configURLHistoryCheckbox.setText(Utils.getLocalizedString("remember.url.history"));
        configSSLVerifyOff.setText(Utils.getLocalizedString("ssl.verify.off"));
        if (configTabbedPane != null) {
            configTabbedPane.setTitleAt(0, Utils.getLocalizedString("config.tab.general"));
            configTabbedPane.setTitleAt(1, Utils.getLocalizedString("config.tab.downloads"));
            configTabbedPane.setTitleAt(2, Utils.getLocalizedString("config.tab.reddit"));
            configTabbedPane.setTitleAt(3, Utils.getLocalizedString("config.tab.sites"));
            configTabbedPane.setTitleAt(4, Utils.getLocalizedString("config.tab.api"));
            configTabbedPane.setTitleAt(5, Utils.getLocalizedString("config.tab.other"));
        }
        optionLog.setText(Utils.getLocalizedString("Log"));
        optionHistory.setText(Utils.getLocalizedString("History"));
        optionQueue.setText(Utils.getLocalizedString("queue"));
        optionActive.setText(Utils.getLocalizedString("active.downloads"));
        optionConfiguration.setText(Utils.getLocalizedString("Configuration"));
        if (activePauseAllButton != null) {
            activePauseAllButton.setText(Utils.getLocalizedString("active.pause_all"));
        }
        if (activeResumeAllButton != null) {
            activeResumeAllButton.setText(Utils.getLocalizedString("active.resume_all"));
        }
        updateQueuePauseButtonLabel();
        refreshActivePanel();
    }

    private void setupHandlers() {
        ripButton.addActionListener(new RipButtonHandler(this));
        ripTextfield.addActionListener(new RipButtonHandler(this));
        ripTextfield.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void removeUpdate(DocumentEvent e) {
                update();
            }

            @Override
            public void insertUpdate(DocumentEvent e) {
                update();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                update();
            }

            private void update() {
                try {
                    String urlText = ripTextfield.getText().trim();
                    if (urlText.isEmpty()) {
                        return;
                    }
                    if (!urlText.startsWith("http")) {
                        urlText = "http://" + urlText;
                    }
                    URL url = new URI(urlText).toURL();
                    AbstractRipper ripper = AbstractRipper.getRipper(url);
                    statusWithColor(ripper.getHost() + " album detected", Color.GREEN);
                } catch (Exception e) {
                    statusWithColor("Can't rip this URL: " + e.getMessage(), Color.RED);
                }
            }
        });

        stopButton.addActionListener(event -> {
            activeRippers.keySet().forEach(AbstractRipper::stop);
            isRipping = false;
            stopButton.setEnabled(false);
            pauseButton.setEnabled(false);
            statusProgress.setValue(0);
            statusProgress.setVisible(false);
            pack();
            statusProgress.setValue(0);
            status(Utils.getLocalizedString("download.interrupted"));
            appendLog("Download interrupted", Color.RED);
            refreshActivePanel();
        });

        pauseButton.addActionListener(e -> pauseAll());

        if (activePauseAllButton != null) {
            activePauseAllButton.addActionListener(e -> pauseAll());
        }
        if (activeResumeAllButton != null) {
            activeResumeAllButton.addActionListener(e -> resumeAll());
        }
        if (activeQueuePauseButton != null) {
            activeQueuePauseButton.addActionListener(e -> setQueuePaused(!queuePaused));
        }

        optionLog.addActionListener(event -> {
            logPanel.setVisible(!logPanel.isVisible());
            emptyPanel.setVisible(!logPanel.isVisible());
            historyPanel.setVisible(false);
            queuePanel.setVisible(false);
            activePanel.setVisible(false);
            configurationPanel.setVisible(false);
            if (logPanel.isVisible()) {
                optionLog.setFont(optionLog.getFont().deriveFont(Font.BOLD));
            } else {
                optionLog.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            }
            optionHistory.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionQueue.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionActive.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionConfiguration.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            pack();
        });

        optionHistory.addActionListener(event -> {
            logPanel.setVisible(false);
            historyPanel.setVisible(!historyPanel.isVisible());
            emptyPanel.setVisible(!historyPanel.isVisible());
            queuePanel.setVisible(false);
            activePanel.setVisible(false);
            configurationPanel.setVisible(false);
            optionLog.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            if (historyPanel.isVisible()) {
                optionHistory.setFont(optionLog.getFont().deriveFont(Font.BOLD));
            } else {
                optionHistory.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            }
            optionQueue.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionActive.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionConfiguration.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            pack();
        });

        optionQueue.addActionListener(event -> {
            logPanel.setVisible(false);
            historyPanel.setVisible(false);
            queuePanel.setVisible(!queuePanel.isVisible());
            emptyPanel.setVisible(!queuePanel.isVisible());
            activePanel.setVisible(false);
            configurationPanel.setVisible(false);
            optionLog.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionHistory.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            if (queuePanel.isVisible()) {
                optionQueue.setFont(optionLog.getFont().deriveFont(Font.BOLD));
            } else {
                optionQueue.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            }
            optionActive.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionConfiguration.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            pack();
        });

        optionActive.addActionListener(event -> {
            logPanel.setVisible(false);
            historyPanel.setVisible(false);
            queuePanel.setVisible(false);
            activePanel.setVisible(!activePanel.isVisible());
            emptyPanel.setVisible(!activePanel.isVisible());
            configurationPanel.setVisible(false);
            optionLog.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionHistory.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionQueue.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            if (activePanel.isVisible()) {
                optionActive.setFont(optionLog.getFont().deriveFont(Font.BOLD));
            } else {
                optionActive.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            }
            optionConfiguration.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            pack();
        });

        optionConfiguration.addActionListener(event -> {
            logPanel.setVisible(false);
            historyPanel.setVisible(false);
            queuePanel.setVisible(false);
            activePanel.setVisible(false);
            configurationPanel.setVisible(!configurationPanel.isVisible());
            emptyPanel.setVisible(!configurationPanel.isVisible());
            optionLog.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionHistory.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionQueue.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            optionActive.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            if (configurationPanel.isVisible()) {
                configTabbedPane.setSelectedIndex(0);
                optionConfiguration.setFont(optionLog.getFont().deriveFont(Font.BOLD));
            } else {
                optionConfiguration.setFont(optionLog.getFont().deriveFont(Font.PLAIN));
            }
            pack();
        });

        historyButtonRemove.addActionListener(event -> {
            int[] indices = historyTable.getSelectedRows();
            if (indices.length == 0) {
                return;
            }

            List<Integer> modelIndices = new ArrayList<>(indices.length);
            for (int index : indices) {
                if (index < historyTable.getRowCount()) {
                    modelIndices.add(historyTable.convertRowIndexToModel(index));
                }
            }

            modelIndices.sort(Collections.reverseOrder());

            for (int modelIndex : modelIndices) {
                if (modelIndex < HISTORY.toList().size()) {
                    HISTORY.remove(modelIndex);
                }
            }
            try {
                historyTableModel.fireTableDataChanged();
            } catch (Exception e) {
                LOGGER.warn(e.getMessage());
            }
            saveHistory();
        });

        historyButtonClear.addActionListener(event -> {
            if (Utils.getConfigBoolean("history.warn_before_delete", true)) {

                JPanel checkChoise = new JPanel();
                checkChoise.setLayout(new FlowLayout());
                JButton yesButton = new JButton("YES");
                JButton noButton = new JButton("NO");
                yesButton.setPreferredSize(new Dimension(70, 30));
                noButton.setPreferredSize(new Dimension(70, 30));
                checkChoise.add(yesButton);
                checkChoise.add(noButton);
                JFrame.setDefaultLookAndFeelDecorated(true);
                JFrame frame = new JFrame("Are you sure?");
                frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
                frame.add(checkChoise);
                frame.setSize(405, 70);
                frame.setVisible(true);
                frame.setLocationRelativeTo(null);
                noButton.addActionListener(e -> frame.setVisible(false));
                yesButton.addActionListener(ed -> {
                    frame.setVisible(false);
                    Utils.clearURLHistory();
                    HISTORY.clear();
                    try {
                        historyTableModel.fireTableDataChanged();
                    } catch (Exception e) {
                        LOGGER.warn(e.getMessage());
                    }
                    saveHistory();
                });
            } else {
                Utils.clearURLHistory();
                HISTORY.clear();
                try {
                    historyTableModel.fireTableDataChanged();
                } catch (Exception e) {
                    LOGGER.warn(e.getMessage());
                }
                saveHistory();
            }
        });

        // Re-rip all history
        historyButtonRerip.addActionListener(event -> {
            if (HISTORY.isEmpty()) {
                JOptionPane.showMessageDialog(null, Utils.getLocalizedString("history.load.none"), "RipMe Error",
                        JOptionPane.ERROR_MESSAGE);
                return;
            }
            int added = enqueueCheckedHistory(new ArrayList<>(HISTORY.toList()));
            if (added == 0) {
                JOptionPane.showMessageDialog(null, Utils.getLocalizedString("history.load.none.checked"),

                        "RipMe Error", JOptionPane.ERROR_MESSAGE);
            } else if (historyTableModel != null) {
                historyTableModel.fireTableDataChanged();
                saveHistory();
            }
        });

        configUpdateButton.addActionListener(arg0 -> {
            Thread t = new Thread(() -> UpdateUtils.updateProgramGUI(configUpdateLabel));
            t.start();
        });

        configLogLevelCombobox.addActionListener(arg0 -> {
            String level = ((JComboBox<?>) arg0.getSource()).getSelectedItem().toString();
            setLogLevel(level);
        });

        configSelectLangComboBox.addActionListener(arg0 -> {
            String level = ((JComboBox<?>) arg0.getSource()).getSelectedItem().toString();
            Utils.setLanguage(level);
            changeLocale();
        });

        configSaveDirLabel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                Path file;
                try {
                    file = Utils.getWorkingDirectory();
                    Desktop desktop = Desktop.getDesktop();
                    desktop.open(file.toFile());
                } catch (IOException ex) {
                    LOGGER.warn(ex.getMessage());
                }
            }
        });

        configSaveDirButton.addActionListener(arg0 -> {
            UIManager.put("FileChooser.useSystemExtensionHiding", false);
            JFileChooser jfc =  new JFileChooser(Utils.getWorkingDirectory().toString());
            LOGGER.debug("select save directory, current is:" + Utils.getWorkingDirectory());
            jfc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            int returnVal = jfc.showDialog(null, "select directory");
            if (returnVal != JFileChooser.APPROVE_OPTION) {
                return;
            }
            Path chosenPath;
            try {
                chosenPath = jfc.getSelectedFile().toPath();
            } catch (Exception e) {
                LOGGER.error("Error while getting selected path: ", e);
                return;
            }
            configSaveDirLabel.setText(Utils.shortenPath(chosenPath));
            Utils.setConfigString("rips.directory", chosenPath.toString());
        });

        configUrlFileChooserButton.addActionListener(arg0 -> {
            UIManager.put("FileChooser.useSystemExtensionHiding", false);
            JFileChooser jfc =  new JFileChooser(Utils.getWorkingDirectory().toAbsolutePath().toString());
            jfc.setFileSelectionMode(JFileChooser.FILES_ONLY);
            int returnVal = jfc.showDialog(null, "Open");
            if (returnVal != JFileChooser.APPROVE_OPTION) {
                return;
            }
            File chosenFile = jfc.getSelectedFile();
            String chosenPath;
            try {
                chosenPath = chosenFile.getCanonicalPath();
            } catch (Exception e) {
                LOGGER.error("Error while getting selected path: ", e);
                return;
            }
            try (BufferedReader br = new BufferedReader(new FileReader(chosenPath))) {
                for (String line = br.readLine(); line != null; line = br.readLine()) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                        continue;
                    }
                    // Accept plain URLs and queue config lines (e.g. max=95|https://..., force|prefix=a|https://...).
                    QueueEntry entry = QueueEntry.fromConfigString(line);
                    if (entry != null && entry.getUrl() != null && entry.getUrl().startsWith("http")) {
                        MainWindow.addUrlToQueue(entry.getUrl(), entry.isForceRip(), entry.getMaxDownloads(),
                                entry.getFolderPrefix(), entry.isOverwriteExisting(), true);
                    } else {
                        LOGGER.error("Skipping url " + line + " because it looks malformed (doesn't start with http)");
                    }
                }

            } catch (IOException e) {
                LOGGER.error("Error reading file " + e.getMessage());
            }
        });

        addCheckboxListener(configSaveOrderCheckbox, "download.save_order");
        addCheckboxListener(configSaveLogs, "log.save");
        addCheckboxListener(configSaveURLsOnly, "urls_only.save");
        addCheckboxListener(configURLHistoryCheckbox, "remember.url_history");
        addCheckboxListener(configSSLVerifyOff, "ssl.verify.off");
        addCheckboxListener(configSaveAlbumTitles, "album_titles.save");
        addCheckboxListener(configSaveDescriptions, "descriptions.save");
        addCheckboxListener(configPreferMp4, "prefer.mp4");
        addCheckboxListener(configWindowPosition, "window.position");

        configClipboardAutorip.addActionListener(arg0 -> {
            Utils.setConfigBoolean("clipboard.autorip", configClipboardAutorip.isSelected());
            ClipboardUtils.setClipboardAutoRip(configClipboardAutorip.isSelected());
            trayMenuAutorip.setState(configClipboardAutorip.isSelected());
            Utils.configureLogger();
        });

        queueListModel.addListDataListener(new ListDataListener() {
            @Override
            public void intervalAdded(ListDataEvent arg0) {
                updateQueue();

                if (!isRipping) {
                    ripNextAlbum();
                }
            }

            @Override
            public void contentsChanged(ListDataEvent arg0) {
            }

            @Override
            public void intervalRemoved(ListDataEvent arg0) {
                if (queueTableModel != null) {
                    queueTableModel.fireTableDataChanged();
                }
            }
        });
    }

    private void setLogLevel(String level) {
        // default level is error, set in case something else is given.
        Level newLevel = Level.ERROR;
        level = level.substring(level.lastIndexOf(' ') + 1);
        switch (level) {
        case "Debug":
            newLevel = Level.DEBUG;
            break;
        case "Info":
            newLevel = Level.INFO;
            break;
        case "Warn":
            newLevel = Level.WARN;
        }
        LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
        Configuration config = ctx.getConfiguration();
        LoggerConfig loggerConfig = config.getLoggerConfig(LogManager.ROOT_LOGGER_NAME);
        loggerConfig.setLevel(newLevel);
        ctx.updateLoggers();  // This causes all Loggers to refetch information from their LoggerConfig.
    }

    private void setupTrayIcon() {
        mainFrame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowActivated(WindowEvent e) {
                trayMenuMain.setLabel(Utils.getLocalizedString("tray.hide"));
            }

            @Override
            public void windowDeactivated(WindowEvent e) {
                trayMenuMain.setLabel(Utils.getLocalizedString("tray.show"));
            }

            @Override
            public void windowDeiconified(WindowEvent e) {
                trayMenuMain.setLabel(Utils.getLocalizedString("tray.hide"));
            }

            @Override
            public void windowIconified(WindowEvent e) {
                trayMenuMain.setLabel(Utils.getLocalizedString("tray.show"));
            }
        });

        PopupMenu trayMenu = new PopupMenu();
        trayMenuMain = new MenuItem(Utils.getLocalizedString("tray.hide"));
        trayMenuMain.addActionListener(arg0 -> toggleTrayClick());
        MenuItem trayMenuAbout = new MenuItem("About " + mainFrame.getTitle());
        trayMenuAbout.addActionListener(arg0 -> {
            try {
                List<String> albumRippers = Utils.getListOfAlbumRippers();
                List<String> videoRippers = Utils.getListOfVideoRippers();

                JTextArea aboutTextArea = new JTextArea();
                aboutTextArea.setEditable(false);
                aboutTextArea.setLineWrap(true);
                aboutTextArea.setWrapStyleWord(true);

                JScrollPane scrollPane = new JScrollPane(aboutTextArea);
                scrollPane.setPreferredSize(new Dimension(400, 300));

                StringBuilder aboutContent = new StringBuilder();
                aboutContent.append("Download albums from various websites:\n");
                for (String ripper : albumRippers) {
                    ripper = ripper.substring(ripper.lastIndexOf('.') + 1);
                    if (ripper.contains("Ripper")) {
                        ripper = ripper.substring(0, ripper.indexOf("Ripper"));
                    }
                    aboutContent.append("- ").append(ripper).append("\n");
                }

                aboutContent.append("\nDownload videos from video sites:\n");
                for (String ripper : videoRippers) {
                    ripper = ripper.substring(ripper.lastIndexOf('.') + 1);
                    if (ripper.contains("Ripper")) {
                        ripper = ripper.substring(0, ripper.indexOf("Ripper"));
                    }
                    aboutContent.append("- ").append(ripper).append("\n");
                }

                aboutTextArea.setText(aboutContent.toString());

                // Ensure the scroll pane starts at the top
                SwingUtilities.invokeLater(() -> scrollPane.getVerticalScrollBar().setValue(0));

                JPanel aboutPanel = new JPanel(new BorderLayout());
                JLabel titleLabel = new JLabel("Download albums and videos from various websites", JLabel.CENTER);
                titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD, 16));
                aboutPanel.add(titleLabel, BorderLayout.NORTH);
                aboutPanel.add(scrollPane, BorderLayout.CENTER);

                JLabel footerLabel = new JLabel("Do you want to visit the project homepage on GitHub?", JLabel.CENTER);
                aboutPanel.add(footerLabel, BorderLayout.SOUTH);

                int response = JOptionPane.showConfirmDialog(null, aboutPanel, mainFrame.getTitle(),
                        JOptionPane.YES_NO_OPTION, JOptionPane.PLAIN_MESSAGE, new ImageIcon(mainIcon));
                if (response == JOptionPane.YES_OPTION) {
                    try {
                        Desktop.getDesktop().browse(URI.create("https://github.com/Lazidev/ripme"));
                    } catch (IOException e) {
                        LOGGER.error("Exception while opening project home page", e);
                    }
                }
            } catch (Exception e) {
                LOGGER.warn(e.getMessage());
            }
        });

        MenuItem trayMenuExit = new MenuItem(Utils.getLocalizedString("tray.exit"));
        trayMenuExit.addActionListener(arg0 -> System.exit(0));
        trayMenuAutorip = new CheckboxMenuItem(Utils.getLocalizedString("tray.autorip"));
        trayMenuAutorip.addItemListener(arg0 -> {
            ClipboardUtils.setClipboardAutoRip(trayMenuAutorip.getState());
            configClipboardAutorip.setSelected(trayMenuAutorip.getState());
        });

        trayMenu.add(trayMenuMain);
        trayMenu.add(trayMenuAbout);
        trayMenu.addSeparator();
        trayMenu.add(trayMenuAutorip);
        trayMenu.addSeparator();
        trayMenu.add(trayMenuExit);
        try {
            mainIcon = ImageIO.read(getClass().getClassLoader().getResource("icon.png"));
            trayIcon = new TrayIcon(mainIcon);
            trayIcon.setToolTip(mainFrame.getTitle());
            trayIcon.setImageAutoSize(true);
            trayIcon.setPopupMenu(trayMenu);
            SystemTray.getSystemTray().add(trayIcon);
            trayIcon.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    toggleTrayClick();
                    if (mainFrame.getExtendedState() != JFrame.NORMAL) {
                        mainFrame.setExtendedState(JFrame.NORMAL);
                    }
                    mainFrame.setAlwaysOnTop(true);
                    mainFrame.setAlwaysOnTop(false);
                }
            });
        } catch (IOException | AWTException e) {
            // TODO implement proper stack trace handling this is really just intended as a
            // placeholder until you implement proper error handling
            LOGGER.warn(e.getMessage());
        }
    }

    private void toggleTrayClick() {
        if (mainFrame.getExtendedState() == JFrame.ICONIFIED || !mainFrame.isActive() || !mainFrame.isVisible()) {
            mainFrame.setVisible(true);
            mainFrame.setAlwaysOnTop(true);
            mainFrame.setAlwaysOnTop(false);
            trayMenuMain.setLabel(Utils.getLocalizedString("tray.hide"));
        } else {
            mainFrame.setVisible(false);
            trayMenuMain.setLabel(Utils.getLocalizedString("tray.show"));
        }
    }

    /**
     * Write a line to the Log section of the GUI
     *
     * @param text  the string to log
     * @param color the color of the line
     */
    private void appendLog(final String text, final Color color) {
        SimpleAttributeSet sas = new SimpleAttributeSet();
        StyleConstants.setForeground(sas, color);
        StyledDocument sd = logText.getStyledDocument();
        try {
            synchronized (this) {
                sd.insertString(sd.getLength(), text + "\n", sas);
                trimLogDocument(sd);
            }
        } catch (BadLocationException e) {
            LOGGER.warn(e.getMessage());
        }

        logText.setCaretPosition(sd.getLength());
    }

    /**
     * Drops the oldest log paragraphs once the on-screen log passes {@link #MAX_LOG_LINES}.
     * The lines are display-only; duplicate checking still uses the history files.
     */
    private void trimLogDocument(StyledDocument sd) throws BadLocationException {
        Element root = sd.getDefaultRootElement();
        int extra = root.getElementCount() - (MAX_LOG_LINES + 1);
        if (extra > 0) {
            Element lastToRemove = root.getElement(extra - 1);
            sd.remove(0, lastToRemove.getEndOffset());
        }
    }

    /**
     * Write a line to the GUI log and the CLI log
     *
     * @param line  the string to log
     * @param color the color of the line for the GUI log
     */
    public void displayAndLogError(String line, Color color) {
        appendLog(line, color);
        LOGGER.error(line);
    }

    private void loadHistory() throws IOException {
        File historyFile = new File(Utils.getConfigDir() + "/history.json");
        HISTORY.clear();
        if (historyFile.exists()) {
            try {
                LOGGER.info(Utils.getLocalizedString("loading.history.from") + " " + historyFile.getCanonicalPath());
                HISTORY.fromFile(historyFile.getCanonicalPath());
                HISTORY.normalizeAndMergeUrls(MainWindow::normalizeQueueUrl);
                HISTORY.sortByModifiedDateAscending();
            } catch (IOException e) {
                LOGGER.error("Failed to load history from file " + historyFile, e);
                JOptionPane.showMessageDialog(null,
                        String.format(Utils.getLocalizedString("history.load.failed.warning"), e.getMessage()),

                        "RipMe - history load failure", JOptionPane.ERROR_MESSAGE);
            }
        } else {
            LOGGER.info(Utils.getLocalizedString("loading.history.from.configuration"));
            HISTORY.fromList(Utils.getConfigList("download.history"));
            HISTORY.normalizeAndMergeUrls(MainWindow::normalizeQueueUrl);
            if (HISTORY.toList().isEmpty()) {
                // Loaded from config, still no entries.
                // Guess rip history based on rip folder
                Stream<Path> stream = Files.list(Utils.getWorkingDirectory())
                        .filter(Files::isDirectory);

                stream.forEach(dir -> {
                    String url = RipUtils.urlFromDirectoryName(dir.toString());
                    if (url != null) {
                        // We found one, add it to history
                        HistoryEntry entry = new HistoryEntry();
                        entry.url = url;
                        HISTORY.add(entry);
                    }
                });
            }
        }
        refreshQueueHistoryColumns();
    }

    private void saveHistory() {
        Path historyFile = Paths.get(Utils.getConfigDir() + "/history.json");
        try {
            if (!Files.exists(historyFile)) {
                Files.createDirectories(historyFile.getParent());
                Files.createFile(historyFile);
            }

            HISTORY.toFile(historyFile.toString());
            Utils.setConfigList("download.history", Collections.emptyList());
        } catch (IOException e) {
            LOGGER.error("Failed to save history to file " + historyFile, e);
        }
    }

    synchronized void ripNextAlbum() {
        commitQueueEdits();
        if (queuePaused) {
            LOGGER.debug("Queue is paused; no queued items will be started");
            isRipping = hasActiveDomains();
            return;
        }

        // Save current state of queue to configuration.
        List<Object> serializedQueue = new ArrayList<>();
        for (int i = 0; i < queueListModel.size(); i++) {
            QueueEntry entry = QueueEntry.from(queueListModel.get(i));
            if (entry != null) {
                serializedQueue.add(entry.toConfigString());
            }
        }
        Utils.setConfigList("queue", serializedQueue);

        LOGGER.debug("Scanning queue ({} items) with active domains: {}", queueListModel.getSize(), activeDomainCounts);

        long now = clock.getAsLong();
        long nextEligibleAt = Long.MAX_VALUE;
        boolean started;
        do {
            started = false;
            for (int i = 0; i < queueListModel.size(); i++) {
                QueueEntry queueEntry = QueueEntry.from(queueListModel.get(i));
                if (queueEntry == null) {
                    queueListModel.remove(i);
                    updateQueue();
                    continue;
                }
                String nextAlbum = queueEntry.getUrl();
                boolean forceRip = queueEntry.isForceRip();
                Integer maxDownloads = queueEntry.getMaxDownloads();
                String folderPrefix = queueEntry.getFolderPrefix();
                boolean overwriteExisting = queueEntry.isOverwriteExisting();
                String domain = getDomainFromUrl(nextAlbum);
                if (domain == null) {
                    queueListModel.remove(i);
                    updateQueue();
                    continue;
                }
                long startAfter = queueEntry.getStartAfterMillis();
                if (startAfter > now) {
                    if (startAfter < nextEligibleAt) {
                        nextEligibleAt = startAfter;
                    }
                    LOGGER.debug("Holding {} for {}ms so force or a folder prefix can be set", nextAlbum,
                            startAfter - now);
                    continue;
                }
                // Read per domain rather than once per scan: a rate-limited domain carries a
                // lower allowance than the configured ceiling until it recovers.
                int maxPerDomain = getMaxRipsForDomain(domain);
                if (getActiveDomainCount(domain) >= maxPerDomain) {
                    LOGGER.debug("Deferring queued rip for domain {} because {} rip(s) already active (max {})",
                            domain, getActiveDomainCount(domain), maxPerDomain);
                    continue;
                }

                queueListModel.remove(i);
                updateQueue();
                // Reserve the domain slot before launchRipper/ripAlbum so re-entrant
                // ripNextAlbum calls (or overlapping starts) cannot overrun max_per_domain.
                acquireDomain(domain);
                LOGGER.debug("Starting queued rip for domain {} (force={}, max={}, prefix={}): {}",
                        domain, forceRip, maxDownloads, folderPrefix, nextAlbum);
                ripperLauncher.launch(nextAlbum, domain, forceRip, maxDownloads, folderPrefix, overwriteExisting);
                started = true;
                break;
            }
        } while (started);

        if (nextEligibleAt != Long.MAX_VALUE) {
            scheduleQueueStart(nextEligibleAt - now);
            if (!hasActiveDomains() && statusLabel != null) {
                long seconds = Math.max(1L, (nextEligibleAt - now + 999L) / 1000L);
                status("Queued rip starts in " + seconds + "s");
            }
        }

        isRipping = hasActiveDomains() || !queueListModel.isEmpty();
    }

    /**
     * Wakes the queue when a newly added URL's grace period ends.
     */
    private void scheduleQueueStart(long delayMillis) {
        int generation = ++queueStartGeneration;
        RETRY_SCHEDULER.schedule(() -> SwingUtilities.invokeLater(() -> {
            if (generation != queueStartGeneration) {
                return;
            }
            ripNextAlbum();
        }), Math.max(1L, delayMillis), TimeUnit.MILLISECONDS);
    }

    void cancelScheduledQueueStart() {
        queueStartGeneration++;
    }

    /**
     * Directory recorded in history. A queue folder prefix is omitted here; files still save
     * in the prefixed folder.
     */
    static String historyDirectory(AbstractRipper ripper) {
        if (ripper == null || ripper.getWorkingDir() == null) {
            return null;
        }
        return withoutFolderPrefix(ripper.getWorkingDir().getAbsolutePath(), ripper.getFolderNamePrefix());
    }

    static String withoutFolderPrefix(String directory, String prefix) {
        String letter = Utils.normalizeFolderPrefix(prefix);
        if (directory == null || directory.isEmpty() || letter.isEmpty()) {
            return directory;
        }
        int end = directory.length();
        while (end > 0 && (directory.charAt(end - 1) == '/' || directory.charAt(end - 1) == '\\')) {
            end--;
        }
        if (end == 0) {
            return directory;
        }
        int separator = Math.max(directory.lastIndexOf('/', end - 1), directory.lastIndexOf('\\', end - 1));
        String folder = directory.substring(separator + 1, end);
        if (!folder.startsWith(letter) || folder.length() == letter.length()) {
            return directory;
        }
        return directory.substring(0, separator + 1) + folder.substring(letter.length()) + directory.substring(end);
    }

    private void launchRipper(String urlString, String domain, boolean forceRip, Integer maxDownloads,
            String folderPrefix, boolean overwriteExisting) {
        RipperRun ripperRun = ripAlbum(urlString, forceRip, maxDownloads, folderPrefix, overwriteExisting);
        if (ripperRun == null) {
            // Domain slot was reserved by ripNextAlbum (or resume); free it and continue the queue.
            onRipperFinished(domain, null);
            return;
        }

        stopButton.setEnabled(true);
        pauseButton.setEnabled(true);
        activeRippers.put(ripperRun.ripper, new ActiveDownloadEntry(domain));
        refreshActivePanel();

        ripExecutor.submit(() -> {
            Runnable run = () -> {
                try {
                    ripperRun.thread.run();
                } finally {
                    onRipperFinished(domain, ripperRun.ripper);
                }
            };
            // Keep the override on the worker thread so rippers that re-read maxdownloads mid-rip see it.
            if (overwriteExisting) {
                Runnable inner = run;
                run = () -> Utils.withConfigOverride("file.overwrite", Boolean.TRUE, inner);
            }
            if (maxDownloads != null) {
                Utils.withConfigOverride("maxdownloads", maxDownloads, run);
            } else {
                run.run();
            }
        });
    }

    private RipperRun ripAlbum(String urlString) {
        return ripAlbum(urlString, false, null, null);
    }

    private RipperRun ripAlbum(String urlString, boolean forceRip) {
        return ripAlbum(urlString, forceRip, null, null);
    }

    private RipperRun ripAlbum(String urlString, boolean forceRip, Integer maxDownloads) {
        return ripAlbum(urlString, forceRip, maxDownloads, null);
    }

    private RipperRun ripAlbum(String urlString, boolean forceRip, Integer maxDownloads, String folderPrefix) {
        return ripAlbum(urlString, forceRip, maxDownloads, folderPrefix, false);
    }

    private RipperRun ripAlbum(String urlString, boolean forceRip, Integer maxDownloads, String folderPrefix,
            boolean overwriteExisting) {
        if (!logPanel.isVisible()) {
            optionLog.doClick();
        }
        urlString = urlString.trim();
        if (urlString.toLowerCase().startsWith("gonewild:")) {
            urlString = "http://gonewild.com/user/" + urlString.substring(urlString.indexOf(':') + 1);
        }
        if (!urlString.startsWith("http")) {
            urlString = "http://" + urlString;
        }
        URL url;
        try {
            url = new URI(urlString).toURL();
        } catch (MalformedURLException | URISyntaxException e) {
            LOGGER.error("[!] Could not generate URL for '" + urlString + "'", e);
            error("Given URL is not valid, expecting http://website.com/page/...");
            return null;
        }
        stopButton.setEnabled(true);
        pauseButton.setEnabled(true);
        statusProgress.setValue(100);
        openButton.setVisible(false);
        statusLabel.setVisible(true);
        pack();
        boolean failed = false;
        AbstractRipper ripper = null;
        try {
            // Override during construction so final maxDownloads fields pick up the per-queue value.
            if (maxDownloads != null) {
                ripper = Utils.withConfigOverride("maxdownloads", maxDownloads, () -> AbstractRipper.getRipper(url));
            } else {
                ripper = AbstractRipper.getRipper(url);
            }
            ripper.setFolderNamePrefix(folderPrefix);
            ripper.setQueueForced(forceRip);
            ripper.setOverwriteExisting(overwriteExisting);
            String ripUrl = normalizeQueueUrl(ripper.getURL().toExternalForm());
            if (!forceRip && Utils.getConfigBoolean("skip.already_downloaded", false) && HISTORY.hasDownloaded(ripUrl)) {
                LOGGER.info("Skipping already downloaded URL: {}", ripUrl);
                statusWithColor("Skipping already downloaded: " + ripUrl, Color.ORANGE);
                recordSkippedRip(ripUrl);
                stopButton.setEnabled(false);
                pauseButton.setEnabled(false);
                statusProgress.setValue(0);
                pack();
                return null;
            }
            ripper.setup();
        } catch (Exception e) {
            failed = true;
            LOGGER.error("Could not find ripper for URL " + url, e);
            error(e.getMessage());
        }
        if (!failed) {
            try {
                mainFrame.setTitle("Ripping - RipMe v" + UpdateUtils.getThisJarVersion());
                status("Starting rip...");
                ripper.setObserver(this);

                String ripUrl = normalizeQueueUrl(ripper.getURL().toExternalForm());
                if (!HISTORY.containsURL(ripUrl)) {
                    // Show the row immediately with 0/0 so empty rips still appear in history.
                    HistoryEntry entry = new HistoryEntry();
                    entry.url = ripUrl;
                    entry.dir = historyDirectory(ripper);
                    entry.startDate = new Date();
                    entry.modifiedDate = new Date();
                    entry.skipped = false;
                    entry.failed = false;
                    HISTORY.add(entry);
                    historyTableModel.fireTableDataChanged();
                    saveHistory();
                } else {
                    HistoryEntry entry = HISTORY.getEntryByURL(ripUrl);
                    entry.latestCount = 0;
                    entry.skipped = false;
                    entry.failed = false;
                    if (entry.dir == null || entry.dir.isEmpty()) {
                        entry.dir = historyDirectory(ripper);
                    }
                    // Move the re-ripped entry to the bottom so active rips show as most recent.
                    HISTORY.moveToBottom(entry);
                    historyTableModel.fireTableDataChanged();
                    saveHistory();
                }

                Thread t = new Thread(ripper);
                if (configShowPopup.isSelected() && (!mainFrame.isVisible() || !mainFrame.isActive())) {
                    try {
                        mainFrame.toFront();
                        mainFrame.setAlwaysOnTop(true);
                        trayIcon.displayMessage(mainFrame.getTitle(), "Started ripping " + ripUrl,
                                MessageType.INFO);
                        mainFrame.setAlwaysOnTop(false);
                    } catch (NullPointerException e) {
                        LOGGER.error("Could not send popup, are tray icons supported?");
                    }
                }
                return new RipperRun(ripper, t);
            } catch (Exception e) {
                LOGGER.error("[!] Error while ripping: " + e.getMessage(), e);
                error("Unable to rip this URL: " + e.getMessage());
            }
        }
        stopButton.setEnabled(false);
        pauseButton.setEnabled(false);
        statusProgress.setValue(0);
        pack();
        return null;
    }

    /**
     * Marks a previously downloaded URL as skipped: latest count 0, bumped to the
     * bottom of history so recent skips are easy to spot.
     */
    private void recordSkippedRip(String ripUrl) {
        if (!HISTORY.containsURL(ripUrl)) {
            return;
        }
        HistoryEntry entry = HISTORY.getEntryByURL(ripUrl);
        entry.latestCount = 0;
        entry.skipped = true;
        entry.failed = false;
        entry.modifiedDate = new Date();
        HISTORY.moveToBottom(entry);
        historyTableModel.fireTableDataChanged();
        applyHistoryFilter();
        saveHistory();
    }

    private String getDomainFromUrl(String urlString) {
        try {
            String trimmed = urlString.trim();
            if (!trimmed.startsWith("http")) {
                trimmed = "http://" + trimmed;
            }
            URL url = new URI(trimmed).toURL();
            if (url.getHost() == null) {
                return null;
            }
            return normalizeDomain(url.getHost());
        } catch (MalformedURLException | URISyntaxException e) {
            LOGGER.error("[!] Could not generate URL for '" + urlString + "'", e);
            error("Given URL is not valid, expecting http://website.com/page/...");
            return null;
        }
    }

    /**
     * Concurrency bucket for a hostname. www.example.com and example.com must map to the same
     * bucket, otherwise a slot acquired under one spelling is never released under the other and
     * that domain stays permanently blocked.
     */
    static String normalizeDomain(String host) {
        if (host == null || host.isEmpty()) {
            return null;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return normalized.startsWith("www.") ? normalized.substring(4) : normalized;
    }

    void onRipperFinished(String domain, AbstractRipper ripper) {
        if (ripper != null) {
            finishedRippers.add(ripper);
            removePausedUrl(ripper.getURL().toExternalForm());
            activeRippers.remove(ripper);
            // cancel + executor finally (and status-driven UI removal) can overlap; release once.
            if (!releasedDomainSlots.add(ripper)) {
                return;
            }
        }
        if (domain != null && releaseDomain(domain)) {
            LOGGER.debug("Completed ripper for domain {}. Remaining active domains: {}", domain, activeDomainCounts);
        }

        refreshActivePanel();

        SwingUtilities.invokeLater(() -> {
            if (!hasActiveDomains()) {
                stopButton.setEnabled(false);
                pauseButton.setEnabled(false);
                statusProgress.setValue(0);
                statusProgress.setVisible(false);
            }
            LOGGER.debug("Scheduling next rip after completion of domain {}", domain);
            ripNextAlbum();
            if (!hasActiveDomains()) {
                releaseIdleHeap();
            }
        });
    }

    /**
     * After a rip, ask G1 to return unused regions. The default free-heap ratio keeps
     * hundreds of megabytes committed once the heap has grown.
     */
    private void releaseIdleHeap() {
        HeapPolicy.apply();
        long committed = Runtime.getRuntime().totalMemory();
        if (committed < 256L * 1024L * 1024L) {
            return;
        }
        if (!idleGcScheduled.compareAndSet(false, true)) {
            return;
        }
        Thread thread = new Thread(() -> {
            try {
                System.gc();
            } finally {
                idleGcScheduled.set(false);
            }
        }, "ripme-idle-gc");
        thread.setDaemon(true);
        thread.start();
    }

    void setRipperLauncher(QueueRipLauncher ripperLauncher) {
        if (ripperLauncher != null) {
            this.ripperLauncher = ripperLauncher;
        }
    }

    ConcurrentHashMap<String, AtomicInteger> getActiveDomainCounts() {
        return activeDomainCounts;
    }

    /** Lets tests advance time without waiting out a real recovery interval. */
    void setClock(LongSupplier clock) {
        if (clock != null) {
            this.clock = clock;
        }
    }

    /** @deprecated Prefer {@link #getActiveDomainCounts()}; kept for older tests. */
    @Deprecated
    Set<String> getActiveDomains() {
        return activeDomainCounts.keySet();
    }

    /**
     * @return the user-configured ceiling on concurrent rips per domain.
     */
    int getMaxRipsPerDomain() {
        return Math.max(1, Utils.getConfigInteger("queue.max_per_domain", 1));
    }

    /**
     * @return how many rips {@code domain} may currently run, which is the configured ceiling
     *         unless that domain is being throttled for rate limiting.
     */
    int getMaxRipsForDomain(String domain) {
        int ceiling = getMaxRipsPerDomain();
        if (domain == null) {
            return ceiling;
        }
        DomainThrottle throttle = domainThrottles.get(domain);
        if (throttle == null) {
            return ceiling;
        }
        int limit = throttle.currentLimit(ceiling, clock.getAsLong(), getRateLimitRecoveryMillis());
        if (throttle.isFullyRecovered(ceiling) && domainThrottles.remove(domain, throttle)) {
            LOGGER.info("Rate-limit throttle for {} recovered to the configured {} concurrent rip(s)", domain, ceiling);
        }
        return limit;
    }

    static long getRateLimitRecoveryMillis() {
        return Math.max(1000L, Utils.getConfigInteger("queue.rate_limit.recovery", 300000));
    }

    private int getActiveDomainCount(String domain) {
        AtomicInteger count = activeDomainCounts.get(domain);
        return count == null ? 0 : count.get();
    }

    private void acquireDomain(String domain) {
        activeDomainCounts.computeIfAbsent(domain, ignored -> new AtomicInteger()).incrementAndGet();
    }

    /**
     * @return {@code true} when a count was decremented for {@code domain}.
     */
    private boolean releaseDomain(String domain) {
        AtomicInteger[] changed = { null };
        activeDomainCounts.computeIfPresent(domain, (key, count) -> {
            changed[0] = count;
            int remaining = count.decrementAndGet();
            return remaining <= 0 ? null : count;
        });
        return changed[0] != null;
    }

    private boolean hasActiveDomains() {
        return !activeDomainCounts.isEmpty();
    }

    /**
     * Halves how many rips may run against {@code domain} after it signalled a rate limit. Only
     * that domain is affected, the user's configured ceiling is left untouched, and the allowance
     * climbs back on its own once the domain stops complaining.
     */
    void throttleDomainAfterRateLimit(String domain) {
        if (domain == null) {
            return;
        }
        int ceiling = getMaxRipsPerDomain();
        if (ceiling <= 1) {
            // Already down to one rip per domain; there is no concurrency left to give up.
            return;
        }
        long now = clock.getAsLong();
        long recoveryMillis = getRateLimitRecoveryMillis();
        DomainThrottle throttle = domainThrottles.computeIfAbsent(domain, ignored -> new DomainThrottle(ceiling, now));
        int previous = throttle.currentLimit(ceiling, now, recoveryMillis);
        int reduced = throttle.reduce(ceiling, now);
        if (reduced == previous) {
            // Already at the floor; reduce() still refreshed the cooldown, so recovery restarts.
            LOGGER.warn("Rate limited by {} again; holding at {} concurrent rip(s)", domain, reduced);
            return;
        }
        LOGGER.warn("Rate limited by {}; concurrent rips reduced from {} to {}, recovering after {}s of quiet",
                domain, previous, reduced, recoveryMillis / 1000);
        String message = formatRateLimitStatus(domain, reduced);
        if (SwingUtilities.isEventDispatchThread()) {
            statusWithColor(message, Color.ORANGE);
        } else {
            SwingUtilities.invokeLater(() -> statusWithColor(message, Color.ORANGE));
        }
    }

    /**
     * A translation that drops or mangles the placeholders must not blow up the status bar, so
     * fall back to a plain message when the template cannot be formatted.
     */
    private static String formatRateLimitStatus(String domain, int limit) {
        try {
            return String.format(Utils.getLocalizedString("rate.limited.concurrency"), domain, limit);
        } catch (IllegalFormatException | MissingResourceException e) {
            return "Rate limited by " + domain + " - concurrent rips for that domain reduced to " + limit;
        }
    }

    private String getDomainForRipper(AbstractRipper ripper) {
        if (ripper == null) {
            return null;
        }
        try {
            URL ripperUrl = ripper.getURL();
            return ripperUrl == null ? null : normalizeDomain(ripperUrl.getHost());
        } catch (Exception e) {
            LOGGER.debug("Unable to determine domain for rate-limited ripper", e);
            return null;
        }
    }

    /**
     * Session-scoped, per-domain concurrency allowance. A rate limit halves the allowance;
     * it then climbs back one slot per quiet recovery interval. Nothing is persisted, so every
     * restart begins at the configured ceiling again.
     */
    private static final class DomainThrottle {
        private int limit;
        private long lastChangeMillis;

        private DomainThrottle(int limit, long nowMillis) {
            this.limit = limit;
            this.lastChangeMillis = nowMillis;
        }

        private synchronized int reduce(int ceiling, long nowMillis) {
            limit = Math.max(1, Math.min(limit, ceiling) / 2);
            lastChangeMillis = nowMillis;
            return limit;
        }

        private synchronized int currentLimit(int ceiling, long nowMillis, long recoveryIntervalMillis) {
            if (limit < ceiling && recoveryIntervalMillis > 0) {
                long elapsed = nowMillis - lastChangeMillis;
                if (elapsed >= recoveryIntervalMillis) {
                    limit = (int) Math.min(ceiling, limit + elapsed / recoveryIntervalMillis);
                    lastChangeMillis = nowMillis;
                }
            }
            return Math.min(limit, ceiling);
        }

        private synchronized boolean isFullyRecovered(int ceiling) {
            return limit >= ceiling;
        }
    }

    private static boolean looksLikeRateLimit(Object message) {
        if (message == null) {
            return false;
        }
        String text = message.toString().toLowerCase(Locale.ROOT);
        return text.contains("429") || text.contains("rate limit") || text.contains("too many requests");
    }

    /**
     * Error fragments that indicate the site or the network was temporarily unavailable rather
     * than the album being genuinely unrippable.
     */
    private static final List<String> TRANSIENT_RIP_ERROR_MARKERS = List.of(
            "timed out", "timeout", "connection reset", "connection refused", "connection closed",
            "unknownhost", "unknown host", "no route to host", "network is unreachable",
            "socketexception", "sockettimeout", "broken pipe", "unexpected end of file",
            "unexpected end of stream", "premature", "handshake", "ssl", "too many requests",
            "rate limit", "temporarily unavailable", "service unavailable", "bad gateway",
            "gateway timeout", "read timed out", "stream closed");

    private static final Pattern HTTP_STATUS_IN_MESSAGE = Pattern.compile("\\b(\\d{3})\\b");

    /**
     * @return {@code true} when {@code message} looks like a temporary failure worth re-ripping.
     */
    static boolean looksLikeTransientRipError(Object message) {
        if (message == null) {
            return false;
        }
        String text = message.toString().toLowerCase(Locale.ROOT);
        if (text.contains("ripping interrupted")) {
            // Deliberate stop (user cancel or download limit), not a failure to retry.
            return false;
        }
        for (String marker : TRANSIENT_RIP_ERROR_MARKERS) {
            if (text.contains(marker)) {
                return true;
            }
        }
        Matcher statusMatcher = HTTP_STATUS_IN_MESSAGE.matcher(text);
        while (statusMatcher.find()) {
            int status = Integer.parseInt(statusMatcher.group(1));
            if (status == 408 || status == 429 || status / 100 == 5) {
                return true;
            }
        }
        return false;
    }

    static int getMaxRipRetries() {
        return Math.max(0, Utils.getConfigInteger("rip.retries", 2));
    }

    /**
     * Exponential backoff between whole-rip retries, capped so a long queue keeps moving.
     */
    static long getRipRetryDelayMillis(int attempt) {
        long base = Math.max(1000L, Utils.getConfigInteger("rip.retry.delay", 30000));
        long delay = base * (1L << Math.min(Math.max(attempt, 1) - 1, 4));
        return Math.min(delay, TimeUnit.MINUTES.toMillis(15));
    }

    /**
     * Puts a rip that failed for a temporary reason back on the queue after a backoff, so a single
     * timeout or 5xx no longer permanently marks an album as failed.
     */
    private void scheduleRipRetryIfTransient(AbstractRipper failedRipper, Object message) {
        if (failedRipper == null || failedRipper.isStopped() || !looksLikeTransientRipError(message)) {
            return;
        }
        int maxRetries = getMaxRipRetries();
        if (maxRetries <= 0) {
            return;
        }
        String url = normalizeQueueUrl(failedRipper.getURL().toExternalForm());
        int attempt = ripRetryAttempts.merge(url, 1, Integer::sum);
        if (attempt > maxRetries) {
            LOGGER.warn("Giving up on {} after {} transient failure(s)", url, attempt - 1);
            ripRetryAttempts.remove(url);
            return;
        }
        long delayMillis = getRipRetryDelayMillis(attempt);
        LOGGER.warn("Transient failure for {} (retry {}/{}); re-queueing in {}s", url, attempt, maxRetries,
                delayMillis / 1000);
        statusWithColor("Retrying " + url + " in " + (delayMillis / 1000) + "s (attempt " + attempt + " of "
                + maxRetries + ")", Color.ORANGE);
        RETRY_SCHEDULER.schedule(() -> SwingUtilities.invokeLater(() -> {
            // Force the rip so "skip already downloaded" does not swallow the retry of a
            // partially completed album.
            addUrlToQueue(url, true, null, failedRipper.getFolderNamePrefix(), failedRipper.isOverwriteExisting(),
                    false);
            ripNextAlbum();
        }), delayMillis, TimeUnit.MILLISECONDS);
    }

    boolean isQueuePaused() {
        return queuePaused;
    }

    private static final class RipperRun {
        private final AbstractRipper ripper;
        private final Thread thread;

        private RipperRun(AbstractRipper ripper, Thread thread) {
            this.ripper = ripper;
            this.thread = thread;
        }
    }

    private static final class ActiveDownloadEntry {
        private final String domain;
        private String currentItem;
        private int filesDownloaded;

        private ActiveDownloadEntry(String domain) {
            this.domain = domain;
        }
    }

    private boolean canRip(String urlString) {
        try {
            String urlText = urlString.trim();
            if (urlText.equals("")) {
                return false;
            }
            if (!urlText.startsWith("http")) {
                urlText = "http://" + urlText;
            }
            URL url = new URI(urlText).toURL();

            // Ripper is needed here to throw/not throw an Exception
            @SuppressWarnings("unused")
            AbstractRipper ripper = AbstractRipper.getRipper(url);

            return true;
        } catch (Exception e) {
            return false;
        }
    }


    public static JTextField getRipTextfield() {
        return ripTextfield;
    }

    public static DefaultListModel<Object> getQueueListModel() {
        return queueListModel;
    }

    static JTable getQueueTable() {
        return queueTable;
    }

    /** Download history the queue table reads for its D# and Files columns. */
    static History downloadHistory() {
        return HISTORY;
    }

    private static boolean queueContainsUrl(String url) {
        if (url == null || queueListModel == null) {
            return false;
        }
        for (int i = 0; i < queueListModel.size(); i++) {
            QueueEntry entry = QueueEntry.from(queueListModel.get(i));
            if (entry != null && url.equals(entry.getUrl())) {
                return true;
            }
        }
        return false;
    }

    static class RipButtonHandler implements ActionListener {
        private MainWindow mainWindow;

        public RipButtonHandler(MainWindow mainWindow) {
            this.mainWindow = mainWindow;
        }

        public void actionPerformed(ActionEvent event) {
            String url = normalizeQueueUrl(ripTextfield.getText());
            boolean url_not_empty = !url.equals("");
            if (!queueContainsUrl(url) && url_not_empty) {
                // Check if we're ripping a range of urls
                if (url.contains("{")) {
                    // Make sure the user hasn't forgotten the closing }
                    if (url.contains("}")) {
                        String rangeToParse = url.substring(url.indexOf("{") + 1, url.indexOf("}"));
                        int rangeStart = Integer.parseInt(rangeToParse.split("-")[0]);
                        int rangeEnd = Integer.parseInt(rangeToParse.split("-")[1]);
                        for (int i = rangeStart; i < rangeEnd + 1; i++) {
                            String realURL = normalizeQueueUrl(url.replaceAll("\\{\\S*\\}", Integer.toString(i)));
                            if (mainWindow.canRip(realURL)) {
                                addUrlToQueue(realURL);
                                ripTextfield.setText("");
                            } else {
                                mainWindow.displayAndLogError("Can't find ripper for " + realURL, Color.RED);
                            }
                        }
                    }
                } else {
                    addUrlToQueue(url);
                    ripTextfield.setText("");
                }
            } else if (url_not_empty) {
                // Already queued (often restored from a previous session). Kick processing in case
                // the queue was never started after startup restore.
                mainWindow.statusWithColor("This URL is already in queue: " + url, Color.ORANGE);
                ripTextfield.setText("");
                mainWindow.ripNextAlbum();
            }
            else if(!mainWindow.isRipping){
                mainWindow.ripNextAlbum();
            }
        }
    }

    private class StatusEvent implements Runnable {
        private final AbstractRipper ripper;
        private final RipStatusMessage msg;

        StatusEvent(AbstractRipper ripper, RipStatusMessage msg) {
            this.ripper = ripper;
            this.msg = msg;
        }

        public void run() {
            handleEvent(this);
        }
    }

    private synchronized void handleEvent(StatusEvent evt) {
        RipStatusMessage msg = evt.msg;
        if (evt.ripper.isStopped() && msg.getStatus() != RipStatusMessage.STATUS.RIP_COMPLETE) {
            return;
        }

        if (msg.getStatus() != RipStatusMessage.STATUS.RIP_COMPLETE) {
            ensureActiveRipperEntry(evt.ripper);
        }

        int completedPercent = evt.ripper.getCompletionPercentage();
        statusProgress.setValue(completedPercent);
        statusProgress.setVisible(true);
        status(evt.ripper.getStatusText());

        switch (msg.getStatus()) {
        case LOADING_RESOURCE:
        case DOWNLOAD_STARTED:
            if (LOGGER.isEnabled(Level.INFO)) {
                appendLog("Downloading " + msg.getObject(), Color.BLACK);
            }
            setActiveRipperCurrentItem(evt.ripper, msg.getObject());
            break;
        case DOWNLOAD_COMPLETE:
            if (LOGGER.isEnabled(Level.INFO)) {
                appendLog("Downloaded " + msg.getObject(), Color.GREEN);
            }
            setActiveRipperCurrentItem(evt.ripper, msg.getObject());
            ActiveDownloadEntry dlEntry = activeRippers.get(evt.ripper);
            if (dlEntry != null) {
                dlEntry.filesDownloaded = evt.ripper.getDownloadedCount();
            }
            break;
        case DOWNLOAD_COMPLETE_HISTORY:
            if (LOGGER.isEnabled(Level.INFO)) {
                appendLog("" + msg.getObject(), Color.GREEN);
            }
            break;

        case DOWNLOAD_ERRORED:
            if (LOGGER.isEnabled(Level.ERROR)) {
                appendLog((String) msg.getObject(), Color.RED);
            }
            if (looksLikeRateLimit(msg.getObject())) {
                throttleDomainAfterRateLimit(getDomainForRipper(evt.ripper));
            }
            refreshActivePanel();
            break;
        case DOWNLOAD_WARN:
            if (LOGGER.isEnabled(Level.WARN)) {
                appendLog((String) msg.getObject(), Color.ORANGE);
            }
            if (looksLikeRateLimit(msg.getObject())) {
                throttleDomainAfterRateLimit(getDomainForRipper(evt.ripper));
            }
            break;
        case DOWNLOAD_SKIP:
            if (LOGGER.isEnabled(Level.INFO)) {
                appendLog((String) msg.getObject(), Color.YELLOW);
            }
            break;

        case RIP_ERRORED:
            if (LOGGER.isEnabled(Level.ERROR)) {
                appendLog((String) msg.getObject(), Color.RED);
            }
            if (looksLikeRateLimit(msg.getObject())) {
                throttleDomainAfterRateLimit(getDomainForRipper(evt.ripper));
            }
            finalizeFailedHistoryEntry(evt.ripper);
            statusProgress.setValue(0);
            statusProgress.setVisible(false);
            openButton.setVisible(false);
            pack();
            statusWithColor("Error: " + msg.getObject(), Color.RED);
            removeActiveRipperEntry(evt.ripper);
            scheduleRipRetryIfTransient(evt.ripper, msg.getObject());
            break;

        case RATE_LIMITED:
            if (LOGGER.isEnabled(Level.WARN)) {
                appendLog((String) msg.getObject(), Color.ORANGE);
            }
            throttleDomainAfterRateLimit(getDomainForRipper(evt.ripper));
            refreshActivePanel();
            break;

        case RIP_CIRCUIT_BREAK:
            if (LOGGER.isEnabled(Level.WARN)) {
                appendLog((String) msg.getObject(), Color.ORANGE);
            }
            statusWithColor((String) msg.getObject(), Color.ORANGE);
            if (looksLikeRateLimit(msg.getObject())) {
                throttleDomainAfterRateLimit(getDomainForRipper(evt.ripper));
            }
            refreshActivePanel();
            break;

        case RIP_COMPLETE:
            RipStatusComplete rsc = (RipStatusComplete) msg.getObject();
            String url = normalizeQueueUrl(evt.ripper.getURL().toExternalForm());
            ripRetryAttempts.remove(url);
            HistoryEntry entry;
            if (HISTORY.containsURL(url)) {
                entry = HISTORY.getEntryByURL(url);
                // Keep empty rips in history as 0/0 so failed or no-op runs remain visible.
                entry.latestCount = rsc.count;
                entry.count += rsc.count;
                entry.timesDownloaded += 1;
                entry.skipped = false;
                entry.failed = false;
                entry.modifiedDate = new Date();
                HISTORY.moveToBottom(entry);
                if (entry.dir == null || entry.dir.isEmpty()) {
                    entry.dir = historyDirectory(evt.ripper);
                }
            } else {
                entry = new HistoryEntry();
                entry.url = url;
                entry.dir = historyDirectory(evt.ripper);
                entry.latestCount = rsc.count;
                entry.count = rsc.count;
                entry.timesDownloaded = 1;
                entry.skipped = false;
                entry.failed = false;
                try {
                    entry.title = evt.ripper.getAlbumTitle(evt.ripper.getURL());
                } catch (MalformedURLException | URISyntaxException e) {
                    LOGGER.warn(e.getMessage());
                }
                HISTORY.add(entry);
            }
            historyTableModel.fireTableDataChanged();
            refreshQueueHistoryColumns();
            applyHistoryFilter();
            if (configPlaySound.isSelected()) {
                Utils.playSound("camera.wav");
            }
            saveHistory();
            writeApprovedMarker(evt.ripper.getWorkingDir(), evt.ripper.isQueueForced(), rsc.count);
            stopButton.setEnabled(false);
            pauseButton.setEnabled(false);
            statusProgress.setValue(0);
            statusProgress.setVisible(false);
            openButton.setVisible(true);
            Path f = rsc.dir;
            String prettyFile = Utils.shortenPath(f);
            openButton.setText(Utils.getLocalizedString("open") + " " + prettyFile);
            mainFrame.setTitle("RipMe v" + UpdateUtils.getThisJarVersion());
            try {
                Image folderIcon = ImageIO.read(getClass().getClassLoader().getResource("folder.png"));
                openButton.setIcon(new ImageIcon(folderIcon));
            } catch (Exception e) {
                LOGGER.warn(e.getMessage());
            }
            /*
             * content key %path% the path to the album folder %url% is the album url
             *
             *
             */
            if (Utils.getConfigBoolean("enable.finish.command", false)) {
                try {
                    String cmdStr = Utils.getConfigString("finish.command", "ls");
                    cmdStr = cmdStr.replaceAll("%url%", url);
                    cmdStr = cmdStr.replaceAll("%path%", f.toAbsolutePath().toString());
                    // java dropped the exec string executor, as the string is only split very trivial.
                    // do the same at the moment, and split, to get rid of java-21 deprecation warning.
                    String[] commandToRun = cmdStr.split(" ");
                    LOGGER.info("RUnning command " + commandToRun);
                    Process proc = Runtime.getRuntime().exec(commandToRun);
                    BufferedReader stdInput = new BufferedReader(new InputStreamReader(proc.getInputStream()));

                    BufferedReader stdError = new BufferedReader(new InputStreamReader(proc.getErrorStream()));

                    // read the output from the command
                    LOGGER.info("Command output:\n");
                    String s = null;
                    while ((s = stdInput.readLine()) != null) {
                        LOGGER.info(s);
                    }

                    // read any errors from the attempted command
                    LOGGER.error("Command error:\n");
                    while ((s = stdError.readLine()) != null) {
                        System.out.println(s);
                    }
                } catch (IOException e) {
                    LOGGER.error("Was unable to run command \"" + Utils.getConfigString("finish.command", "ls"));
                    LOGGER.error(e.getStackTrace());
                }
            }
            appendLog("Rip complete, saved to " + f, Color.GREEN);
            openButton.setActionCommand(f.toString());
            openButton.addActionListener(event -> {
                try {
                    Desktop.getDesktop().open(new File(event.getActionCommand()));
                } catch (Exception e) {
                    LOGGER.error(e);
                }
            });
            pack();
            removeActiveRipperEntry(evt.ripper);
            break;
        case COMPLETED_BYTES:
            // Update completed bytes
            break;
        case TOTAL_BYTES:
            // Update total bytes
            break;
        case NO_ALBUM_OR_USER:
            if (LOGGER.isEnabled(Level.ERROR)) {
                appendLog((String) msg.getObject(), Color.RED);
            }
            finalizeFailedHistoryEntry(evt.ripper);
            statusProgress.setValue(0);
            statusProgress.setVisible(false);
            openButton.setVisible(false);
            pack();
            statusWithColor("Error: " + msg.getObject(), Color.RED);
            removeActiveRipperEntry(evt.ripper);
            break;
        }
    }

    /**
     * Keeps a history row for a rip that errored out. The row records however many files the rip
     * did manage to download before failing, so a partially successful rip is never reported as
     * "failed, 0 downloaded" while its files sit on disk.
     */
    private void finalizeFailedHistoryEntry(AbstractRipper ripper) {
        String url = normalizeQueueUrl(ripper.getURL().toExternalForm());
        int downloaded = Math.max(0, ripper.getDownloadedCount());
        HistoryEntry entry;
        if (HISTORY.containsURL(url)) {
            entry = HISTORY.getEntryByURL(url);
            entry.latestCount = downloaded;
            entry.count += downloaded;
            entry.timesDownloaded += 1;
            entry.skipped = false;
            entry.failed = true;
            entry.modifiedDate = new Date();
            if (entry.dir == null || entry.dir.isEmpty()) {
                entry.dir = historyDirectory(ripper);
            }
            HISTORY.moveToBottom(entry);
        } else {
            entry = new HistoryEntry();
            entry.url = url;
            entry.dir = historyDirectory(ripper);
            entry.latestCount = downloaded;
            entry.count = downloaded;
            entry.timesDownloaded = 1;
            entry.skipped = false;
            entry.failed = true;
            entry.startDate = new Date();
            entry.modifiedDate = new Date();
            HISTORY.add(entry);
        }
        historyTableModel.fireTableDataChanged();
        refreshQueueHistoryColumns();
        applyHistoryFilter();
        saveHistory();
        writeApprovedMarker(ripper.getWorkingDir(), ripper.isQueueForced(), downloaded);
    }

    /**
     * Empty marker for downstream automation. Written only after the download count is recorded,
     * so {@code .approved} is not included in the history totals.
     *
     * @return {@code true} when a forced rip downloaded enough files for the marker to exist
     */
    static boolean writeApprovedMarker(File workingDir, boolean queueForced, int downloadedCount) {
        if (!queueForced || downloadedCount < APPROVED_MARKER_MIN_DOWNLOADS || workingDir == null) {
            return false;
        }
        Path marker = workingDir.toPath().resolve(APPROVED_MARKER_FILENAME);
        try {
            if (!Files.exists(marker)) {
                Files.createFile(marker);
            }
            return true;
        } catch (IOException e) {
            LOGGER.warn("Could not create {} in {}", APPROVED_MARKER_FILENAME, workingDir, e);
            return false;
        }
    }

    public void update(AbstractRipper ripper, RipStatusMessage message) {
        StatusEvent event = new StatusEvent(ripper, message);
        SwingUtilities.invokeLater(event);
    }

    public static void ripAlbumStatic(String url) {
        ripTextfield.setText(url.trim());
        ripButton.doClick();
    }

    private static boolean hasWindowPositionBug() {
        String osName = System.getProperty("os.name");
        // Java on Windows has a bug where if we try to manually set the position of the
        // Window,
        // javaw.exe will not close itself down when the application is closed.
        // Size can still be saved and restored on Windows via setSize().
        return osName == null || osName.startsWith("Windows");
    }

    private static boolean isWindowPersistenceEnabled() {
        return Utils.getConfigBoolean("window.position", true);
    }

    private static boolean isWindowPositionPersistenceEnabled() {
        return isWindowPersistenceEnabled() && !hasWindowPositionBug();
    }

    private static void saveWindowPosition(Frame frame) {
        if (!isWindowPersistenceEnabled()) {
            return;
        }

        int w = frame.getWidth();
        int h = frame.getHeight();
        Utils.setConfigInteger("window.w", w);
        Utils.setConfigInteger("window.h", h);

        if (isWindowPositionPersistenceEnabled()) {
            Point point;
            try {
                point = frame.getLocationOnScreen();
            } catch (Exception e) {
                e.printStackTrace();
                try {
                    point = frame.getLocation();
                } catch (Exception e2) {
                    e2.printStackTrace();
                    LOGGER.debug("Saved window size (w=" + w + ", h=" + h + ")");
                    return;
                }
            }
            int x = (int) point.getX();
            int y = (int) point.getY();
            Utils.setConfigInteger("window.x", x);
            Utils.setConfigInteger("window.y", y);
            LOGGER.debug("Saved window position (x=" + x + ", y=" + y + ", w=" + w + ", h=" + h + ")");
        } else {
            LOGGER.debug("Saved window size (w=" + w + ", h=" + h + ")");
        }
    }

    private static void restoreWindowPosition(Frame frame) {
        if (!isWindowPersistenceEnabled()) {
            mainFrame.setLocationRelativeTo(null); // default to middle of screen
            return;
        }

        try {
            int w = Utils.getConfigInteger("window.w", -1);
            int h = Utils.getConfigInteger("window.h", -1);
            if (w > 0 && h > 0) {
                frame.setSize(w, h);
            }

            if (isWindowPositionPersistenceEnabled()) {
                int x = Utils.getConfigInteger("window.x", -1);
                int y = Utils.getConfigInteger("window.y", -1);
                if (x < 0 || y < 0) {
                    LOGGER.debug("UNUSUAL: x or y was still less than 0 after reading config");
                    frame.setLocationRelativeTo(null);
                    return;
                }
                frame.setLocation(x, y);
            } else {
                frame.setLocationRelativeTo(null);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
