package telamin.fluxtion.audit.analyser.analyser.ui;

import telamin.fluxtion.audit.analyser.analyser.session.resume.ResumeEvents;
import telamin.fluxtion.audit.analyser.analyser.config.AppConfig;
import telamin.fluxtion.audit.analyser.analyser.config.ConfigStore;
import telamin.fluxtion.audit.analyser.analyser.core.Background;
import telamin.fluxtion.audit.analyser.analyser.core.ReleaseNotes;
import telamin.fluxtion.audit.analyser.analyser.export.RecordExporter;
import telamin.fluxtion.audit.analyser.analyser.filter.FilterState;
import telamin.fluxtion.audit.analyser.analyser.index.LogIndex;
import telamin.fluxtion.audit.analyser.analyser.model.LogRecord;
import telamin.fluxtion.audit.analyser.analyser.model.NodeLog;
import telamin.fluxtion.audit.analyser.analyser.io.S3Source;
import telamin.fluxtion.audit.analyser.analyser.parse.LogStore;
import telamin.fluxtion.audit.analyser.analyser.parse.LogStores;
import telamin.fluxtion.audit.analyser.analyser.source.SourceService;
import telamin.fluxtion.audit.analyser.analyser.template.TemplateArchive;
import telamin.fluxtion.audit.analyser.analyser.template.TemplateCatalogue;
import telamin.fluxtion.audit.analyser.analyser.config.ReferenceSet;
import telamin.fluxtion.audit.analyser.analyser.template.TemplateClient;

import javax.swing.*;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Dialog;
import java.awt.Window;
import java.awt.FlowLayout;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Application window (spec §8): a menu/toolbar, the log table over the detail viewer in a vertical
 * split, and a status bar. Loading happens on the background executor; the UI stays responsive.
 */
public final class MainFrame extends JFrame {

    private static final int MAX_DETAIL_RECORDS = 100;
    private static final int INFER_SCAN_LIMIT = 500;
    private static final String STRATEGY_PKG = "com.acme.marketmaker.strategy";

    private final ConfigStore configStore = new ConfigStore();
    private SessionRecoveryController recovery;
    private PendingRecovery pendingRecovery;
    private record PendingRecovery(long generation, long opId,
            telamin.fluxtion.audit.analyser.analyser.session.node.SessionRecovery.Plan plan,
            java.util.List<String> outcomes, java.util.function.Consumer<ResumeEvents.Outcome> completion) { }

    private final AppConfig config;
    /**
     * M19.5: one pinned public origin; downloaded content is extracted but never executed. Option 2: read only by the
     * starter effects' performers, and replaceable so a frame test puts a stub in (no network in a test).
     */
    StarterSource starterSource = StarterSource.playground();
    private final TemplateArchive templateArchive = new TemplateArchive();
    /** Option 2: what the starter performers read, by reference — the facts carry the references, never the words. */
    private final java.util.Map<Long, java.util.List<telamin.fluxtion.audit.analyser.analyser.template.Starters.Entry>>
            starterCatalogues = new java.util.LinkedHashMap<>();
    private final java.util.Map<Long, TemplateClient.Template> starterTemplates = new java.util.LinkedHashMap<>();
    private final java.util.Map<Long, TemplateClient.Download> starterDownloads = new java.util.LinkedHashMap<>();
    private final java.util.Map<Long, NewProjectDiscovery.Offer> starterOffers = new java.util.LinkedHashMap<>();
    private final java.util.Map<Long, java.util.List<String>> starterCommands = new java.util.LinkedHashMap<>();
    private long starterRefNext = 1;
    private long starterMenuRequest;
    /** Option 2 test seams: the review row's folder chooser and the combined review. */
    java.util.function.Supplier<Path> starterFolderChooser = this::chooseStarterFolderDialog;
    java.util.function.Function<StarterReviewDialog.Data, StarterReviewDialog.Answer> starterReviewAsk =
            data -> StarterReviewDialog.show(this, data);

    private javax.swing.Timer projectOutputsTimer;
    private long projectOutputsTimerWatch;
    private final java.util.Map<String, Long> projectOutputRefs = new java.util.LinkedHashMap<>();
    private final ProjectOutputsPanel projectOutputsPanel = new ProjectOutputsPanel(answer -> session().post(answer));
    /** #177: the open profile changed on disk — the session's offer, as a banner. */
    final ProjectProfileBanner profileBanner = new ProjectProfileBanner(answer -> session().post(answer));

    private final LogTablePanel tablePanel = new LogTablePanel();
    /** The start page uses the whole workspace; an open investigation uses the split view. */
    private final java.awt.CardLayout workspaceLayout = new java.awt.CardLayout();
    private final JPanel workspaceCards = new JPanel(workspaceLayout);
    private JPanel workspaceChrome;
    private JPanel workspaceStatusBar;
    private StartPanel startPanel;
    private final DetailPanel detailPanel = new DetailPanel();
    private final EventFilterPanel eventFilterPanel = new EventFilterPanel();
    private final SummaryPanel summaryPanel = new SummaryPanel();
    private final SourcePanel sourcePanel = new SourcePanel();
    private telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace designWorkspace;
    private Timer designFollowTimer;
    private boolean designReadPending;
    private final java.util.List<String> designWentOut = new java.util.ArrayList<>();
    private final java.util.Map<String, String> designSpotlightRevisions = new java.util.HashMap<>();
    private final SourceService sourceService = new SourceService();
    // OA-1/OA-2 (spec-onboard-assistant-journeys.md): ONE assistant surface, rendered from the session's assistantLoop
    // decision; its words live in the transcript, never in the session. The dock is the side tab's slot for it.
    private final telamin.fluxtion.audit.analyser.analyser.assistant.AssistantTranscript assistantTranscript = new telamin.fluxtion.audit.analyser.analyser.assistant.AssistantTranscript();
    private final AssistantPanel assistantPanel = new AssistantPanel(assistantTranscript);
    private final JPanel assistantDock = new JPanel(new BorderLayout());
    private telamin.fluxtion.audit.analyser.analyser.assistant.AssistantAdapter assistantAdapter;
    /** The provider transport. A test replaces it to point the REAL adapter at a local fake server. */
    telamin.fluxtion.audit.analyser.analyser.assistant.AssistantAdapter.ClientFactory assistantClients = telamin.fluxtion.audit.analyser.analyser.assistant.AssistantAdapter.PROVIDERS;
    /** The last send the panel reported, so its draft is cleared once the session ACCEPTS it — and only then. */
    private long assistantSendRequest;
    private long assistantDraftCleared;
    /** The live REST endpoint, for Copy prompt's hand-off to an external client; null when the transport is off. */
    private String restUrl, restToken;
    // M74 (spec-claude-code-provider.md): the local agent. localAgentSession decides; LocalAgentAdapter performs (it
    // touches no Swing); this panel renders the snapshot. Its words live in the bounded store, never in the session.
    private final telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentTranscript localAgentStore =
            new telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentTranscript();
    /** M74 UX: Claude Code's part of the ONE assistant panel — it renders into that panel's transcript and composer. */
    private final LocalAgentPanel localAgentPanel = new LocalAgentPanel(localAgentStore, assistantPanel.surface());
    // M74 P2: the start page's own words (the box, a flow's results), by reference — never in a fact
    private final java.util.LinkedHashMap<Long, String> startPageWords = new java.util.LinkedHashMap<>();
    /** Dropped prompt packs, by reference — SESSION ONLY: never written to the config, a profile, a share or a bundle. */
    private final java.util.LinkedHashMap<Long, telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Pack> promptPacks =
            new java.util.LinkedHashMap<>();
    private long promptPackNext = 1;
    private long startPageWordNext = 1;
    private long startPageRequest;
    /** The press whose flow is still running (S3's bundle, S5's log), and what it waits for. */
    private long startFlowRequest;
    private String startFlowEntry;
    private long startFlowGeneration;
    private String startFlowBundle;
    /** The toolbar's Ask button: built from the registry, enabled by the selection. */
    private JButton askToolButton;
    /** M74 (R6): the words and folders facts name by reference — resolved here when an effect is performed or rendered. */
    private final telamin.fluxtion.audit.analyser.analyser.session.FactRefs factRefs =
            new telamin.fluxtion.audit.analyser.analyser.session.FactRefs();
    /** The hosted bridge's per-generation credentials; the action server maps them, the adapter mints and revokes. */
    private final telamin.fluxtion.audit.analyser.analyser.net.HostedCredentials hostedCredentials =
            new telamin.fluxtion.audit.analyser.analyser.net.HostedCredentials();
    /** Review M6: hosted admission is asked of the session, on its thread; this correlates a call with the verdict. */
    private final telamin.fluxtion.audit.analyser.analyser.assistant.localagent.HostedAdmission hostedAdmission =
            new telamin.fluxtion.audit.analyser.analyser.assistant.localagent.HostedAdmission(
                    fact -> SwingUtilities.invokeLater(() -> { if (this.session != null) session().post(fact); }),
                    telamin.fluxtion.audit.analyser.analyser.assistant.localagent.HostedAdmission.DEFAULT_TIMEOUT_MS);
    /** Review M8: the folder each open confirmation dialog named, by request — what a yes records. */
    private final java.util.Map<Long, FolderAsked> localAgentFolderAsked = new java.util.HashMap<>();

    /** What a folder dialog showed: the real folder, and for the full posture the digest of the files it named. */
    private record FolderAsked(String real, String fullDigest) {
    }
    private telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentAdapter localAgentAdapter;
    /** The process launcher. A test could replace it; the application uses the one OS launcher. */
    /**
     * Test seam: how the window's close ends the process. A frame test replaces it, so the whole close sequence — and what
     * it removes, such as the REST endpoint file — runs in the test's JVM without exiting it.
     */
    java.util.function.IntConsumer exitProcess = code -> {
        step(Background::shutdown);              // the shared worker pool goes with the process, never before it
        System.exit(code);
    };

    telamin.fluxtion.audit.analyser.analyser.assistant.localagent.AgentProcess.Launcher localAgentLauncher =
            new telamin.fluxtion.audit.analyser.analyser.assistant.localagent.OsAgentLauncher();
    /** Test seam: what a spawn's child sees as its own environment — a real-process frame test isolates {@code PATH}
     * so {@code claude} can never resolve to the person's own installed CLI. Null: the real {@code System.getenv()}. */
    java.util.Map<String, String> localAgentEnvironmentForTest;
    private long localAgentRequest;
    private long localAgentSendRequest;
    private long localAgentDraftCleared;
    /** The analyser's own private, empty working directory for a session with no project (§4.3), made on first use. */
    private Path localAgentScratch;
    /** M74 P2b: the hosted propose calls' request counter, and the fetched example archives (never in a fact). */
    private long proposalRequest;
    private final java.util.Map<Long, byte[]> exampleBytes = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong exampleBytesRef = new java.util.concurrent.atomic.AtomicLong();
    private long exampleRequest;
    /** Read at each fetch, so a frame test can put a recording transport in (no network in a test). */
    telamin.fluxtion.audit.analyser.analyser.assistant.ExampleArchiveClient exampleClient =
            telamin.fluxtion.audit.analyser.analyser.assistant.ExampleArchiveClient.https();
    /**
     * The confirmation, replaceable so a frame test can answer it (the real one is a modal option pane, which a test
     * cannot drive — as {@link #walkNamePrompt}): the source, third-party, the suggested folder → the folder, or null.
     */
    ExampleConfirm exampleConfirm = (source, thirdParty, suggested) ->
            ExampleDownloadDialog.ask(this, source, thirdParty, suggested);
    /** The M73 project offer for an unpacked example; replaceable for the same reason. */
    java.util.function.Consumer<Path> exampleProjectOffer = this::createProjectAt;

    @FunctionalInterface
    interface ExampleConfirm {
        Path ask(telamin.fluxtion.audit.analyser.analyser.assistant.ExampleSource source, boolean thirdParty, Path suggested);
    }
    private final GraphTabs graphTabs = new GraphTabs();
    private ReportsPanel reportsPanel;   // constructed in the ctor once its collaborators exist
    private final TopologyPanel topologyPanel = new TopologyPanel();
    private final TimeRangeSlider timeSlider = new TimeRangeSlider();
    private final JComboBox<WindowSpan> windowCombo = new JComboBox<>(WindowSpan.ALL_OPTIONS);
    /** Chrome whose colours are derived from the theme, so they must be recomputed when it changes. */
    private JPanel filterBar;
    private NavRail navRail;
    /** Every live "Show flagged only" checkbox, kept in step — the menu's and any open popup's. */
    private final List<JCheckBoxMenuItem> flaggedOnlyToggles = new ArrayList<>();
    private final JScrollBar windowScroll = new JScrollBar(JScrollBar.HORIZONTAL, 0, 1000, 0, 1000);
    private boolean syncingWindow;      // guards the combo/scrollbar ↔ slider feedback loop
    private final HistoryComboBox searchField = UiText.plainCells(new HistoryComboBox());   // SF-2: pasted search terms
    /**
     * A column's name, drawn above it.
     *
     * <p>The layout grew into three columns and the owner named what they had become: CONTEXT (what
     * the system is), FACTS (what it did), CANVAS (what you make of it). Left to right that order is
     * causal — context explains the facts, and the facts are what the canvas may claim from. Saying
     * so on screen makes the boundary teachable instead of folklore, and gives each column an obvious
     * home for the state that belongs to it (owner, 2026-09-30).
     */
    private static JComponent columnHeading(String name, String what) {
        JLabel label = UiText.label(name.toUpperCase(java.util.Locale.ROOT));
        label.setFont(label.getFont().deriveFont(java.awt.Font.BOLD, label.getFont().getSize() - 1f));
        label.setForeground(UiTheme.mutedForeground());
        label.setToolTipText(UiText.tooltip(what));
        label.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
        return label;
    }

    /** The machine tier, under Context — see {@link MachinePanel}. */
    private MachinePanel machinePanel;
    /** Event types, on the Records row beside Search — see {@link #showEventTypes}. */
    private final javax.swing.JToggleButton eventTypesToggle = UiText.plain(new javax.swing.JToggleButton("Event types"));
    private final JLabel showingLabel = UiText.plain(new JLabel());
    /** Under the Records title: what each active filter hides, with its undo (renderRecordsView). */
    private final RecordsFilterBar hiddenLine = new RecordsFilterBar(RecordsFilterBar.Mode.HIDDEN_LINE, this::undoRecordsFilter);
    /** The generation whose Records view (store, filter, row filter) is installed and can be measured, or -1. */
    private long recordsViewGeneration = -1;
    /** The search text last rendered from the snapshot: the box is written only when THAT moves (see renderRecordsView). */
    private String searchRendered = "";
    private final JProgressBar progress = new JProgressBar();
    // SF-2: the status line names files, nodes, charts, walks and errors that echo them — shown as characters
    private final JLabel status = UiText.plain(new JLabel("Open a log — Audit log ▸ Open log… (or the toolbar), drag a file in, or Audit log ▸ Open log from S3…."));
    private final JMenu recentMenu = new JMenu("Open recent audit log");
    private final JMenu recentGraphmlMenu = new JMenu("Open recent GraphML");
    private final JMenu recentProjectsMenu = new JMenu("Open recent project");
    /** Enabled only with a project open — forking or closing nothing is not an action. */
    private final JMenuItem saveProjectAsItem = new JMenuItem("Save project as…");
    private final JMenuItem closeProjectItem = new JMenuItem("Close project");
    private final JMenuItem closeLogItem = new JMenuItem("Close log");
    private final JMenuItem closeGraphItem = new JMenuItem("Close graph");
    private final JMenuItem resetItem = new JMenuItem("Close log and topology");
    private telamin.fluxtion.audit.analyser.analyser.config.ProjectSession project;
    /**
     * Coalesces project writes. A profile is often a committed file, so a burst of graph tweaks should
     * be one diff hunk rather than fifteen — {@link ProjectSession} owns the semantics, this owns the
     * clock.
     */
    private javax.swing.Timer projectSaveDebounce;
    /** Whether opening a log should offer the project it sits in, and when to stay quiet (M20.3). */
    private final telamin.fluxtion.audit.analyser.analyser.config.ProjectAutoDetect projectDetect =
            new telamin.fluxtion.audit.analyser.analyser.config.ProjectAutoDetect();
    private JTabbedPane sideTabs;

    private LogStore store;
    private LogTableModel tableModel;
    private String logDisplayLocation;   // what the user opened (path or s3:// URI)
    private java.util.List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity> loadedLogIdentity = List.of();
    private String loadedLogFormat;
    private String logLocalPath;         // the local file the store actually reads (temp file for S3)
    private FilterState filter;
    private Timer searchDebounce;
    private List<LogRecord> selectedRecords = List.of();
    /** What the startup project load had to say, shown once the status bar exists; null when silent. */
    private final telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.LoadResult projectLoadNote;

    private final java.util.Set<Integer> flaggedRows = new java.util.HashSet<>();
    /**
     * What has been concluded about a flagged record, by model row: the note and any suggested fix.
     *
     * <p>One store, three readers — the table's note column, the callout painted on the topology, and the
     * exported report. Written in exactly one place (a flag), because the same sentence maintained in two
     * places is the same sentence until it isn't.
     */
    private final java.util.Map<Integer, telamin.fluxtion.audit.analyser.analyser.report.Finding> findings
            = new java.util.HashMap<>();
    private boolean flaggedOnly = false;
    /** The toolbar's Flagged only toggle, kept in step with the Records menu's (and an empty table's undo). */
    private JToggleButton flaggedOnlyButton;
    /** Guards the table ⇄ topology cursor loop: a selection we caused must not re-drive the cursor. */
    private boolean steppingSelection;

    // follow / tail mode (H8.7): poll a growing local file and append new records live
    private static final int FOLLOW_POLL_MS = 1000;
    private Timer followTimer;
    private String followPath;                       // local path being tailed, or null
    private JToggleButton followButton;              // toolbar toggle (kept in sync)
    private JCheckBoxMenuItem followMenuItem;        // Audit-log-menu toggle (kept in sync)

    // assistant actions (M10): the render executor + the opt-in localhost REST transport (slice 4)
    private ActionExecutor actionExecutor;
    private telamin.fluxtion.audit.analyser.analyser.net.ActionServer actionServer;
    private final String actionToken = java.util.UUID.randomUUID().toString();   // per-run nonce

    public MainFrame() {
        super("Fluxtion Audit Log Analyser");
        // A field diagnostic, off unless -Danalyser.mouseTrace is set: it answers where a mouse release went
        // when the records table is left auto-scrolling. Installed FIRST so it sees every event from startup,
        // and it never throws into startup. See MouseTrace.
        MouseTrace trace = MouseTrace.installIfRequested();
        if (trace != null) trace.watch(tablePanel.table());
        this.config = configStore.load();
        walksLastReported = java.util.List.copyOf(config.walks);   // the bulk diff starts from what is loaded, not from nothing
        // M20 — the session is built FIRST so it can snapshot the user's own settings before the
        // project overwrites them; then it applies the active project over the project-scoped
        // categories. A moved repository clears the pointer and says so; startup never fails on it.
        this.project = new telamin.fluxtion.audit.analyser.analyser.config.ProjectSession(
                config, new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare(),
                () -> projectSaveDebounce.restart());
        this.projectLoadNote = project.activateOnStartup();
        // 800ms: long enough that dragging a slider is one write, short enough that closing the laptop
        // straight after an edit still persists it
        this.projectSaveDebounce = new javax.swing.Timer(800, e -> flushProject());
        this.projectSaveDebounce.setRepeats(false);
        setIconImages(AppImages.icons());
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        // a quit that skips the window's close (the application menu's Quit on macOS, a SIGTERM) still removes the
        // endpoint file this process published; only a crash or a kill -9 leaves it, and readers check its pid
        telamin.fluxtion.audit.analyser.analyser.net.RestEndpointFile.removeOwnedOnJvmExit();
        buildMenu();
        buildLayout();
        installTablePopup();
        restoreBounds();
        wireSelection();
        sourcePanel.bind(sourceService);
        sourcePanel.setDesignNavigation(p -> actionControl.source(p), id -> {
            clearSpotlightHere();
            if (topologyPanel.hasNode(id)) { topologyPanel.selectNode(id); selectSideTab("topology"); }
            status.setText((topologyPanel.hasNode(id) ? "Node '" + id + "' matched by name" : "No node '" + id + "' in the open topology") + "; relationship to this run unverified");
        }, this::showDesignRecords);
        detailPanel.setDeclarationOpener(id -> actionControl.source(Map.of("bean", id)));
        topologyPanel.setDeclarationOpener(id -> actionControl.source(Map.of("bean", id)));
        sourcePanel.setLookupHint(this::sourceLookupHint);
        graphTabs.setTimeClickHandler(this::gotoNearestRecordByTime);
        graphTabs.setMarkerClickHandler(row -> tablePanel.selectModelRow(row));   // the marker IS the record
        graphTabs.setFlagRugSource(this::flagRugMap);                              // M32.6: the rug's seam
        // B-M20-3: graph edits (UI or verb) persist as they happen, to the ACTIVE tier — and every
        // profile write first captures the live tabs, so no flush can ever write a stale graph list.
        graphTabs.setSavedDefinitions(() -> config.savedGraphs);
        graphTabs.setRepairHandler(this::repairDuplicateCharts);   // the in-app way out of an ambiguous profile
        graphTabs.setChangeListener(this::onGraphsEdited);
        // 38ecc7f3: Close keeps a chart's definition, so removing one is an explicit act that must reach the
        // config before the change listener writes the merged list back
        graphTabs.setDeleteListener(name -> config.savedGraphs.removeIf(g -> g.name().equals(name)));
        // owner decision 2026-10-18: a deleted or replaced definition goes to the machine-local chart bin first, as a
        // deleted report or walk does — restorable by graph {restore} — and a restored one rejoins the saved list
        graphTabs.setChartBin(GraphTabs.binOver(() -> config));
        graphTabs.setRestoredListener(spec -> {
            config.savedGraphs.removeIf(g -> g.name().equals(spec.name()));
            config.savedGraphs.add(spec);
        });
        // f6e8d7e0: a chart's name is its identity in the profile, so the tabs must see the names of CLOSED
        // definitions too — otherwise a generated name or a rename lands on one and the merge overwrites it
        graphTabs.setKnownNames(() -> {
            java.util.Set<String> names = new java.util.LinkedHashSet<>();
            for (var g : config.savedGraphs) names.add(g.name());
            return names;
        });
        // and a rename must MOVE the stored definition, not orphan it under the old name
        graphTabs.setRenameListener((from, to) -> {
            for (int i = 0; i < config.savedGraphs.size(); i++) {
                if (config.savedGraphs.get(i).name().equals(from)) {
                    config.savedGraphs.set(i, config.savedGraphs.get(i).withName(to));
                    return;
                }
            }
        });
        project.setPreSave(this::syncOpenGraphsIntoConfig);
        // M27.3: named focuses live in the config's project tier; save/recall/delete persist like graphs
        topologyPanel.bindNamedFocuses(() -> config.namedFocuses, this::onGraphsEdited);
        topologyPanel.onFocusApplied(this::rememberFocus);
        topologyPanel.bindDefaultFocus(() -> config.defaultFocus, name -> {
            config.defaultFocus = name == null ? "" : name;      // project tier: rides the profile
            project.requestSave();
        });
        actionExecutor = new ActionExecutor(
                () -> store, () -> filter, graphTabs, tablePanel, this::flagRowsFromAction);
        actionControl = new AppControlAdapter();
        actionExecutor.bind(topologyPanel, actionControl);
        // #182: the first write into a project's own analyser-exchange/ made it — a fact for the session, posted on the EDT
        actionExecutor.onExchangeCreated(dir -> SwingUtilities.invokeLater(() -> {
            if (session != null) session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                    .ProjectExchangeCreated(telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(dir)));
        }));
        installSpotlight();                          // M64: the glass pane, and re-measuring on resize
        initialiseRecovery();
        refreshProjectPanel();                       // M37: state the empty session too
        refreshMcpIndicator();                       // D-AI9: and say whether an AI client reaches us
        startMcpIndicatorWatch();
        startProfileWatch();                         // #177: an edit to the open profile is seen, never overwritten
        // M44.2: the coverage verdict is the processor's. Lazily read, so the driver is not built
        // before the fields its adapter performs against exist.
        // M44.4b: read from the SNAPSHOT. The coverage verb runs on the socket thread, which used to read the processor's
        // live fields — and, since round 4, to invokeAndWait a refresh onto the EDT first. Follow now reports every
        // append as it lands, so the snapshot is current, immutable and safe to read here.
        // M68.5 (D-E6): at each record-reading request, off the EDT. Under Follow the poll decides (FollowIdentity), so
        // this observes only a log that is not being followed; what it sees reaches the session and the status line.
        actionExecutor.bindReadIdentity(this::observeReadIdentity);
        addWindowFocusListener(new java.awt.event.WindowAdapter() {
            @Override public void windowGainedFocus(java.awt.event.WindowEvent e) {
                observeReadIdentity();              // a person coming back to the window is the next observation
            }
            @Override public void windowLostFocus(java.awt.event.WindowEvent e) {
                // Cancel only when an owned modal blocks this frame. A non-modal focus change can
                // preserve the native drag; ending adjustment there would publish selection on every step.
                if (!blockedByOwnedModal(e.getOppositeWindow())) return;
                tablePanel.cancelMouseGesture();
                timeSlider.cancelMouseGesture();
            }
        });
        actionExecutor.bindSessionSnapshot(() -> {
            var driver = session;
            return driver == null ? null : driver.snapshot();
        });
        actionExecutor.bindIgnoredParameters(supplied -> {
            var driver = session();
            driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                    .OpenRequestReceived(driver.nextOpId(), supplied));
            return driver.processor().ignoredParameters.decision();
        });
        actionExecutor.bindExportPolicy(() -> config);   // B1: file-writing verbs are opt-in + confined
        actionExecutor.setReadGrants(this::sessionFileGrants);   // M29 D-F4: the chooser is the grant
        readerRegistry.loadPlugins(java.nio.file.Path.of(
                System.getProperty("user.home"), ".fluxtion-analyser", "plugins"));
        actionExecutor.setTimeOrderNote(() -> sessionSnapshot().timeOrder() == null
                || sessionSnapshot().timeOrder().isClean() ? null
                : "time order is violated in this log — time-anchored answers may be approximate; "
                        + "see 'context'.timeOrder");   // M30 D-R4
        installAssistant();                           // OA-1: the assistant's adapter and its surface
        // M19.7: `--rest` turns the transport on for this launch AND persists it, and says so — an
        // agent-enabled setting that survives is what the next human launch needs; the sin would be
        // persisting it silently, not persisting it
        firstRunAtStart = !configStore.exists();   // decided BEFORE the save below can create the file
        if (Boolean.getBoolean(telamin.fluxtion.audit.analyser.Main.REST_PROPERTY) && !config.assistantActionsRest) {
            config.assistantActionsRest = true;
            saveConfigQuietly();
            System.out.println("[analyser] --rest: External MCP/REST access turned on and saved (Settings ▸ "
                    + "Assistant ▸ External MCP/REST access); turn it off there if this machine should not offer it");
        }
        // review B5: the REST switch is a fact; actionListener decides. The session is built lazily, so the start-up
        // report is made once construction has finished — building it (postStartupFacts) reports the switch, and the
        // explicit report covers a session that already existed (the node ignores a repeat)
        SwingUtilities.invokeLater(() -> {
            session();
            reportRestSwitch();
        });
        detailPanel.setInstanceSourceOpener(this::openNodeSource);
        detailPanel.setEventHandlerOpener(rec -> {
            sourcePanel.showDispatchFor(rec);              // scroll the EP to the record's handler method
            if (sideTabs != null) sideTabs.setSelectedComponent(sourcePanel);
        });
        detailPanel.setExplainAction(() -> askSingle(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.DETAIL_BUTTON));
        // one GraphTargets, shared: the detail viewer and the topology plot through the same path, so a
        // series added from either lands on the same graph in the same way (M21.5)
        DetailPanel.GraphTargets graphTargets = new DetailPanel.GraphTargets() {
            @Override public String currentName() { return graphTabs.selectedGraphName(); }
            @Override public java.util.List<String> names() { return graphTabs.graphNames(); }
            @Override public void addSeries(String graphName, String instanceId, String key) {
                graphTabs.addSeriesTo(graphName,
                        new telamin.fluxtion.audit.analyser.analyser.graph.GraphKey(instanceId, key));
                sideTabs.setSelectedComponent(graphTabs);   // show the plot the series landed on
            }
        };
        detailPanel.setGraphTargets(graphTargets);
        topologyPanel.setGraphTargets(graphTargets);
        topologyPanel.setInstanceSourceOpener(this::openNodeSource);
        topologyPanel.setFilterAction(this::filterToInstance);
        // node tooltips pick up the class javadoc when a source root reaches the class
        topologyPanel.setSourceResolver(sourceService::sourceForFqn);
        // one place remembers a loaded topology, whichever entry point loaded it
        topologyPanel.onTopologyLoaded(f -> {
            rememberGraphml(f); compareGraphCopies(f);
            if (store == null) publishPairing();      // §I1: a graph opened with no log says it was not compared
            refreshProjectPanel();
        });
        topologyPanel.onGraphChanged(this::reportGraphToSession);   // M44.4a: every graph change, one entrance
        // the topology gets its own source viewer, sharing this service — so navigating from the graph
        // keeps the graph on screen instead of switching to the sibling Source tab
        topologyPanel.bindSource(sourceService);
        sourcePanel.onSourceViewChanged(this::sourceViewportChanged);
        topologyPanel.sourceViewer().onSourceViewChanged(this::sourceViewportChanged);
        topologyPanel.setDisplayPrefs(config.topologySpacingPercent, config.topologyTextSize);
        topologyPanel.setSavedView(config.topologyZoom, config.topologyPanX, config.topologyPanY,
                config.topologyOrientation);
        topologyPanel.setSourceSync(config.topologySyncSource);
        topologyPanel.onDisplayPrefsChanged(() -> {
            config.topologySpacingPercent = topologyPanel.spacingPercent();
            config.topologyTextSize = topologyPanel.textSize();
            config.topologyZoom = topologyPanel.zoom();
            config.topologyPanX = topologyPanel.panX();
            config.topologyPanY = topologyPanel.panY();
            config.topologyOrientation = topologyPanel.orientationName();
            config.topologySyncSource = topologyPanel.isSourceSyncOn();
            saveConfigQuietly();
        });
        // stepping walks the FILTERED sequence, so it honours the shared filter like every other view
        topologyPanel.setRecordSource(new telamin.fluxtion.audit.analyser.analyser.topology.StepCursor.RecordSource() {
            @Override public int size() {
                return store == null ? 0 : tablePanel.visibleRowCount();
            }

            @Override public LogRecord record(int index) {
                int modelRow = tablePanel.modelRowAt(index);
                return store == null || modelRow < 0 ? null : store.record(modelRow);
            }

            @Override public int originalRecordIndex(int viewIndex) {
                return store == null ? -1 : tablePanel.modelRowAt(viewIndex);
            }
        });
        // cursor rolled into another record → move the table selection to match
        topologyPanel.onRecordChanged(filteredIndex -> {
            int modelRow = tablePanel.modelRowAt(filteredIndex);
            if (modelRow >= 0) {
                steppingSelection = true;
                try {
                    tablePanel.selectModelRow(modelRow);
                } finally {
                    steppingSelection = false;
                }
            }
        });
        // cursor moved within a record → highlight that row in the detail viewer
        topologyPanel.onRowChanged(detailPanel::highlightNodeLog);
        tablePanel.setFlagTester(flaggedRows::contains);
        tablePanel.setFlagToggle(this::toggleFlags);
        tablePanel.setNoteProvider(row -> {
            var f = findings.get(row);
            return f == null ? null : f.tableText();
        });
        // the callout on the graph is the same finding as the note in the table, resolved through the
        // table's own view→model mapping so stepping and filtering cannot pull them apart
        topologyPanel.setFindingProvider(filteredIndex -> {
            int modelRow = tablePanel.modelRowAt(filteredIndex);
            return modelRow < 0 ? null : findings.get(modelRow);
        });
        // said after the status bar exists, and only when there is something to say: a project that
        // loaded, or a pointer that was stale and has been cleared
        updateProjectMenuState();
        setTitleForProject();
        if (projectLoadNote != null) {
            status.setText(projectLoadNote.message());
        }
        // A project restored at startup has to be APPLIED, not merely loaded. activateOnStartup swaps
        // its settings into the config before the UI exists, and nothing afterwards ran the config
        // funnel -- so the source service kept the roots it was born with (none), and a restored
        // project came up with every processor reading "source not found" and an empty Source tab
        // while the Project panel listed all twelve roots. Reproduced in the running app and pinned by
        // BundleProvenanceFrameTest#aRestoredProjectHasItsSourceInForce (found in use, 2026-09-30).
        // `true`: a restore is not a person editing settings, and must not be reported as their choice.
        if (project.hasProject()) {
            // `startingUp`: the apply must not enter the SAVE half of the funnel. Launching the app is
            // not an edit, and without this the first launch after this ships puts an unrequested diff
            // into everyone's committed profile -- a profileNonce, the maven defaults and eight
            // *.count=0 lines (review, 2026-09-30).
            startingUp = true;
            try {
                applyProjectSettings(true);
            } finally {
                startingUp = false;
            }
            // ...and ASK, the same as any other way a project comes into force -- the offer hangs off
            // ProfileApplied, which startup never raises. NOT from here though: offerToReopen can start
            // a log load, and a load completing against a half-built frame is how an uncaught NPE
            // reached the EDT in CI (summaryPanel null inside applyLoaded). It waits for the window.
            offerWhenShown = true;
        }
        installGlobalKeys();
        installFileDrop();
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { onExit(); }
            @Override public void windowActivated(WindowEvent e) { refreshProjectPanel(); }
            // windowOPENED, not activated: it fires once, when the window is first made visible, and
            // does not depend on the desktop giving it focus -- which a window under a test display
            // may never get. Either way it is after construction, which is the point: offerToReopen
            // can start a log load, and a load completing against a half-built frame is how an
            // uncaught NPE reached the EDT in CI.
            @Override public void windowOpened(WindowEvent e) {
                if (offerWhenShown) {
                    offerWhenShown = false;
                    SwingUtilities.invokeLater(MainFrame.this::offerToReopen);
                }
            }
        });
    }

    /**
     * The left edge: a {@link NavRail} plus whatever it is currently showing. The event-type checklist
     * starts docked (it is the app's main filter) but can be collapsed to the rail, and the state
     * persists — a window that forgets its layout every launch teaches people not to adjust it.
     */
    private JPanel buildWestRail() {
        NavRail rail = new NavRail();
        this.navRail = rail;
        JPanel west = new JPanel(new BorderLayout());
        this.westColumn = west;

        eventFilterPanel.setVisible(!config.eventFilterCollapsed);
        // M37: what is in force — the Project panel, stacked under Event types (owner decision 2). It is a
        // rendering of `context` (D-L1); refreshProjectPanel() is the only writer.
        // Chart lifecycle: the adapter is ProjectRevealer, named and testable. As an anonymous class here, gutting
        // its reveal methods to { } left the whole suite green — the panel test stops at the Navigator.
        projectPanel = new ProjectPanel(new ProjectRevealer(new ProjectRevealer.Surface() {
            // MainFrame.this, not selectTab(title) — inside this Surface that name is THIS method
            @Override public void selectTab(String title) { MainFrame.this.selectTab(title); }
            @Override public void openSettings(String page) {
                openSettings(page, null);
            }
            @Override public void openSettings(String page, String highlight) {
                ConfigPanel.show(MainFrame.this, config, MainFrame.this::onConfigChanged,
                        MainFrame.this::readerSummaries, page, settingsStartDir(), highlight);
            }
            @Override public void removeSourceRoot(String path) {
                MainFrame.this.removeSourceRoot(path);
            }
            @Override public void openProcessorSource(String fqn) {
                MainFrame.this.openProcessorSource(fqn);
            }
            @Override public void setActiveProcessor(String fqn) {
                var r = actionControl.selectProcessor(fqn);
                sayToStatus(r.ok() ? "Active event processor is now " + fqn : r.error());
                refreshProjectPanel();
            }
            @Override public void removeProcessor(String fqn) {
                MainFrame.this.removeProcessor(fqn);
            }
            // the tab selection lives in ProjectRevealer now; this Surface only does the frame's part
            @Override public void selectReport(String name) {
                if (reportsPanel != null) reportsPanel.select(name);
            }
            @Override public boolean openSaved(telamin.fluxtion.audit.analyser.analyser.config.GraphSpec spec) {
                return graphTabs.openSaved(spec);
            }
            @Override public boolean selectGraph(String name) { return graphTabs.selectGraph(name); }
            @Override public String definitionRefusal() { return graphTabs.definitionRefusal(); }
            @Override public void say(String message) { sayToStatus(message); }
        }, () -> config.savedGraphs));
        projectPanel.setVisible(!config.projectPanelCollapsed);
        projectRailToggle = rail.addToggle("Project", !config.projectPanelCollapsed, showing -> {
            projectPanel.setVisible(showing);
            config.projectPanelCollapsed = !showing;
            saveConfigQuietly();
            layoutWest(west);
        });
        machinePanel = new MachinePanel();
        machinePanel.onClearWorkingCopies(this::clearUnusedWorkingCopies);
        machinePanel.setVisible(!config.machinePanelCollapsed);
        rail.addToggle("Private settings", !config.machinePanelCollapsed, showing -> {
            machinePanel.setVisible(showing);
            config.machinePanelCollapsed = !showing;
            saveConfigQuietly();
            layoutWest(west);
        });
        rail.addGap();

        west.add(rail, BorderLayout.WEST);
        layoutWest(west);
        return west;
    }

    /** The root every project pointer resolves against — the open project's directory — or null with none open. */
    private Path projectRootForPointers() {
        return project.hasProject()
                ? telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile()) : null;
    }

    /** M38.2: the glossary pointer as context reports it — path, where it lands, whether it exists, its text. */
    private Map<String, Object> vocabularyForContext() {
        Map<String, Object> v = new java.util.LinkedHashMap<>();
        if (config.vocabularyPath == null || config.vocabularyPath.isBlank()) return v;
        Path root = project.hasProject()
                ? telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile()) : null;
        v.put("path", config.vocabularyPath);
        // M68.5 (acceptance 8): resolved and diagnosed — a failure names the root tried and where it landed
        var pointer = telamin.fluxtion.audit.analyser.analyser.config.Runbooks.resolution(root, config.vocabularyPath);
        if (pointer.root() != null) v.put("root", pointer.root());
        if (pointer.problem() != null) v.put("problem", pointer.problem());
        Path abs = pointer.resolved();
        if (abs == null) v.put("exists", false);
        if (abs != null) {
            v.put("resolved", abs.toString());
            boolean exists = pointer.exists();
            v.put("exists", exists);
            if (exists) {
                String text = vocabularyText();
                if (text != null) {
                    v.put("text", text.length() > telamin.fluxtion.audit.analyser.analyser.llm.PromptBuilder.MAX_VOCABULARY_CHARS
                            ? text.substring(0, telamin.fluxtion.audit.analyser.analyser.llm.PromptBuilder.MAX_VOCABULARY_CHARS) : text);
                    if (text.length() > telamin.fluxtion.audit.analyser.analyser.llm.PromptBuilder.MAX_VOCABULARY_CHARS) v.put("truncated", true);
                }
            }
        }
        v.put("from", project.hasProject() ? "project" : "own settings");
        return v;
    }

    /** The glossary file's text, or null when there is no pointer, no project root, or no file. */
    private String vocabularyText() {
        if (config.vocabularyPath == null || config.vocabularyPath.isBlank() || !project.hasProject()) return null;
        Path abs = telamin.fluxtion.audit.analyser.analyser.config.Runbooks.resolve(
                telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile()), config.vocabularyPath);
        try {
            return abs != null && java.nio.file.Files.isRegularFile(abs) ? java.nio.file.Files.readString(abs) : null;
        } catch (java.io.IOException | RuntimeException e) {
            return null;                    // a glossary that cannot be read is absent, and the panel says "NOT found"
        }
    }

    /** M38.1: each pointer with where it lands on THIS machine and whether the file is there. */
    private List<Map<String, Object>> runbooksForContext() {
        List<Map<String, Object>> rbs = new ArrayList<>();
        Path root = project.hasProject()
                ? telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile()) : null;
        config.runbooks.forEach((name, ptr) -> {
            String rel = ptr.path();
            Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("name", name);
            one.put("path", rel);
            // M43.2 (D-AI5): the DECLARED description, so a model can choose which runbook is relevant
            // without opening every file. Served from the profile, never read from the file — a pointer
            // whose file changes must not silently change what context says.
            if (ptr.description() != null) one.put("description", ptr.description());
            // M68.5 (acceptance 8): a pointer that fails names the root that was tried, and why it failed
            var pointer = telamin.fluxtion.audit.analyser.analyser.config.Runbooks.resolution(root, rel);
            if (pointer.root() != null) one.put("root", pointer.root());
            if (pointer.resolved() != null) one.put("resolved", pointer.resolved().toString());
            one.put("exists", pointer.exists());
            if (pointer.problem() != null) one.put("problem", pointer.problem());
            one.put("from", project.hasProject() ? "project" : "own settings");
            one.put("note", "a pointer — read the file from the repository; the analyser stores no instructions and executes nothing");
            rbs.add(one);
        });
        return rbs;
    }

    /**
     * D-AI9 — the AI status light. It answers one question: would an AI client asking right now reach
     * THIS window? Not "is a client connected" — that is a different fact, needs a probe, and is true
     * only at the instant it is measured, so it lives in the setup dialog instead.
     */
    private final JLabel mcpLight = UiText.plain(new JLabel());

    private boolean blockedByOwnedModal(Window opposite) {
        boolean modal = false;
        for (Window w = opposite; w != null && w != this; w = w.getOwner()) {
            if (w instanceof Dialog d && d.isModal()) modal = true;
            if (w.getOwner() == this) return modal;
        }
        return false;
    }

    /**
     * Keep the light honest about a fact that changes WITHOUT this window doing anything.
     *
     * <p>Found by tools/verify-m43.py, which started a second analyser under the same home and watched
     * the endpoint file change owner: the newcomer takes the endpoint, so the FIRST window silently
     * stops being the one an AI client reaches. Its light said "MCP ready" throughout, because until now
     * it only refreshed at startup, on a theme switch and on the transport toggle — none of which happen
     * when another process takes over.
     *
     * <p>That is the precise state D-AI9 exists to reveal ("MCP elsewhere"), so a light that cannot
     * notice it is worse than no light: it actively asserts the wrong thing. A poll is the right shape
     * here because nothing notifies us — the cost is one small file read and a pid compare, and the
     * window-activation hook means the common case (you come back to this window) is already correct
     * before the timer fires.
     */
    private void startMcpIndicatorWatch() {
        mcpIndicatorTimer = new javax.swing.Timer(5000, e -> refreshMcpIndicator());
        mcpIndicatorTimer.setRepeats(true);
        mcpIndicatorTimer.start();
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowActivated(java.awt.event.WindowEvent e) {
                refreshMcpIndicator();   // returning to this window is exactly when you need the truth
            }
        });
    }

    /**
     * #177: observe the open project's profile file the way a loaded log is observed (M68's {@code FileObservation}:
     * size, modification time, file identity). When that moves, the content digest is read and REPORTED with the
     * digest this session last read or wrote; {@code profileOnDisk} decides whether it is a change, and offers the
     * person the choice. Nothing here reloads or writes. A poll, because nothing notifies us of another writer.
     */
    private void startProfileWatch() {
        profileWatchTimer = new javax.swing.Timer(1500, e -> {
            // a disposed window observes nothing: its project may be gone, and nobody is there to answer an offer
            if (!isDisplayable()) { profileWatchTimer.stop(); return; }
            observeProfile(false);
        });
        profileWatchTimer.setRepeats(true);
        profileWatchTimer.start();
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowActivated(java.awt.event.WindowEvent e) {
                observeProfile(false);   // back from the editor that changed it: say so now, not in 1.5 s
            }
        });
    }

    private javax.swing.Timer profileWatchTimer;
    /** #177: the settings before and after the last reload this session performed — for the reload's echo. */
    private Object[] lastProfileReplaced;
    /**
     * Follow-up to #198: the last reload's profile key and the digests of what the derived views were worked out from,
     * before and after ({@link #settingsBasis()}), for the session's {@code DescribeSettingsReplacementEffect}.
     */
    private String[] lastReplacedBasis;

    /**
     * What the project's derived views are worked out from, as digests (never paths): the source roots Design discovery
     * scans, and the configured log folders the output watch observes, resolved as {@link #observeProjectOutputs} does.
     */
    private String[] settingsBasis() {
        Path root = projectRoot();
        StringBuilder folders = new StringBuilder();
        for (var environment : config.environments) {
            if (environment.logDir() == null) continue;
            Path dir = root == null ? null : telamin.fluxtion.audit.analyser.analyser.config.Runbooks.resolve(root, environment.logDir());
            folders.append(dir == null ? environment.logDir() : dir.toString()).append('\n');
        }
        return new String[]{
                telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(String.join("\n", effectiveSourceRoots())),
                telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(folders.toString())};
    }
    /** The profile file's metadata when last observed, and which file it was. */
    private Map<String, Object> profileObservation;

    /** Report the open profile's on-disk content when its metadata moved, or always when a save was refused. */
    void observeProfile(boolean saveRefused) {
        if (session == null || !project.hasProject()) {
            profileObservation = null;
            return;
        }
        Path file = project.activeFile();
        var now = telamin.fluxtion.audit.analyser.analyser.core.FileObservation.capture(file);
        if (!saveRefused && now.equals(profileObservation)) return;
        // a removed profile is not an edit to reload from; a save over it is still refused and reported (saveRefused)
        if (!saveRefused && now.containsKey("problem")) { profileObservation = now; return; }
        profileObservation = now;
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileObserved(
                telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.identityKey(file), telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.contentDigestOf(file),
                project.baselineDigest(), saveRefused));
    }

    /**
     * #177: the offer's chooser, or null for the real dialog — the same seam as {@link #reopenChooser}, so a frame test
     * answers it without a window. Given the node's sentence, returns the person's answer.
     */
    static volatile java.util.function.Function<String,
            telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileChoice> profileReloadChooser;

    /**
     * #177: a test's answer to the offer. The person answers on the banner ({@link ProjectProfileBanner}), which renders
     * the session's decision; with a chooser installed, the answer is posted at once instead.
     */
    private void presentProfileOffer(String profileKey, String reason) {
        var chooser = profileReloadChooser;
        if (chooser != null) postProfileChoice(profileKey, chooser.apply(reason), "person");
    }

    /**
     * #177: leaving the project set the window's unsaved edits aside — report it as a fact (the file's {@code …/name}),
     * and the session says where. Called after every path that leaves a project: switch, create, close and quit.
     */
    private void reportProfileSetAside() {
        String aside = project.takeSetAside();
        if (aside == null || session == null) return;
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileSetAside(
                telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(aside)));
    }

    private void postProfileChoice(String profileKey,
                                   telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileChoice choice,
                                   String origin) {
        if (session == null) return;
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileChoice(
                profileKey, choice, origin));
    }

    /** #177: whether {@code key} names the profile open now. */
    private boolean isActiveProfile(String key) {
        return project.hasProject() && java.util.Objects.equals(key, telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.identityKey(project.activeFile()));
    }

    /** Re-read the local transport state and repaint the light. Cheap: a file read and a pid compare. */
    private javax.swing.Timer mcpIndicatorTimer;    // stopped in onExit like followTimer

    private void refreshMcpIndicator() {
        var endpointFile = telamin.fluxtion.audit.analyser.analyser.net.RestEndpointFile.wellKnown();
        long pid = ProcessHandle.current().pid();
        var endpoint = endpointFile.read();
        var readiness = telamin.fluxtion.audit.analyser.analyser.mcp.McpSetupState.classify(
                config.assistantActionsRest, endpoint, endpoint != null && endpoint.alive(), pid);
        // The pointer file is disposable, the server is not: when another window took the endpoint and
        // then closed (or crashed), the file is gone or names a dead pid while this server is still
        // listening. Without this, the light said "MCP starting" for ever (owner's eyeball, 2026-08-28).
        // A LIVE owner is never displaced — shouldReclaim is false for OTHER_INSTANCE.
        if (telamin.fluxtion.audit.analyser.analyser.mcp.McpSetupState.shouldReclaim(readiness,
                actionServer != null && actionServer.externalAllowed())
                && actionServer.republish()) {
            endpoint = endpointFile.read();
            readiness = telamin.fluxtion.audit.analyser.analyser.mcp.McpSetupState.classify(
                    config.assistantActionsRest, endpoint, endpoint != null && endpoint.alive(), pid);
        }
        reportReadiness(readiness.status());   // M77-3: the observation, on change; aiSetup decides what it means
        var view = telamin.fluxtion.audit.analyser.analyser.mcp.McpIndicator.of(readiness);
        mcpLight.setText("\u25cf " + view.label());
        mcpLight.setToolTipText("<html><body style='width:320px'>" + UiText.escape(view.detail()) + "</body></html>");
        mcpLight.setForeground(switch (view.level()) {
            case GOOD -> UiTheme.okForeground();
            case ATTENTION -> UiTheme.attentionForeground();   // amber, not red (D-AI9)
            case NEUTRAL -> UiTheme.mutedForeground();
        });
    }

    private ProjectPanel projectPanel;
    private JToggleButton projectRailToggle;
    private JSplitPane westSplit;            // Event types over Project, inside the west column
    private JSplitPane westOuter;            // the west column beside the records — the user drags this
    private AppControlAdapter actionControl;

    private boolean westHasPanel() {
        return eventFilterPanel.isVisible() || (projectPanel != null && projectPanel.isVisible());
    }

    /**
     * Where the west column's divider belongs: at the width the person chose while a panel is showing, and
     * shrunk to the rail when none is. ONE rule, because it was written twice and the two disagreed — toggling
     * both panels off collapsed the column, but STARTING with both off did not: the frame opened with an empty
     * column as wide as the last chosen width (517 px in the report), which reads as a panel that failed to
     * draw. The startup path set the chosen width unconditionally, and {@link #layoutWest}'s collapse is skipped
     * while the rail is being built, because the split pane that owns the divider does not exist yet.
     */
    static int westDividerFor(boolean hasPanel, int chosenWidth, int railWidth) {
        return hasPanel ? Math.max(chosenWidth, railWidth + 8) : railWidth + 4;
    }

    /**
     * The west column's centre: Event types, the Project panel, both in a vertical split, or nothing.
     * Rebuilt on every toggle rather than hiding a split-pane child — JSplitPane keeps giving an invisible
     * child its share, and the divider is persisted only when both are showing (it is meaningless otherwise).
     */
    /**
     * Remove the unpacked working copies except the one in force (#85).
     *
     * <p>Never on the app's own account: a copy is a throwaway, but it is one the person may be
     * looking at. The open one is named and spared; the bundles themselves are never touched.
     */
    private void clearUnusedWorkingCopies() {
        int answer = JOptionPane.showConfirmDialog(this,
                "Clear unused unpacked working copies?\n\n"
                        + "Copies held by any analyser or pending open are kept. Older unmarked copies and "
                        + "copies whose ownership cannot be checked are kept too. The bundles themselves are untouched.",
                "Clear unused working copies", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (answer != JOptionPane.OK_OPTION) return;
        Background.run(() -> telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.reapUnused(bundleCopiesRoot), removed -> {
            sayToStatus("Removed " + removed + " working cop" + (removed == 1 ? "y" : "ies")
                    + "; in-use and unverified copies were kept.");
            refreshProjectPanel();
        }, error -> sayToStatus("Working-copy cleanup could not finish: " + rootMessage(error)));
    }

    private final Path bundleCopiesRoot = telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.workingCopiesRoot();
    private final telamin.fluxtion.audit.analyser.bundle.WorkingCopyScope bundleCopies =
            new telamin.fluxtion.audit.analyser.bundle.WorkingCopyScope();

    /** Resource release follows the session's settled state; it never decides or publishes a transition. */
    private void releaseUnusedBundleCopies(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot snapshot) {
        if (snapshot.pending()) return;
        var paths = new java.util.ArrayList<Path>();
        if (project.activeFile() != null) paths.add(project.activeFile());
        if (snapshot.logOpen() && snapshot.logPath() != null && !S3Source.isS3(snapshot.logPath()))
            paths.add(Path.of(snapshot.logPath()));
        if (snapshot.graphOpen() && snapshot.graphPath() != null) paths.add(Path.of(snapshot.graphPath()));
        // A rolled store's display location is not a member path. Keep the resources it actually holds.
        if (store != null) for (var identity : store.readIdentities()) paths.add(Path.of(identity.path()));
        bundleCopies.retain(paths);
    }

    /** The machine tier, drawn under the project it qualifies. Never a source of truth — a view. */
    private void renderMachinePanel(Map<String, Object> context) {
        if (machinePanel == null) return;
        String key = focusProjectKey();
        Integer copies = null;
        java.nio.file.Path copiesRoot = telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.workingCopiesRoot();
        if (Files.isDirectory(copiesRoot)) {
            try (var s = Files.list(copiesRoot)) {
                copies = (int) s.filter(Files::isDirectory).count();
            } catch (java.io.IOException | java.io.UncheckedIOException ignored) {
                // a directory being unpacked underneath us is not worth failing a courtesy view over
            }
        }
        machinePanel.render(context, key == null ? null : config.lastFocusByProject.get(key), copies);
    }

    /** Remove a scratch tree, best effort: a leftover temp directory is untidy, never a failure. */
    private static void deleteTree(Path root) {
        if (root == null) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (java.io.IOException ignored) {
                    // the next boot's temp sweep can have it
                }
            });
        } catch (java.io.IOException | java.io.UncheckedIOException ignored) {
            // ditto
        }
    }

    /** The Facts column, and the split that shares it between the checklist and the records. */
    private JPanel tableArea;
    private JSplitPane eventTypesSplit;
    /** The checklist's default height when nothing has been dragged; it can be given more. */
    /**
     * The split between the Facts column's records (Search, checklist, table) and the Record detail pane.
     *
     * <p>Floors (owner, 2026-10-18), each measured from its own components so it follows theme and font:
     * the checklist three rows ({@link EventFilterPanel#rowsFloor()}), the records table three rows under
     * its header ({@link LogTablePanel#getMinimumSize()}), the detail pane its button row and two lines
     * ({@link DetailPanel#getMinimumSize()}). A fixed 60px had held only the checklist's buttons. When the
     * column is short the detail pane gives way first; only at a window too small for the other two does the
     * checklist give way, never the records — they are what is being read, the checklist only filters them
     * and its toggle hides it. {@link #fitFactsColumn()} applies this.
     */
    private JSplitPane factsSplit;

    /** The west column, so the Records row's Event types toggle can relayout it. */
    private JPanel westColumn;

    /**
     * Show or hide the Event types checklist.
     *
     * <p>The control for it sits on the Records row, beside Search, rather than on the west rail: both
     * it and Columns act on the RECORDS you are looking at, and reading a filter's controls a column
     * away from the thing filtered is what made them easy to miss (owner, 2026-09-30).
     */
    private void showEventTypes(boolean showing) {
        eventFilterPanel.setVisible(showing);
        renderEventTypesToggle(sessionSnapshot().recordsView());   // the arrow; the badge is the snapshot's
        config.eventFilterCollapsed = !showing;
        saveConfigQuietly();
        layoutEventTypes();
    }

    /**
     * The Facts column's centre: the checklist over the records when it is showing, the records alone
     * when it is not. Hiding it must give the table the whole column back, not leave a gap.
     */
    private void layoutEventTypes() {
        if (tableArea == null || eventTypesSplit == null) return;
        java.awt.Component centre = ((BorderLayout) tableArea.getLayout())
                .getLayoutComponent(BorderLayout.CENTER);
        if (centre != null) tableArea.remove(centre);
        if (eventFilterPanel.isVisible()) {
            eventTypesSplit.setTopComponent(eventFilterPanel);
            eventTypesSplit.setBottomComponent(tablePanel);
            tableArea.add(eventTypesSplit, BorderLayout.CENTER);
            int column = tableArea.getHeight();
            int floor = eventFilterPanel.getMinimumSize().height;
            int wanted = config.eventTypesDivider > 0
                    ? config.eventTypesDivider
                    : Math.min(eventFilterPanel.getPreferredSize().height, EventFilterPanel.MAX_PREFERRED_HEIGHT);
            // never past the records' floor, however tall the checklist would like to be
            if (column > 0) wanted = Math.min(wanted, Math.max(0, column - tablePanel.getMinimumSize().height));
            // and never under its own: a divider saved too small (or by the old 60px floor) is moved out
            eventTypesSplit.setDividerLocation(Math.max(floor, wanted));
            fitFactsColumnLater();
        } else {
            eventTypesSplit.setTopComponent(null);
            eventTypesSplit.setBottomComponent(null);
            tableArea.add(tablePanel, BorderLayout.CENTER);
        }
        tableArea.revalidate();
        tableArea.repaint();
    }

    private boolean factsFitQueued;

    /** Coalesce: resizes and floor changes arrive in bursts, and a fit must run after the layout settles. */
    private void fitFactsColumnLater() {
        if (factsFitQueued) return;
        factsFitQueued = true;
        SwingUtilities.invokeLater(() -> { factsFitQueued = false; fitFactsColumn(); });
    }

    /**
     * Hold the Facts column's floors (see {@link #factsSplit}) when something other than a divider drag
     * sized it: a window resize, the checklist shown, a log's rows arriving, a divider saved too small. A
     * drag needs nothing here -- each split stops at its components' minimum sizes.
     */
    private void fitFactsColumn() {
        if (factsSplit == null || eventTypesSplit == null) return;
        // 1. the records area gets its floor, taken from the detail pane down to the detail pane's own floor
        // (a divider location counts from the split's top edge, its border inset included)
        java.awt.Insets fi = factsSplit.getInsets();
        int column = factsSplit.getHeight() - fi.top - fi.bottom - factsSplit.getDividerSize();
        if (column > 0) {
            int recordsArea = fi.top + tableArea.getMinimumSize().height;
            int most = fi.top + column - detailPanel.getMinimumSize().height;
            int at = factsSplit.getDividerLocation();
            if (at < recordsArea && at < most) factsSplit.setDividerLocation(Math.max(0, Math.min(recordsArea, most)));
        }
        if (!eventFilterPanel.isVisible()) return;
        // 2. inside it, the records table keeps its floor; the checklist yields only what is not there
        java.awt.Insets ei = eventTypesSplit.getInsets();
        int split = eventTypesSplit.getHeight() - ei.top - ei.bottom - eventTypesSplit.getDividerSize();
        if (split <= 0) return;
        int records = tablePanel.getMinimumSize().height;
        int floor = eventFilterPanel.rowsFloor();
        eventFilterPanel.yieldTo(split - records >= floor ? Integer.MAX_VALUE : split - records);
        int low = ei.top + eventFilterPanel.getMinimumSize().height;
        int high = Math.max(low, ei.top + split - records);
        int at = eventTypesSplit.getDividerLocation();
        if (at < low || at > high) eventTypesSplit.setDividerLocation(at < low ? low : high);
    }

    private void layoutWest(JPanel west) {
        java.awt.Component centre = ((BorderLayout) west.getLayout()).getLayoutComponent(BorderLayout.CENTER);
        if (centre != null) west.remove(centre);
        java.awt.Component heading = ((BorderLayout) west.getLayout()).getLayoutComponent(BorderLayout.NORTH);
        if (heading != null) west.remove(heading);   // no name over a column collapsed to its rail
        if (westSplit != null && westSplit.getTopComponent() != null && westSplit.getBottomComponent() != null) {
            config.westDivider = westSplit.getDividerLocation();
            westSplit.setTopComponent(null);
            westSplit.setBottomComponent(null);
        }
        // the project, and beneath it what THIS MACHINE remembers about it — one Context column, two
        // scopes: the project's own state, then the local memory that qualifies it and never travels.
        // The event-type checklist used to share this column; it now sits with the records it filters.
        java.awt.Component context = contextStack();
        boolean loaded = context != null;
        if (loaded) {
            west.add(context, BorderLayout.CENTER);
        }
        if (loaded) {
            west.add(columnHeading("Context",
                    "What the system is: the project, and beneath it your own private settings for it."),
                    BorderLayout.NORTH);
        }
        // both toggles off: the column shrinks to the rail; a toggle back on reopens it at the chosen width
        if (westOuter != null) {
            westOuter.setDividerLocation(westDividerFor(loaded, config.westWidth, navRail.getPreferredSize().width));
        }
        west.revalidate();
        west.repaint();
    }

    /** Project over "this machine", or whichever of the two is showing; null when neither is. */
    private java.awt.Component contextStack() {
        boolean project = projectPanel != null && projectPanel.isVisible();
        boolean machine = machinePanel != null && machinePanel.isVisible();
        if (project && machine) {
            JSplitPane stack = new JSplitPane(JSplitPane.VERTICAL_SPLIT, projectPanel, machinePanel);
            stack.setResizeWeight(0.72);        // the machine's memory qualifies; it does not dominate
            stack.setBorder(BorderFactory.createEmptyBorder());
            stack.setContinuousLayout(true);
            return stack;
        }
        return project ? projectPanel : machine ? machinePanel : null;
    }

    /**
     * M37 D-L6 — re-render the Project panel from `context`. Called at every lifecycle event site and
     * nowhere else; it reads the same payload an agent gets, so the two cannot drift.
     */
    private void refreshProjectPanel() {
        if (projectPanel == null || actionControl == null) return;
        try {
            var context = actionControl.context().payload();
            projectPanel.render(ProjectModel.from(context));
            renderMachinePanel(context);
            if (startPanel != null) startPanel.renderProject(startPageContext(context));
        } catch (RuntimeException e) {
            // the panel is a courtesy view of state that already exists; it must never take the app down
            projectPanel.render(ProjectModel.from(null));
            renderMachinePanel(null);
        }
    }

    /** View menu with a checkbox per record-table column (persisted; some hidden by default). */
    private JMenu buildColumnsMenu() {
        JMenu view = new JMenu("Columns");
        for (String name : LogTableModel.columnNames()) {
            JCheckBoxMenuItem item = UiText.checkBoxMenuItem(name);
            item.setSelected(!config.hiddenColumns.contains(name));
            item.addActionListener(e -> {
                if (item.isSelected()) config.hiddenColumns.remove(name);
                else if (!config.hiddenColumns.contains(name)) config.hiddenColumns.add(name);
                config.hiddenColumnsSet = true;
                tablePanel.setVisibleColumns(new java.util.HashSet<>(config.hiddenColumns));
                saveConfigQuietly();
            });
            view.add(item);
        }
        return view;
    }

    /** F3 / Shift+F3 anywhere in the window jump to the next / previous anomaly row. */
    private void installGlobalKeys() {
        JComponent root = getRootPane();
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_F3, 0), "anomaly-next");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_F3, KeyEvent.SHIFT_DOWN_MASK), "anomaly-prev");
        root.getActionMap().put("anomaly-next", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { gotoAnomaly(true); }
        });
        root.getActionMap().put("anomaly-prev", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { gotoAnomaly(false); }
        });
    }

    private JMenu buildRecordsMenu() {
        JMenu menu = new JMenu("Records");
        addRecordActions(menu);
        return menu;
    }

    /**
     * The record actions, added to whichever container asked for them — the Records menu, or the table's
     * own right-click. Built fresh each time rather than shared, because a Swing menu item lives in one
     * container only; the one piece of state involved (<i>Show flagged only</i>) is read from the field at
     * build time and written back to every copy, so the two entry points cannot drift apart.
     */
    private void addRecordActions(java.awt.Container into) {
        boolean haveSelection = !selectedRecords.isEmpty();
        // M78 D1 (spec-quiet-assistant-panel.md OD-Q.7): on the records' right-click the Ask group comes FIRST — it is
        // what the menu is opened for most often; the flow behind each item is unchanged
        if (into instanceof JPopupMenu) {
            java.util.List<JMenuItem> asks = askItems(
                    telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.RECORDS_MENU, askContext().build());
            for (JMenuItem ask : asks) into.add(ask);
            if (!asks.isEmpty()) addSeparator(into);
        }

        JMenuItem flag = new JMenuItem("Flag / unflag selected  (F)");
        flag.setEnabled(haveSelection);
        flag.addActionListener(e -> toggleFlags(tablePanel.selectedModelRows()));
        into.add(flag);

        JCheckBoxMenuItem only = new JCheckBoxMenuItem("Show flagged only", flaggedOnly);
        only.addActionListener(e -> {
            setFlaggedOnly(only.isSelected());
        });
        flaggedOnlyToggles.add(only);
        into.add(only);

        JMenuItem clearFlags = new JMenuItem("Clear all flags");
        clearFlags.setEnabled(!flaggedRows.isEmpty());
        clearFlags.addActionListener(e -> {
            flaggedRows.clear();
            findings.clear();
            tablePanel.reFilter();
            tablePanel.repaintRows();
            topologyPanel.refreshFinding();
            graphTabs.refreshFlagRug();
            reportFlagsToSession();
        });
        into.add(clearFlags);

        JMenuItem writeFinding = new JMenuItem("Write a finding for this record…");
        writeFinding.setToolTipText("Write what is wrong with this cycle — shown in the table, "
                                   + "as a callout on the topology, and in an exported report");
        writeFinding.setEnabled(haveSelection);
        writeFinding.addActionListener(e -> writeFindingForSelection());
        into.add(writeFinding);

        JMenuItem report = new JMenuItem("Export finding to PDF…");
        report.setToolTipText("The explanation, the event, the node log, the graph and — if one is "
                             + "open — a plot, as one document");
        report.setEnabled(haveSelection);
        report.addActionListener(e -> exportFindingWithChooser());
        into.add(report);

        addSeparator(into);
        JMenuItem copyYaml = new JMenuItem("Copy selected as YAML");
        copyYaml.setToolTipText("Copy the selected record(s) raw YAML to the clipboard");
        copyYaml.setEnabled(haveSelection);
        copyYaml.addActionListener(e -> copySelectedAsYaml());
        into.add(copyYaml);

        JMenuItem diff = new JMenuItem("Diff selected two records");
        diff.setEnabled(selectedRecords.size() == 2);
        diff.addActionListener(e -> diffSelected());
        into.add(diff);

        // M74 P2 (§5.5, r8 F12): the questions come from the ONE registry — the menu-bar copy keeps them here; the
        // right-click menu has them FIRST (M78 OD-Q.7, below)
        if (into instanceof JMenu) {
            for (JMenuItem ask : askItems(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.AUDIT_LOG_MENU,
                    askContext().build())) {
                into.add(ask);
            }
        }

        addSeparator(into);
        JMenuItem exportCsv = new JMenuItem("Export records (CSV)…");
        exportCsv.addActionListener(e -> exportRecords(false));
        into.add(exportCsv);
        JMenuItem exportYaml = new JMenuItem("Export records (YAML)…");
        exportYaml.addActionListener(e -> exportRecords(true));
        into.add(exportYaml);
    }

    /** JMenu and JPopupMenu both take separators but share no interface that says so. */
    private static void addSeparator(java.awt.Container into) {
        if (into instanceof JMenu menu) menu.addSeparator();
        else if (into instanceof JPopupMenu popup) popup.addSeparator();
    }

    /**
     * Right-click on the records table: the same actions as the Records menu, plus the column chooser,
     * because the table is where a column being hidden is noticed. Built on each show so the enabled
     * states match the selection under the cursor rather than the selection when the window opened.
     */
    private void installTablePopup() {
        javax.swing.JTable table = tablePanel.table();
        table.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mousePressed(java.awt.event.MouseEvent e) { maybeShow(e); }
            @Override public void mouseReleased(java.awt.event.MouseEvent e) { maybeShow(e); }

            private void maybeShow(java.awt.event.MouseEvent e) {
                if (!e.isPopupTrigger()) return;
                int row = table.rowAtPoint(e.getPoint());
                // right-clicking outside the selection acts on the row under the cursor, as everywhere else
                if (row >= 0 && !table.isRowSelected(row)) table.setRowSelectionInterval(row, row);

                JPopupMenu popup = new JPopupMenu();
                int toggles = flaggedOnlyToggles.size();
                addRecordActions(popup);
                addSeparator(popup);
                JMenu columns = buildColumnsMenu();
                columns.setText("Columns");
                popup.add(columns);
                // the popup is rebuilt on every right-click, so its toggle must leave the sync list with
                // it — otherwise the list grows without bound for the life of the window
                popup.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
                    @Override public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent ev) { }
                    @Override public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent ev) {
                        while (flaggedOnlyToggles.size() > toggles) {
                            flaggedOnlyToggles.remove(flaggedOnlyToggles.size() - 1);
                        }
                    }
                    @Override public void popupMenuCanceled(javax.swing.event.PopupMenuEvent ev) { }
                });
                popup.show(table, e.getX(), e.getY());
            }
        });
    }

    private void copySelectedAsYaml() {
        if (selectedRecords.isEmpty()) return;
        // The same eligibility as the file export: this copy claims to be re-loadable YAML, and for a
        // store whose reader declares a grammar it is not (review, round 8).
        if (store != null && RecordExporter.yamlRefusal(store) != null) {
            JOptionPane.showMessageDialog(this, UiText.inert("Not copied: " + RecordExporter.yamlRefusal(store)),
                    "Copy as YAML", JOptionPane.WARNING_MESSAGE);
            status.setText("Not copied as YAML: this log's reader declares a grammar the text cannot carry.");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < selectedRecords.size(); i++) {
            if (i > 0) sb.append("\n---\n");
            sb.append(selectedRecords.get(i).rawText());
        }
        java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new java.awt.datatransfer.StringSelection(sb.toString()), null);
        status.setText("Copied " + selectedRecords.size() + " record(s) as YAML to the clipboard.");
    }

    private void clearSearchHistory() {
        config.searchHistory.clear();
        searchField.setHistory(config.searchHistory);
        saveConfigQuietly();
        status.setText("Search history cleared.");
    }

    private void diffSelected() {
        int[] rows = tablePanel.selectedModelRows();
        if (store == null || rows.length != 2) {
            JOptionPane.showMessageDialog(this, "Select exactly two records to diff.", "Diff",
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        LogRecord a = store.record(rows[0]);
        LogRecord b = store.record(rows[1]);
        // R F5: the dialog's draft is composed from ITS OWN context, never from the live selection
        var ctx = askContext().selected(java.util.List.of(rows[0], rows[1])).build();
        RecordDiffDialog.show(this, a, b,
                "A · " + TimeFormat.utc(a.logTime()), "B · " + TimeFormat.utc(b.logTime()),
                new RecordDiffDialog.DiffContext(rows[0], rows[1], ctx.logIdentity(), ctx.generation()),
                keys -> askFromCatalogue(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.byId("Q2").orElseThrow(),
                        telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.DIFF_DIALOG,
                        ctx.toBuilder().diffKeys(keys).build()),
                telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text(askMode()
                        == telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.Mode.CLAUDE_CODE
                        ? "Q2.diffButton" : "Q2.diffButton.IN_APP"));
    }

    private void toggleFlags(int[] modelRows) {
        for (int r : modelRows) {
            if (!flaggedRows.add(r)) { flaggedRows.remove(r); findings.remove(r); }
        }
        tablePanel.repaintRows();
        topologyPanel.refreshFinding();
        graphTabs.refreshFlagRug();   // the rug is DERIVED from the flags (M32.6)
        reportFlagsToSession();
        if (flaggedOnly) tablePanel.reFilter();
    }

    /** Turn "flagged only" on or off from any of its controls, keeping the others in step. */
    private void setFlaggedOnly(boolean on) {
        flaggedOnly = on;
        for (JCheckBoxMenuItem other : flaggedOnlyToggles) other.setSelected(on);
        if (flaggedOnlyButton != null) flaggedOnlyButton.setSelected(on);
        tablePanel.reFilter();
        onFilterChanged();
        reportFlagsToSession();
    }

    /**
     * The person's flags or the "flagged only" constraint changed: a FACT for the session. Whether the records view
     * must be measured again is recordsView's decision (a flag hides nothing while "flagged only" is off).
     */
    private void reportFlagsToSession() {
        if (session == null || store == null) return;
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RecordFlagsChanged(
                sessionLogGeneration, flaggedOnly, flaggedRows.size()));
    }

    /** Flagged rows -> finding note (or null): the rug's payload map, snapshotted per refresh. */
    private java.util.Map<Integer, String> flagRugMap() {
        java.util.Map<Integer, String> out = new java.util.HashMap<>();
        for (int r : flaggedRows) {
            var f = findings.get(r);
            out.put(r, f == null || !f.hasNote() ? null : f.note());
        }
        return out;
    }

    /**
     * Flag rows from the assistant {@code flag} action: sets (never toggles) the flag, and records what
     * was concluded. A caller supplying only one of note/fix is refining the finding, so the other is
     * kept — see {@link telamin.fluxtion.audit.analyser.analyser.report.Finding#merge}.
     */
    private void flagRowsFromAction(int[] modelRows, String note, String fix, String kind) {
        for (int r : modelRows) {
            flaggedRows.add(r);
            if (note != null || fix != null || kind != null) {
                var existing = findings.get(r);
                findings.put(r, telamin.fluxtion.audit.analyser.analyser.report.Finding.flagged(existing, r, note, fix, kind));
            }
        }
        tablePanel.repaintRows();
        topologyPanel.refreshFinding();
        graphTabs.refreshFlagRug();
        reportFlagsToSession();
        if (flaggedOnly) tablePanel.reFilter();
    }

    /**
     * The human half of the finding loop: write (or edit) what is wrong with the selected record.
     *
     * <p>Same store, same fields and same single write path as the assistant's {@code flag} verb — an
     * agent's diagnosis and a person's correction of it are the same kind of thing, and giving each its
     * own store is how they end up contradicting each other on the same screen.
     */
    private void writeFindingForSelection() {
        int[] rows = tablePanel.selectedModelRows();
        if (rows.length == 0) return;
        int row = rows[0];
        var existing = findings.get(row);

        JTextArea note = new JTextArea(existing == null ? "" : existing.note(), 5, 46);
        note.setLineWrap(true);
        note.setWrapStyleWord(true);
        JTextArea fix = new JTextArea(existing == null || existing.fix() == null ? "" : existing.fix(), 3, 46);
        fix.setLineWrap(true);
        fix.setWrapStyleWord(true);

        JPanel form = new JPanel(new java.awt.BorderLayout(0, 6));
        JPanel top = new JPanel(new java.awt.BorderLayout(0, 4));
        JComboBox<String> kind = new JComboBox<>(new String[]{"fault", "confirmation", "note"});
        // Intentional: a PERSON writing a finding here sees the category and chooses it, so the form keeps opening on
        // "fault" (what this dialog has always written). The neutral default (Finding.FLAG_DEFAULT_KIND) is for the
        // flag verb, where an agent that omits kind must never have its evidence saved as a fault.
        kind.setSelectedItem(existing == null ? "fault" : existing.kind());
        JLabel noteLabel = UiText.plain(new JLabel());
        JLabel fixLabel = UiText.plain(new JLabel());
        Runnable labels = () -> {
            var selected = new telamin.fluxtion.audit.analyser.analyser.report.Finding(row, "", null, (String)kind.getSelectedItem());
            noteLabel.setText(selected.noteLabel() + " — record " + row);
            fixLabel.setText(selected.fixLabel() + " (optional)");
        };
        kind.addActionListener(e -> labels.run());
        labels.run();
        JPanel heading = new JPanel(new java.awt.BorderLayout());
        heading.add(noteLabel, java.awt.BorderLayout.CENTER);
        heading.add(kind, java.awt.BorderLayout.EAST);
        top.add(heading, java.awt.BorderLayout.NORTH);
        top.add(new JScrollPane(note), java.awt.BorderLayout.CENTER);
        JPanel bottom = new JPanel(new java.awt.BorderLayout(0, 4));
        bottom.add(fixLabel, java.awt.BorderLayout.NORTH);
        bottom.add(new JScrollPane(fix), java.awt.BorderLayout.CENTER);
        form.add(top, java.awt.BorderLayout.CENTER);
        form.add(bottom, java.awt.BorderLayout.SOUTH);

        int ok = JOptionPane.showConfirmDialog(this, form, "Write a finding for record " + row,
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (ok != JOptionPane.OK_OPTION) return;

        String noteText = note.getText().strip();
        String fixText = fix.getText().strip();
        if (noteText.isEmpty() && fixText.isEmpty()) {
            findings.remove(row);
        } else {
            findings.put(row, new telamin.fluxtion.audit.analyser.analyser.report.Finding(
                    row, noteText, fixText.isEmpty() ? null : fixText, (String)kind.getSelectedItem()));
            flaggedRows.add(row);   // an explained record is a flagged one: findings live on the flag
        }
        tablePanel.repaintRows();
        topologyPanel.refreshFinding();
        graphTabs.refreshFlagRug();
        reportFlagsToSession();
        if (flaggedOnly) tablePanel.reFilter();
    }

    /** Export the selected record's finding, asking where to put it. */
    /** Named investigation reports (M33.4): config.reports IS the store — one list, project-tier. */
    private telamin.fluxtion.audit.analyser.analyser.report.ReportSpec reportByName(String name) {
        for (var r : config.reports) if (r.name().equals(name)) return r;
        return null;
    }

    /** Replace-by-name and persist. Loading config never comes through here: restore is not an edit. */
    private void putReport(telamin.fluxtion.audit.analyser.analyser.report.ReportSpec spec) {
        config.reports.removeIf(r -> r.name().equals(spec.name()));
        config.reports.add(spec);
        onGraphsEdited();
        if (reportsPanel != null) reportsPanel.refresh();
    }

    /**
     * Remove a report (#23). Until this existed a report could be created and replaced by name but
     * never removed, so a profile only accumulated — a throwaway diagnostic built to test PDF
     * rendering became a permanent fixture of a shipped profile, and the only way out was to close
     * the project and hand-edit the properties file.
     *
     * @return false when no report has that name — the caller says so rather than reporting success
     */
    boolean removeReport(String name) {
        // PR #33 review (owner, 2026-09-27): recoverable — the report moves to the machine-local bin, not away
        if (telamin.fluxtion.audit.analyser.analyser.config.ReportBin.delete(config, name,
                java.time.Instant.now().toString()) == null) {
            return false;
        }
        onGraphsEdited();
        if (reportsPanel != null) reportsPanel.refresh();
        return true;
    }

    /** Restore a deleted report into this project; null on success, otherwise why not (nothing changes). */
    String restoreReport(String name) {
        String refused = telamin.fluxtion.audit.analyser.analyser.config.ReportBin.restore(config, name);
        if (refused != null) return refused;
        onGraphsEdited();
        if (reportsPanel != null) { reportsPanel.refresh(); reportsPanel.select(name); }
        return null;
    }

    /** Deleted reports that can be restored into this project, newest first. */
    java.util.List<String> restorableReports() {
        return telamin.fluxtion.audit.analyser.analyser.config.ReportBin.restorable(config);
    }

    /**
     * Rename a report, keeping everything it holds (#23), matching {@code graph {name, rename}}.
     *
     * <p>Refuses a name already taken rather than silently replacing: replace-by-name is right when
     * you are REBUILDING a report and wrong when you are renaming one, because the second would
     * destroy the target. Same rule {@code GraphTabs.rename} applies to charts.
     *
     * @return null on success, otherwise why it was refused
     */
    String renameReport(String from, String to) {
        var existing = from == null ? null : reportByName(from);
        if (existing == null) {
            return "no report called \"" + from + "\"";
        }
        String target = to == null ? "" : to.trim();
        if (target.isEmpty()) {
            return "a renamed report needs a name";
        }
        if (target.equals(from)) {
            return null;                                    // nothing to do, and not an error
        }
        if (reportByName(target) != null) {
            return "a report called \"" + target + "\" already exists — renaming onto it would destroy it";
        }
        config.reports.removeIf(r -> r.name().equals(from));
        config.reports.add(existing.withName(target));
        onGraphsEdited();
        if (reportsPanel != null) reportsPanel.refresh();
        return null;
    }

    /**
     * A report's "open record" click (M33.4). A record hidden by the current filter must not fail
     * SILENTLY — a live eyeball pass hit exactly that ("I press the button, nothing happens"). The
     * click's intent is unambiguous, but widening the filter is a view mutation, so it is OFFERED
     * (M20.5/D-R5), then performed with the same minimal relaxation the goto verb's reveal uses.
     */
    private void openRecordFromReport(int row) {
        if (tablePanel.selectModelRow(row)) return;
        int choice = javax.swing.JOptionPane.showConfirmDialog(this,
                UiText.inert("Record " + row + " is filtered out of the current view.\nWiden the filter to show it?"),
                "Record hidden by the filter", javax.swing.JOptionPane.OK_CANCEL_OPTION);
        if (choice != javax.swing.JOptionPane.OK_OPTION || store == null) return;
        ActionExecutor.revealRecord(filter, store, row);
        if (!tablePanel.selectModelRow(row)) {
            javax.swing.JOptionPane.showMessageDialog(this,
                    "Relaxed the filter, but the record is still hidden (likely 'Records ▸ Show "
                            + "flagged only').", "Still hidden", javax.swing.JOptionPane.WARNING_MESSAGE);
        }
    }

    private java.util.Set<String> focusNames() {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (var f : config.namedFocuses) out.add(f.name());
        return out;
    }

    private java.util.List<String> reportNames() {
        return config.reports.stream()
                .map(telamin.fluxtion.audit.analyser.analyser.report.ReportSpec::name).toList();
    }

    /**
     * The {@code report {sections}} verb (M33.3): build/replace a named report, resolve it against
     * the live log, optionally render to PDF or export one table section to CSV. The echo follows
     * M26.4 — invalid sections skipped AND named, unresolved references named, nothing silent.
     */
    /**
     * WHERE the open log came from, as declared by whoever opened it (§E). Free text, null when
     * nobody said, and NEVER inferred from the path — a guessed system name is worse than none.
     * Set by {@code open {provenance}} and cleared with the log — M44.5: the session's (OpenLog), resolved before the
     * log is reported open, so no surface can read a frame copy that a close or a reload has not reached yet.
     */
    private String logProvenance() {
        return sessionSnapshot().provenance();
    }

    /** M38.3: WHERE the provenance came from — "declared by the opener", or the project environment that supplied it. */
    private String logProvenanceSource() {
        return sessionSnapshot().provenanceSource();
    }

    /** The start page is the person's local recovery surface, not an assistant response. */
    private Map<String, Object> startPageContext(Map<String, Object> context) {
        // The person's recovery explanation can name files that have not been opened. It is local
        // presentation only; assistant replies and the Project panel retain the disclosure projection.
        Map<String, Object> human = new java.util.LinkedHashMap<>(context);
        if (session != null) human.put("restoration", session.processor().sessionRecovery.echo());
        return human;
    }

    /** Show the start page with no open investigation; keep its private history local. */
    private void syncRecordsCard() {
        if (startPanel != null) {
            if (actionControl != null) startPanel.renderProject(startPageContext(actionControl.context().payload()));
            startPanel.setRecentProjects(config.recentProjects);
            startPanel.setRecentBundles(config.recentBundles);
            boolean designOpen = session != null && session.processor().designSession.path() != null;
            showWorkspace(store == null && !topologyPanel.hasGraph() && !project.hasProject() && !designOpen);
        }
    }

    private void showWorkspace(boolean start) {
        workspaceLayout.show(workspaceCards, start ? "start" : "investigation");
        if (workspaceChrome != null) workspaceChrome.setVisible(!start);
        if (workspaceStatusBar != null) workspaceStatusBar.setVisible(!start);
        JMenuBar menu = getJMenuBar();
        if (menu != null) menu.setVisible(!start);
        revalidate();
    }

    /**
     * Show the start page on demand (Help ▸ Start page, M36.1) without closing the open log.
     *
     * <p>The page normally appears by itself, because it IS the no-log state. That leaves it
     * unreachable for the people most likely to want it: anyone whose last log reopens at launch
     * never sees it, and closing a perfectly good log to read an introduction is a bad trade. So the
     * card can be raised directly — and the page then offers its own way back, which is what keeps
     * this a place you visit rather than a mode you have to escape. The next lifecycle change
     * (opening, closing, switching) calls {@link #syncRecordsCard()} and puts the right card back.
     */
    private void showStartPage() {
        if (startPanel == null) return;
        boolean designOpen = session != null && session.processor().designSession.path() != null;
        startPanel.showReturnToRecords(store != null || topologyPanel.hasGraph() || project.hasProject() || designOpen);
        showWorkspace(true);
    }

    /**
     * Open one of the bundled demo logs (M36). Deliberately an ORDINARY open — the same verb path a
     * user or agent takes — so the demo exercises the product rather than a special case that proves
     * nothing about it.
     */
    private void openDemoLog(Path log, boolean withGraph) {
        Path root = DemoAssets.install();
        // M36 review F3: the demo's source root is TRANSIENT. Adding it to config persisted a source
        // root into the user's own settings — and, with a project open, into that project's committed
        // profile — from a button whose contract is "nothing remembered, nothing personalised" (D-S3).
        // It lives in demoRoots and is appended at configure time; a restart forgets it, as it should.
        if (demoRoots.add(root.toString())) {
            sourceService.configure(effectiveSourceRoots(), config.selectedEventProcessor,
                    config.mavenRepos, config.searchMavenRepos);
            refreshProjectPanel();                                    // M37: the transient root is a row, labelled demo
        }
        if (withGraph) topologyPanel.load(DemoAssets.graphml());
        openFile(log, OpenRequest.HUMAN);
    }

    private boolean pendingSampleWalk;
    private boolean pendingSampleTour;

    /** The sample is a real project profile, so the Project rail and workspace match its name. */
    private void openSampleProject() { openSampleProject(false); }

    /** M74 P2 S1: the sample project with the DEMO journey's log, then the journey played (r8 F13). */
    private boolean pendingSampleJourney;

    private void openSampleJourney() {
        pendingSampleJourney = true;
        openSampleProject(false, true);
    }

    private void openSampleProject(boolean playTour) {
        openSampleProject(playTour, false);
    }

    /** Whether the sample project's load was asked for (false: it could not be installed, or the switch was declined). */
    private boolean openSampleProject(boolean playTour, boolean journey) {
        if (!journey) pendingSampleJourney = false;
        Path root;
        try { root = DemoAssets.install(); }
        catch (java.io.UncheckedIOException ex) {
            JOptionPane.showMessageDialog(this, UiText.inert("Could not open the sample files: " + ex.getMessage()),
                    "Open sample project", JOptionPane.ERROR_MESSAGE);
            return false;
        }
        // owner hands-on test (2026-10-18): the sample names its own shipped processor — written when absent, and
        // healed when an older one still names the placeholder, which never resolved
        Path profile;
        try {
            profile = DemoAssets.ensureSampleProfile(root);
        } catch (java.io.IOException ex) {
            JOptionPane.showMessageDialog(this, UiText.inert("Could not create the sample project: " + ex.getMessage()),
                    "Open sample project", JOptionPane.ERROR_MESSAGE);
            return false;
        }
        if (!requestProject(profile, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.EXPLICIT_SWITCH,
                "sample-project")) return false;
        pendingSampleWalk = true;
        pendingSampleTour = playTour;
        topologyPanel.load(DemoAssets.graphml());
        openFile(journey ? DemoAssets.journeyLog() : DemoAssets.log(), OpenRequest.HUMAN);
        return true;
    }

    private void finishSampleWalk(boolean playTour) {
        if (pendingSampleJourney) {
            pendingSampleJourney = false;
            finishSampleJourney();
            return;
        }
        if (store == null || !DemoAssets.log().toString().equals(config.logFile)
                || !telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(DemoAssets.root())
                        .equals(project.activeFile())) return;
        if (telamin.fluxtion.audit.analyser.analyser.config.WalkBin.find(config.walks, DemoTour.NAME) == null) {
            var steps = DemoTour.steps().stream().map(walkAuthoring::bind).toList();
            String error = walkAuthoring.save(DemoTour.NAME, DemoTour.TITLE, steps,
                    "bundled DEMO", walkAuthoring.generationNow());
            if (error != null) {
                status.setText("Could not save the DEMO tour: " + error);
                return;
            }
        }
        if (playTour) {
            String error = playWalk(DemoTour.NAME, 0, "start-page");
            if (error != null) status.setText("Could not play the DEMO tour: " + error);
        }
    }

    private void chooseIncidentEvidence() {
        String[] choices = {"Open audit log…", "Load evidence bundle…", "Cancel"};
        int choice = JOptionPane.showOptionDialog(this,
                "What evidence do you have for this incident?", "Investigate an incident",
                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, choices, choices[0]);
        if (choice == 0) chooseFile();
        else if (choice == 1) chooseExperiment();
    }

    /** A UI entrance to the same verified, disposable working copy as `--unpack`. */
    private void chooseExperiment() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Load an evidence bundle");
        chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Evidence bundles (*.fexp)", "fexp"));
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        loadExperiment(chooser.getSelectedFile().toPath());
    }

    private void loadExperiment(Path bundle) {
        status.setText("Verifying and opening evidence bundle…");
        startPanel.showOperationFeedback("Verifying " + bundle.getFileName() + "…");
        // Recovery is deliberately NOT armed for a bundle. It exists to offer back a session a crash took,
        // and a bundle is disposable verified evidence unpacked to a fresh directory every time — there is
        // no session of it worth resuming, and offering one put "Restore the session captured …" across the
        // top of the start page after an ordinary open (reported in use, 2026-09-30). A real project's
        // recovery is untouched.
        sessionInteractive = true;
        sessionProblem = null;
        var driver = session();
        driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.OpenProjectRequested(
                driver.nextOpId(), bundle.toString(),
                telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.OPEN_BUNDLE, "evidence-bundle",
                ActionExecutor.assistantOrigin()));
        syncBusyWithGate();
    }

    /** Pure preparation: every outcome, including refusal, is reported to the session graph with its request id. */
    private record PreparedBundle(telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded result,
                                  telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.Unpacked unpacked) { }

    private PreparedBundle prepareBundle(long opId, String bundlePath) throws java.io.IOException {
        var unpacked = telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.unpackAndReap(
                Path.of(bundlePath), bundleCopiesRoot);
        try {
            return new PreparedBundle(prepareBundleProfile(opId, bundlePath, unpacked), unpacked);
        } catch (java.io.IOException | RuntimeException error) {
            unpacked.close();
            throw error;
        }
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded prepareBundleProfile(
            long opId, String bundlePath, telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.Unpacked unpacked)
            throws java.io.IOException {
        var verification = unpacked.verification();
        if (!verification.ok()) {
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded(
                    opId, bundlePath, false, null, 0, "Evidence bundle refused: " + verification.refusal());
        }
        Path root = unpacked.workingCopy();
        Path profile = root.resolve("profile/project.fluxtion-settings");
        var logs = verification.members().stream().map(telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.Member::path)
                .filter(name -> name.startsWith("log/")).toList();
        var graphs = verification.members().stream().map(telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.Member::path)
                .filter(name -> name.startsWith("graph/")).toList();
        if (!java.nio.file.Files.isRegularFile(profile) || logs.size() != 1 || graphs.size() > 1) {
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded(
                    opId, bundlePath, false, null, 0,
                    "Verified bundle has no single project and audit log to open.");
        }
        var parsed = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.load(profile,
                new telamin.fluxtion.audit.analyser.analyser.config.AppConfig(),
                new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare());
        if (!parsed.loaded()) return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded(
                opId, profile.toString(), false, null, 0, parsed.message());
        String limits = String.join("\n", telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.limits(verification));
        var plan = new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundlePlan(
                profile.toString(), graphs.isEmpty() ? null : root.resolve(graphs.getFirst()).toString(),
                root.resolve(logs.getFirst()).toString(), verification.identity(), root.toString(), limits,
                firstNoteLine(root.resolve(telamin.fluxtion.audit.analyser.bundle.BundleWriter.NOTES)),
                bundlePath, verification.processor(), verification.members().stream()
                        .filter(member -> member.path().equals("profile/project.fluxtion-settings"))
                        .findFirst().orElseThrow().sha256());
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded(
                opId, profile.toString(), true, null, 0, null, plan);
    }

    /**
     * #73: the first line of a bundle's NOTES.md — what the sender says this is. Bounded and single-line,
     * because it goes in a list row and a title-ish position, and because it is text from someone else.
     * Unreadable or absent notes are simply blank: a bundle without a note is still a bundle.
     */
    private static String firstNoteLine(Path notes) {
        try {
            if (!java.nio.file.Files.isRegularFile(notes)) return "";
            for (String line : java.nio.file.Files.readAllLines(notes, java.nio.charset.StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                return trimmed.length() <= 200 ? trimmed : trimmed.substring(0, 200) + "…";
            }
        } catch (java.io.IOException | RuntimeException ignored) {
            // the notes are a courtesy; a bundle whose note cannot be read still opens
        }
        return "";
    }

    /** Source roots the demo added for this session only — never written to any config tier. */
    private final java.util.Set<String> demoRoots = new java.util.LinkedHashSet<>();

    /** The configured roots plus the session's demo root(s), for the source service — config stays clean. */
    private List<String> effectiveSourceRoots() {
        List<String> all = new java.util.ArrayList<>(config.sourceRoots);
        for (String r : demoRoots) if (!all.contains(r)) all.add(r);
        // P5 (owner decision 2026-10-18), the backstop: whatever registered it, a root that is the home folder or a
        // credential folder never reaches the source service or the design files
        return telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.keepAllowed(all,
                telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.home(), null);
    }

    private telamin.fluxtion.audit.analyser.analyser.design.DesignFiles designFiles() {
        Path profile = project == null ? null : project.activeFile();
        return telamin.fluxtion.audit.analyser.analyser.design.DesignFiles.forProfile(effectiveSourceRoots(), profile);
    }

    private telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace designs() {
        if (designWorkspace == null) designWorkspace = new telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace(
                this::designFiles, () -> session().processor().designSession, fact -> session().submit(fact));
        return designWorkspace;
    }

    private record DesignReadContext(telamin.fluxtion.audit.analyser.analyser.design.DesignFiles files,
                                     telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.Snapshot state,
                                     long recoveryGeneration, long operationId) { }
    private int designExplicitReads;

    private <T> telamin.fluxtion.audit.analyser.analyser.llm.ActionResult readDesign(
            String kind, telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.Read<T> read,
            java.util.function.Function<telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.Prepared<T>,
                    telamin.fluxtion.audit.analyser.analyser.llm.ActionResult> finish) {
        return readDesign(kind, read, finish, () -> true);
    }

    private <T> telamin.fluxtion.audit.analyser.analyser.llm.ActionResult readDesign(
            String kind, telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.Read<T> read,
            java.util.function.Function<telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.Prepared<T>,
                    telamin.fluxtion.audit.analyser.analyser.llm.ActionResult> finish,
            java.util.function.BooleanSupplier allowed) {
        if (SwingUtilities.isEventDispatchThread()) {
            Background.run(() -> readDesign(kind, read, finish, allowed), result -> {
                if (!result.ok()) status.setText(result.error());
            }, error -> status.setText("Design read failed: " + error.getMessage()));
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok(kind, "loading", Map.of("pending", true));
        }
        var captured = actionExecutor.onEdt(() -> {
            if (!allowed.getAsBoolean()) return null;
            session().submit(new telamin.fluxtion.audit.analyser.analyser.design.DesignEvents.ReadRequested(kind));
            designExplicitReads++;
            var state = session().processor().designSession;
            return new DesignReadContext(designFiles(), new telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.Snapshot(state.path(), state.document(), state.generation()),
                    session().processor().sessionRecovery.generation(), session().processor().operationGate.expectedOpId());
        });
        if (captured == null) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Restore superseded by a newer open");
        var prepared = telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.prepare(captured.files(), captured.state(), read);
        return actionExecutor.onEdt(() -> {
            designExplicitReads--;
            var current = session().processor().designSession;
            var files = designFiles();
            if ((allowed instanceof StarterDesignGuard && !allowed.getAsBoolean())
                    || current.generation() != captured.state().generation()
                    || (allowed instanceof RecoveryReadGuard && (session().processor().sessionRecovery.generation() != captured.recoveryGeneration()
                        || session().processor().operationGate.expectedOpId() != captured.operationId()))
                    || !files.roots().equals(captured.files().roots()) || !java.util.Objects.equals(files.project(), captured.files().project()))
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Design read superseded by a newer session or root change; retry the request");
            var before = current.document();
            for (Object fact : prepared.facts()) session().submit(fact);
            refreshDesignView(before == null ? null : before.revision());
            var result = finish.apply(prepared);
            if (allowed instanceof RecoveryReadGuard guard) guard.completed(current.generation());
            return result;
        });
    }

    private final class StarterDesignGuard implements java.util.function.BooleanSupplier {
        private final long request;
        StarterDesignGuard(long request) { this.request = request; }
        public boolean getAsBoolean() { return session().processor().starterProject.permitsDesign(request); }
    }

    private final class RecoveryReadGuard implements java.util.function.BooleanSupplier {
        private final long generation, operation;
        private final long[] expectedDesign;
        RecoveryReadGuard(long generation, long operation, long[] expectedDesign) {
            this.generation = generation; this.operation = operation; this.expectedDesign = expectedDesign;
        }
        public boolean getAsBoolean() {
            return recoveryCurrent(generation, operation) && session().processor().designSession.generation() == expectedDesign[0];
        }
        void completed(long current) { expectedDesign[0] = current; }
    }

    private void showDesignRecords(String id) {
        clearSpotlightHere();
        var current = store;
        Background.run(() -> {
            for (int i = 0; current != null && i < current.size(); i++) {
                if (current.record(i).nodeLogs().stream().anyMatch(n -> id.equals(n.instanceId()))) return i;
            }
            return -1;
        }, row -> {
            if (current != store) { status.setText("Log changed during record navigation; select the bean again"); return; }
            if (row >= 0) actionExecutor.render("goto", Map.of("recordIndex", row));
            status.setText((row < 0 ? "No records" : "First matching record") + " for '" + id + "' in the open log; matched by name, relationship unverified");
        }, error -> status.setText("Record navigation unavailable: " + error.getMessage()));
    }

    private String designNote() {
        var state = session().processor().designSession;
        String note = "Working copy · matched by name · relationship to this run unverified";
        if (state.result() != null) {
            note += "\n" + state.result().description(state.document());
        }
        if (!state.error().isEmpty()) note += "\n" + state.error() + (state.document() == null ? " — no parsed revision available" : " — showing the last good revision");
        if (!state.discovery().warning().isEmpty()) note += "\n" + state.discovery().warning();
        return note;
    }

    private String designViewNote(telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.View view) {
        String note = view == null || java.util.Objects.equals(view.file(), session().processor().designSession.path()) ? designNote()
                : "File glance · relationship unverified\nSession design: " + session().processor().designSession.path();
        if (view != null && !java.util.Objects.equals(view.file(), session().processor().designSession.path())) {
            String warning = session().processor().designSession.discovery().warning();
            if (!warning.isEmpty()) note += "\n" + warning;
        }
        return view == null || view.problem().isEmpty() ? note : note + "\n" + view.problem() + " — text only; bean index unavailable";
    }

    private void projectDesignChanged() {
        if (session == null) return;
        var state = session.processor().designSession;
        if (state.path() == null) {
            sourcePanel.clearDesign();
            for (var lit : spotlight.lit()) if (lit.target().startsWith("source:design")) spotlight.remove(lit.target());
            designSpotlightRevisions.clear();
        }
        renderProducerFindings(false);
    }

    private void renderProducerFindings(boolean select) {
        if (reportsPanel == null || session == null) return;
        var state = session.processor().designSession;
        reportsPanel.producerResult(state.result(), state.document(), state.path(), designFiles(), state.resultError(), location -> {
            var r = actionControl.source(Map.of("file", location.file(), "line", location.line()));
            if (!r.ok()) status.setText(r.error());
        }, select);
    }

    private void startDesignFollow() {
        if (designFollowTimer == null) designFollowTimer = new Timer(1000, e -> pollDesign());
        designFollowTimer.start();
    }

    private void pollDesign() {
        if (session == null || designReadPending || designExplicitReads > 0 || !sourcePanel.followsDesign()) return;
        var state = session.processor().designSession;
        if (state.path() == null) return;
        long generation = state.generation(); String file = state.path(); var files = designFiles();
        designReadPending = true;
        new SwingWorker<telamin.fluxtion.audit.analyser.analyser.design.DesignEvents.ReadCompleted, Void>() {
            @Override protected telamin.fluxtion.audit.analyser.analyser.design.DesignEvents.ReadCompleted doInBackground() {
                return telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.read(files, file, false, generation);
            }
            @Override protected void done() {
                designReadPending = false;
                if (!isDisplayable()) return;
                telamin.fluxtion.audit.analyser.analyser.design.DesignEvents.ReadCompleted fact;
                try { fact = get(); }
                catch (Exception e) { fact = new telamin.fluxtion.audit.analyser.analyser.design.DesignEvents.ReadCompleted(
                        file, null, "Design refresh failed: " + e.getMessage(), false, generation); }
                // A log or project effect may have opened a modal event loop while a session cycle is still
                // running. The node accepts or rejects the posted observation, then requests presentation.
                session.post(new telamin.fluxtion.audit.analyser.analyser.design.DesignEvents.FollowReadCompleted(fact));
            }
        }.execute();
    }

    private void refreshDesignView(String previousRevision) {
        var state = session().processor().designSession; var document = state.document();
        if (state.builder() != null) {
            var builder = state.builder(); var viewed = sourcePanel.fileView();
            if (viewed != null && viewed.file().equals(builder.file()) && !viewed.text().equals(builder.text())) {
                int line = Math.min(viewed.line(), builder.lines());
                for (var lit : spotlight.lit()) {
                    var parsed = SpotlightTarget.parse(lit.target()); if (!parsed.ok()) continue;
                    boolean out = parsed.target().family() == SpotlightTarget.Family.DESIGN_LINE;
                    if (parsed.target().family() == SpotlightTarget.Family.DESIGN_BEAN) {
                        var matches = builder.named(parsed.target().argument()); out = matches.size() != 1;
                        if (!out) { spotlight.markDesignEdited(lit.target()); line = matches.getFirst().line(); }
                    }
                    if (out) { spotlight.remove(lit.target()); designWentOut.add(lit.target()); designSpotlightRevisions.remove(lit.target()); }
                }
                sourcePanel.showFile(telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.view(builder, line, null), designNote(), false);
            }
        }
        boolean changed = document != null && !java.util.Objects.equals(previousRevision, document.revision());
        if (changed) {
            for (var lit : spotlight.lit()) {
                var p = SpotlightTarget.parse(lit.target()); if (!p.ok()) continue;
                boolean out = p.target().family() == SpotlightTarget.Family.DESIGN_LINE;
                if (p.target().family() == SpotlightTarget.Family.DESIGN_BEAN) {
                    out = document.beans(p.target().argument()).size() != 1;
                    if (!out) spotlight.markDesignEdited(lit.target());
                }
                if (out) { spotlight.remove(lit.target()); designWentOut.add(lit.target()); designSpotlightRevisions.remove(lit.target()); }
            }
            var viewed = sourcePanel.fileView();
            if (viewed != null && viewed.file().equals(document.file())) {
                int line = Math.min(viewed.line(), document.lines());
                for (var lit : spotlight.lit()) {
                    var p = SpotlightTarget.parse(lit.target());
                    if (p.ok() && p.target().family() == SpotlightTarget.Family.DESIGN_BEAN && document.beans(p.target().argument()).size() == 1)
                        line = document.beans(p.target().argument()).getFirst().line();
                }
                sourcePanel.showFile(telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.view(document, line, null), designNote(), false);
            }
            renderProducerFindings(false);
        }
        sourcePanel.designNote(designViewNote(sourcePanel.fileView()));
        SwingUtilities.invokeLater(this::relightSpotlight);
    }

    /** The log actually open, as the fingerprint names it — one source for authoring and re-opening. */
    private String loadedLogName() {
        return logDisplayLocation == null ? "" : new File(logDisplayLocation).getName();
    }

    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult reportVerb(
            java.util.Map<String, Object> params, String resolvedPath,
            telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportAdmission admission) {
        if (admission != null) {
            String refusal = admitReportWrite(params, resolvedPath, admission);
            if (refusal != null) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(refusal);
        }
        if (store == null) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("no log is loaded");
        }
        var fp = telamin.fluxtion.audit.analyser.analyser.report.LogFingerprint.of(
                store.index(), loadedLogName(), logProvenance(), logProvenanceSource());   // M38.3 F1: how it was obtained
        String name = params.get("name") == null ? null : params.get("name").toString();

        // ---- delete / rename an existing report (#23) -------------------------------------------------
        // Before these, a report could be created and replaced by name but never removed or renamed, so
        // a profile only accumulated and an assistant could not clean up after itself. Both come FIRST:
        // they take 'name' and no sections, which the build path would otherwise read as "replace with
        // an empty report" — the destroy-on-replace trap.
        // final review #2 (2026-10-17): the operation is VerbOperations.report's — the one the approval dialog described
        var chosen = telamin.fluxtion.audit.analyser.analyser.mcp.VerbOperations.report(params);
        if (!chosen.ok()) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(chosen.error());
        var op = chosen.op();
        if (op == telamin.fluxtion.audit.analyser.analyser.mcp.VerbOperations.ReportOp.FINDING) {
            return exportFinding(resolvedPath,
                    params.get("recordIndex") instanceof Number n ? n.intValue() : null,
                    params.get("title") instanceof String s ? s : null,
                    params.get("graph") instanceof String s ? s : null,
                    !params.containsKey("topology") || Boolean.TRUE.equals(params.get("topology")), admission);
        }
        Object restore = params.get("restore");
        if (op == telamin.fluxtion.audit.analyser.analyser.mcp.VerbOperations.ReportOp.LIST_DELETED
                || op == telamin.fluxtion.audit.analyser.analyser.mcp.VerbOperations.ReportOp.RESTORE) {
            // PR #33 review (owner, 2026-09-27): a delete is recoverable; `restore: true` lists, a name restores
            if (op == telamin.fluxtion.audit.analyser.analyser.mcp.VerbOperations.ReportOp.LIST_DELETED) {
                var echo = new java.util.LinkedHashMap<String, Object>();
                echo.put("restorable", restorableReports());
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("report", "restorable", echo);
            }
            String restoreName = String.valueOf(restore);
            String refused = restoreReport(restoreName);
            if (refused != null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(refused);
            }
            var echo = new java.util.LinkedHashMap<String, Object>();
            echo.put("restored", restoreName);
            echo.put("reports", reportNames());
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("report", "restored", echo);
        }
        if (op == telamin.fluxtion.audit.analyser.analyser.mcp.VerbOperations.ReportOp.DELETE) {
            if (name == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "delete needs 'name' — reports: " + reportNames());
            }
            var doomed = reportByName(name);
            if (doomed == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "no report named '" + name + "' — reports: " + reportNames());
            }
            int sections = doomed.sections().size();
            removeReport(name);
            var echo = new java.util.LinkedHashMap<String, Object>();
            echo.put("deleted", name);
            echo.put("sections", sections);
            echo.put("remaining", reportNames());
            echo.put("restorable", "report {restore: \"" + name + "\"} brings it back into this project; the "
                    + "last " + telamin.fluxtion.audit.analyser.analyser.config.ReportBin.CAPACITY
                    + " deletions are kept on this machine");
            echo.put("note", "the report was moved to the recently-deleted list; any PDF already rendered from it "
                    + "is a separate file and is untouched");
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("report", "deleted", echo);
        }
        Object renameTo = params.get("rename");
        if (op == telamin.fluxtion.audit.analyser.analyser.mcp.VerbOperations.ReportOp.RENAME) {
            if (name == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "rename needs 'name' (the report to rename) — reports: " + reportNames());
            }
            String refused = renameReport(name, renameTo.toString());
            if (refused != null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(refused);
            }
            var echo = new java.util.LinkedHashMap<String, Object>();
            echo.put("renamed", name);
            echo.put("to", renameTo.toString());
            echo.put("reports", reportNames());
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("report", "renamed", echo);
        }

        // ---- CSV export of one table section from an EXISTING report --------------------------------
        Object csv = params.get("csv");
        if (op == telamin.fluxtion.audit.analyser.analyser.mcp.VerbOperations.ReportOp.CSV) {
            Integer sectionIdx = csv instanceof Number n ? n.intValue() : null;
            if (sectionIdx == null || name == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "csv export needs 'name' (an existing report) and 'csv' (a table section index)");
            }
            var spec = reportByName(name);
            if (spec == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "no report named '" + name + "' — reports: " + reportNames());
            }
            if (sectionIdx < 0 || sectionIdx >= spec.sections().size()
                    || spec.sections().get(sectionIdx).kind()
                       != telamin.fluxtion.audit.analyser.analyser.report.ReportSpec.Kind.TABLE) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "section " + sectionIdx + " of '" + name + "' is not a table");
            }
            if (resolvedPath == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "csv export needs 'path'");
            }
            var assembled = telamin.fluxtion.audit.analyser.analyser.report.ReportVerb
                    .assembleTable(spec.sections().get(sectionIdx), store, this::coverageForReport);
            try {
                Path out = Path.of(resolvedPath);
                writeReportOutput(out, telamin.fluxtion.audit.analyser.analyser.export.RecordExporter
                        .tableToCsv(assembled.table().columns(), assembled.table().rows())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8), admission);
                Map<String, Object> echo = new java.util.LinkedHashMap<>();
                echo.put("path", out.toAbsolutePath().toString());
                echo.put("rows", assembled.table().rows().size());
                echo.put("columns", assembled.table().columns().size());
                if (!assembled.notes().isEmpty()) echo.put("warnings", assembled.notes());
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("report", "wrote", echo);
            } catch (java.io.IOException e) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "could not write " + resolvedPath + ": " + e.getMessage());
            }
        }

        // ---- build/replace the named report ---------------------------------------------------------
        var parsed = telamin.fluxtion.audit.analyser.analyser.report.ReportVerb.parse(params, fp,
                telamin.fluxtion.audit.analyser.analyser.report.FilterSnapshot.of(filter));
        var existing = reportByName(parsed.spec().name());
        // owner 2026-10-18: a hosted call admitted without an approval writes only what was judged, here, on the EDT — a
        // report that appeared or changed meanwhile is refused, never replaced
        // #46: absent means UNCHANGED, not empty. Retitling a report, or adding a path to render its
        // PDF, used to wipe every section it had.
        var spec = parsed.onto(existing);
        boolean replaced = existing != null;
        putReport(spec);
        var receipt = admission == null ? null : new telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ReportReceipt(
                admission.generation(), reportOwnerKey(spec.name()),
                telamin.fluxtion.audit.analyser.analyser.config.ConfigStore.reportRevision(spec));
        // reveal what was just built, exactly as the graph verb reveals the Graph tab: the report is
        // a navigation surface and the human should see what the agent assembled
        if (reportsPanel != null) {
            sideTabs.setSelectedComponent(reportsPanel);
            reportsPanel.select(spec.name());
        }

        var resolution = telamin.fluxtion.audit.analyser.analyser.report.ReportResolver.resolve(
                spec, store.index(), loadedLogName(), logProvenance(), findings,
                new java.util.HashSet<>(graphTabs.graphNames()), focusNames(), filter);

        java.util.List<String> warnings = new java.util.ArrayList<>(parsed.warnings());
        for (var sr : resolution.sections()) {
            if (!sr.resolved()) warnings.add("section " + sr.index() + ": " + sr.reason());
            if (sr.warning() != null) warnings.add("section " + sr.index() + ": " + sr.warning());
        }

        Map<String, Object> echo = new java.util.LinkedHashMap<>();
        echo.put("name", spec.name());
        echo.put("title", spec.title());
        echo.put(replaced ? "replaced" : "created", true);
        echo.put("sections", spec.sections().size());
        if (replaced && !parsed.supplied().contains("sections")) {
            // #46: state the merge. A reply that said only "replaced" over an unchanged section count
            // is indistinguishable from one that quietly dropped them all.
            echo.put("sectionsKept", "no 'sections' in this call, so the existing " + spec.sections().size()
                    + " were kept along with the log and view they were written against — send "
                    + "'sections: []' to empty it deliberately");
        }
        // PR #51 review: the log the SECTIONS were written against. With #46 a call that sends no sections keeps them
        // and their fingerprint, so this used to name the log that happened to be open — while the line above said the
        // sections were kept with the log they were written against. The PDF's WRITTEN AGAINST row already read spec.
        echo.put("writtenAgainst", (spec.fingerprint() != null ? spec.fingerprint() : fp).describe());
        if (resolution.fingerprintMismatch() != null) echo.put("loadedLog", fp.describe());   // and what is open now
        if (resolution.summary() != null) echo.put("unresolved", resolution.summary());
        if (resolution.filterDifference() != null) echo.put("view", resolution.filterDifference());

        if (resolvedPath != null) {
            var render = renderReportPdf(spec, resolution, warnings);
            if (render != null) {
                try {
                    Path out = Path.of(resolvedPath);
                    writeReportOutput(out, render, admission);
                    echo.put("path", out.toAbsolutePath().toString());
                } catch (java.io.IOException e) {
                    // M68.4 (D-E3): the report WAS saved above — say so, so a refusal is not read as "nothing happened"
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            "report '" + spec.name() + "' was saved, but could not write " + resolvedPath + ": "
                                    + e.getMessage()).withReportReceipt(receipt);
                }
            }
        }
        if (!warnings.isEmpty()) echo.put("warnings", warnings);
        // D-MA0c: the reply carries the log's producer findings under the key `context` already uses
        var producer = sessionSnapshot().producerFindings();
        if (store != null && producer != null && !producer.isClean()) {
            echo.put("producer", producer.messages());
        }
        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("report", "applied", echo)
                .withReportReceipt(receipt);
    }

    private long reportApplyAnswer;
    private String reportApplyRefusal;

    /** Observe together, then ask the processor. No nested event loop occurs between its answer and the write. */
    private String admitReportWrite(Map<String, Object> params, String resolvedPath,
            telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportAdmission a) {
        var driver = session();
        String name = a.name() == null ? "report" : a.name();
        String requested = params.get("path") instanceof String p ? p : null;
        var now = hostedReportState.observe(a.generation(), name, requested);
        if (now == null) return "the project could not be observed for report admission";
        String actualRoot = null;
        try { if (now.root() != null) actualRoot = now.root().toRealPath().toString(); }
        catch (java.io.IOException ignored) { }
        String output = requested == null ? null
                : telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.newFileInside(now.output(), now.root());
        // The executor's resolved path must also be the bound destination; never trust a previous config read.
        if (requested != null && (resolvedPath == null || !Path.of(resolvedPath).toAbsolutePath().normalize()
                .equals(now.output() == null ? null : now.output().toAbsolutePath().normalize()))) output = null;
        long op = driver.nextOpId();
        reportApplyAnswer = 0;
        reportApplyRefusal = "the session did not answer the report admission";
        driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.HostedReportApplyRequested(
                op, a.generation(), a.projectGeneration(), digestOrNull(a.projectRoot()), digestOrNull(actualRoot),
                digestOrNull(a.output()), digestOrNull(output), a.inputDigest(),
                telamin.fluxtion.audit.analyser.analyser.llm.CanonicalJson.digest(params),
                digestOrNull(a.name()), a.expectRevision(), now.revision(), now.exists()));
        return reportApplyAnswer == op ? reportApplyRefusal : "the session did not answer the report admission";
    }

    private static String digestOrNull(String value) {
        return value == null ? null : telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(value);
    }

    private String reportOwnerKey(String name) {
        try {
            return projectRoot().toRealPath() + "\u0000" + session().processor().activeProject.generation() + "\u0000" + name;
        } catch (java.io.IOException | RuntimeException unknown) { return null; }
    }

    /** CREATE_NEW closes the last-component overwrite race for pre-allowed exports. */
    private void writeReportOutput(Path out, byte[] bytes,
            telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportAdmission admission) throws java.io.IOException {
        if (admission == null) {
            if (out.getParent() != null) Files.createDirectories(out.getParent());
            Files.write(out, bytes); return;
        }
        String current = telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.newFileInside(out, projectRoot());
        if (!java.util.Objects.equals(admission.output(), current) || current == null)
            throw new java.io.IOException("the admitted report output is no longer a new in-project file");
        Path bound = Path.of(current);
        Files.createDirectories(bound.getParent());
        if (!current.equals(telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.newFileInside(bound, projectRoot())))
            throw new java.io.IOException("the admitted report output changed before writing");
        Files.write(bound, bytes, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
    }

    /**
     * Coverage's graph facts belong to the UI, but its scoring is pure and shared with the action echo — and whether a
     * number may be printed at all is the SESSION's decision (independent review R2): the report used to decide that for
     * itself, knowing one of the four refusals, and exported a ratio the coverage verb refused. The store, the graph and
     * the claim are read here together, on the EDT, so the verdict describes exactly what is scored.
     */
    private telamin.fluxtion.audit.analyser.analyser.report.ReportVerb.CoverageData coverageForReport(
            boolean filtered) {
        var input = topologyPanel.hasTopology()
                ? new telamin.fluxtion.audit.analyser.analyser.topology.CoverageService.Input(
                        topologyPanel.fullTopology(), topologyPanel.authoredNodeIds(), topologyPanel.sourceResolver())
                : null;
        return telamin.fluxtion.audit.analyser.analyser.report.ReportCoverage.forReport(
                store, input, sessionSnapshot().claim(), filtered, filter);
    }

    /** Assemble what each section can show headlessly, and render (M33.3 — see recorded deviations). */
    private byte[] renderReportPdf(telamin.fluxtion.audit.analyser.analyser.report.ReportSpec spec,
                                   telamin.fluxtion.audit.analyser.analyser.report.ReportResolver.Resolution resolution,
                                   java.util.List<String> warnings) {
        var content = new java.util.ArrayList<telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent>();
        for (int i = 0; i < spec.sections().size(); i++) {
            var s = spec.sections().get(i);
            if (!resolution.sections().get(i).resolved()) {
                content.add(telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent.EMPTY);
                continue;
            }
            content.add(switch (s.kind()) {
                case FINDING, RECORD -> new telamin.fluxtion.audit.analyser.analyser.report
                        .ReportRenderer.SectionContent(null, recordLines(s.recordIndex()), null, null);
                case CHART -> {
                    GraphPanel panel = graphTabs.graphNamed(s.ref());
                    if (panel == null) {
                        yield telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent.EMPTY;
                    }
                    // M32.7: the chart's markers ride the PDF as a table under the picture
                    var mk = telamin.fluxtion.audit.analyser.analyser.report.ReportVerb
                            .markersTable(panel.currentMarkers());
                    warnings.addAll(mk.notes());
                    yield new telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent(
                            null, null,
                            new telamin.fluxtion.audit.analyser.analyser.report.FindingReport.Picture(
                                    "Trend · " + s.ref(), panel.scopeText(), panel.renderForReport(1200, 600)),
                            mk.table().rows().isEmpty() ? null : mk.table());
                }
                case TOPOLOGY -> {
                    // the review's gap table (M68.2): the focus is drawn off-screen; one that no longer resolves says why.
                    // #183: no focus is the whole authored graph, and a section that cannot be drawn says why in the
                    // reply too, not only on the page
                    boolean whole = s.ref() == null;
                    var focus = whole ? topologyPanel.renderWholeGraphForReport(1200, 800)
                            : topologyPanel.renderFocusForReport(s.ref(), 1200, 800);
                    String heading = whole ? "Topology · whole graph" : "Focus · " + s.ref();
                    if (focus == null) {
                        String why = whole ? (topologyPanel.hasTopology() ? "the loaded graph declares no authored node"
                                : "no graph is loaded — open the GraphML, then render the report again")
                                : "the focus is not defined, or names no node in the loaded graph";
                        warnings.add("section " + i + ": topology not rendered — " + why);
                        yield new telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent(
                                heading, java.util.List.of(why), null, null);
                    }
                    yield new telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent(null, null,
                            new telamin.fluxtion.audit.analyser.analyser.report.FindingReport.Picture(
                                    heading, focus.caption(), focus.image()), null);
                }
                case SERIES -> {
                    // the review's gap table (M68.2): drawn from the Graph tab's own extraction and chart, off-screen
                    var drawn = ReportSeriesPicture.of(store, s.call(), 1200, 600);   // the stored call decides; re-review N2
                    yield drawn.image() == null
                            ? new telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent(
                                    "Series", java.util.List.of(drawn.problem()), null, null)
                            : new telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent(null, null,
                                    new telamin.fluxtion.audit.analyser.analyser.report.FindingReport.Picture(
                                            "Series", drawn.caption(), drawn.image()), null);
                }
                case TABLE -> {
                    var assembled = telamin.fluxtion.audit.analyser.analyser.report.ReportVerb
                            .assembleTable(s, store, this::coverageForReport);
                    warnings.addAll(assembled.notes());
                    // M68.1 (D-E2): and onto the page, under the table, as the Reports tab already shows them
                    yield new telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent(
                            "Table", null, null, assembled.table(), assembled.notes());
                }
                case NARRATIVE ->
                        telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.SectionContent.EMPTY;
            });
        }
        return telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.render(
                spec, resolution, content,
                (logDisplayLocation == null ? "No log" : new File(logDisplayLocation).getName()) + " — " + snapshotNote(),
                TimeFormat.utc(System.currentTimeMillis()),
                store == null ? null : sessionSnapshot().producerFindings());   // D-MA0c: the log's findings are on the page
    }

    /** One record as evidence lines: the numbered node log, the same shape the finding report uses. */
    private java.util.List<String> recordLines(int row) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        LogRecord record = store.record(row);
        int n = 0;
        for (var nodeLog : record.nodeLogs()) {
            lines.add(String.format("%3d. %s", ++n,
                    telamin.fluxtion.audit.analyser.analyser.export.EvidenceText.nodeLine(nodeLog, "  ", "  ")));
        }
        if (record.eventToString() != null) lines.add(0, "event: " + record.eventToString());
        return lines;
    }

    /**
     * The Reports tab's export button (human parity with {@code report {path}}): the chooser IS the
     * consent, exactly like the finding export — a human-picked path never rides the exchange guard.
     */
    private void exportReportPdfWithChooser(String name) {
        var spec = reportByName(name);
        if (spec == null || store == null) return;
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Export report");
        fc.setSelectedFile(new File(name + ".pdf"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        var resolution = telamin.fluxtion.audit.analyser.analyser.report.ReportResolver.resolve(
                spec, store.index(), loadedLogName(), logProvenance(), findings,
                new java.util.HashSet<>(graphTabs.graphNames()), focusNames(), filter);
        java.util.List<String> warnings = new java.util.ArrayList<>();
        byte[] pdf = renderReportPdf(spec, resolution, warnings);
        try {
            Files.write(fc.getSelectedFile().toPath(), pdf);
            status.setText("Wrote " + fc.getSelectedFile().getName()
                    + (warnings.isEmpty() ? "" : " — " + warnings.size() + " note(s), see the panel"));
        } catch (java.io.IOException e) {
            javax.swing.JOptionPane.showMessageDialog(this, UiText.inert("Could not write: " + e.getMessage()),
                    "Export report", javax.swing.JOptionPane.ERROR_MESSAGE);
        }
    }

    private void exportFindingWithChooser() {
        int[] rows = tablePanel.selectedModelRows();
        if (rows.length == 0 || store == null) return;
        int row = rows[0];
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Export finding");
        fc.setSelectedFile(new File("finding-record-" + row + ".pdf"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        // the currently-selected graph goes in when one exists: on this path the user picked the tab, so
        // "is this plot relevant?" is a question they have already answered
        String graph = graphTabs.selectedGraphName();
        var result = exportFinding(fc.getSelectedFile().getAbsolutePath(), row, null, graph, true);
        if (result.ok()) {
            status.setText("Wrote " + fc.getSelectedFile().getName());
        } else {
            JOptionPane.showMessageDialog(this, UiText.inert(result.error()), "Export finding",
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * Assemble and write a finding report (M23.8).
     *
     * <p>Everything in it is taken from what is <b>on screen</b> rather than recomputed: the same
     * explanation the callout shows, the same node log the detail panel shows, a picture of the topology
     * as it is currently focused. A report assembled from a second, parallel query would be a document
     * that can disagree with the app it came from, which defeats the purpose of exporting evidence.
     */
    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult exportFinding(
            String path, Integer recordIndex, String title, String graphName, boolean withTopology) {
        return exportFinding(path, recordIndex, title, graphName, withTopology, null);
    }

    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult exportFinding(
            String path, Integer recordIndex, String title, String graphName, boolean withTopology,
            telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportAdmission admission) {
        if (path == null || path.isBlank()) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("'path' is required");
        }
        if (store == null) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("no log is loaded");
        }
        int row = recordIndex != null ? Math.max(0, Math.min(recordIndex, store.size() - 1))
                : firstSelectedModelRow();
        if (row < 0) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                    "no record selected — pass 'recordIndex' or select one first");
        }
        LogRecord record = store.record(row);
        var finding = findings.get(row);
        if (finding == null) {
            // the same kind the flags list reports for a record with no finding (a bare bookmark is a note)
            finding = new telamin.fluxtion.audit.analyser.analyser.report.Finding(row, "", null,
                    telamin.fluxtion.audit.analyser.analyser.report.Finding.FLAG_DEFAULT_KIND);
        }

        java.util.List<String> eventLines = new java.util.ArrayList<>();
        String raw = store.rawText(row);
        if (raw != null) {
            for (String line : raw.split("\n")) {
                // the node log has a section of its own below; repeating it here doubles the page count
                if (line.strip().startsWith("nodeLogs")) break;
                eventLines.add(line);
            }
        }

        java.util.List<String> nodeLogLines = new java.util.ArrayList<>();
        int n = 0;
        for (var nodeLog : record.nodeLogs()) {
            nodeLogLines.add(String.format("%3d. %s", ++n,
                    telamin.fluxtion.audit.analyser.analyser.export.EvidenceText.nodeLine(nodeLog, "  ", "  ")));
        }

        List<telamin.fluxtion.audit.analyser.analyser.report.FindingReport.Picture> pictures =
                new java.util.ArrayList<>();
        TopologyPanel.CycleViews views = new TopologyPanel.CycleViews(null, null);
        if (withTopology && topologyPanel.hasTopology()) {
            // rendered offscreen and fitted for the page, NOT screenshotted: a capture of the live panel
            // inherits whatever zoom and pan the user left it at, and the only way to make it look right
            // is to change what they are looking at
            views = topologyPanel.renderCycleViews(record, 1200, 800);
            if (views.trace() != null) {
                pictures.add(new telamin.fluxtion.audit.analyser.analyser.report.FindingReport.Picture(
                        "The cycle",
                        "Only the nodes this event reached, and the order they logged in.",
                        views.trace()));
            }
            if (views.wholeGraph() != null) {
                // H6: on a large processor the picture is the neighbourhood, not the estate, and the
                // caption says so and counts what it left out — a picture that quietly showed less than
                // its heading promised would be evidence of the wrong thing
                String caption = views.wholeNote() != null ? views.wholeNote()
                        : "The whole graph with that cycle lit. What stayed grey is what this event did "
                                + "not reach — which is the evidence for anything of the form "
                                + "\"the check never fired\".";
                pictures.add(new telamin.fluxtion.audit.analyser.analyser.report.FindingReport.Picture(
                        views.wholeNote() != null ? "Where it sits in the processor (neighbourhood)"
                                : "Where it sits in the processor",
                        caption, views.wholeGraph()));
            }
        }
        if (graphName != null && !graphName.isBlank()) {
            GraphPanel panel = graphTabs.graphNamed(graphName);
            if (panel == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "no graph named '" + graphName + "' — open graphs: " + graphTabs.graphNames());
            }
            // mark WHERE ON THE TREND this cycle is. Without it the reader has two artefacts — a plot and
            // a record — and has to join them by comparing the header timestamp to an axis by eye.
            // Cleared in a finally: a marker is about the record being diagnosed, not a property of the
            // graph, and leaving one behind would make the next reader think the app was still on it.
            String marker = record.logTime() == null ? null : "record #" + row;
            panel.setRecordMarker(record.logTime(), marker);
            java.awt.image.BufferedImage plot;
            try {
                plot = panel.renderForReport(1200, 600);   // M68.2: offscreen at page size, not the live tab
            } finally {
                panel.setRecordMarker(null, null);
            }
            pictures.add(new telamin.fluxtion.audit.analyser.analyser.report.FindingReport.Picture(
                    "Trend · " + graphName,
                    panel.scopeText() + (marker == null ? ""
                            : ". The dashed rule marks record " + row + " — the cycle this finding is about."),
                    plot));
        }

        String heading = title != null && !title.isBlank() ? title
                : (record.event() == null ? "Record " + row : record.event() + " · record " + row);
        var evidence = new telamin.fluxtion.audit.analyser.analyser.report.FindingReport.Evidence(
                heading, finding,
                (logDisplayLocation == null ? "No log" : new File(logDisplayLocation).getName()) + " — " + snapshotNote(),
                config.selectedEventProcessor,
                record.logTime() == null ? null : TimeFormat.utc(record.logTime()),
                record.eventToString(), eventLines, nodeLogLines, pictures,
                // when the analysis was made, not when the event happened — the two are months apart on
                // an archived log, and a report that only carries the second reads as if it were live
                TimeFormat.utc(System.currentTimeMillis()));

        try {
            Path out = Path.of(path);
            writeReportOutput(out, telamin.fluxtion.audit.analyser.analyser.report.FindingReport.render(evidence), admission);
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            echo.put("path", out.toAbsolutePath().toString());
            echo.put("recordIndex", row);
            echo.put("title", heading);
            echo.put("hasExplanation", finding.hasNote());
            echo.put("hasFix", finding.hasFix());
            echo.put("cycleView", views.trace() != null);
            echo.put("wholeGraphView", views.wholeGraph() != null);
            echo.put("graph", graphName == null || graphName.isBlank() ? null : graphName);
            echo.put("pages", pictures.size());
            // a topology that has no node from this record is a disagreement between the two, not an empty
            // cycle — silently omitting the picture would leave the reader wondering where it went. M68.1
            // re-review R3: it states the disagreement; it used to conclude "a different build".
            if (withTopology && topologyPanel.hasTopology() && views.trace() == null) {
                echo.put("warning", telamin.fluxtion.audit.analyser.analyser.topology.MismatchWording
                        .findingHasNoDeclaredNode());
            }
            // an empty finding still produces a valid report; say so rather than let the caller assume
            // the explanation made it in
            if (finding.isEmpty()) {
                echo.put("note", "no explanation is recorded for this record — write one with "
                        + "flag {recordIndexes:[" + row + "], note:\"…\", fix:\"…\"} and export again");
            }
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("report", "wrote", echo);
        } catch (java.io.IOException e) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                    "could not write " + path + ": " + e.getMessage());
        }
    }

    /** The first selected record's model row, falling back to the topology cursor; -1 if neither. */
    private int firstSelectedModelRow() {
        int[] rows = tablePanel.selectedModelRows();
        if (rows.length > 0) return rows[0];
        if (!topologyPanel.hasTopology()) return -1;
        Object idx = topologyPanel.cursorState().get("recordIndex");
        return idx instanceof Integer i ? tablePanel.modelRowAt(i) : -1;
    }

    /** A top-level menu by name, case-insensitively — the menu bar is small and this keeps callers simple. */
    private javax.swing.JMenu topLevelMenu(String name) {
        javax.swing.JMenuBar bar = getJMenuBar();
        if (bar == null || name == null) return null;
        for (int i = 0; i < bar.getMenuCount(); i++) {
            javax.swing.JMenu m = bar.getMenu(i);
            if (m != null && m.getText() != null && m.getText().equalsIgnoreCase(name.strip())) return m;
        }
        return null;
    }

    private java.util.List<String> topLevelMenuNames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        javax.swing.JMenuBar bar = getJMenuBar();
        for (int i = 0; bar != null && i < bar.getMenuCount(); i++) {
            if (bar.getMenu(i) != null) names.add(bar.getMenu(i).getText());
        }
        return names;
    }

    private void exportRecords(boolean yaml) {
        if (store == null || filter == null) return;
        if (yaml && RecordExporter.yamlRefusal(store) != null) {
            JOptionPane.showMessageDialog(this, UiText.inert("Not exported: " + RecordExporter.yamlRefusal(store)),
                    "Export", JOptionPane.WARNING_MESSAGE);
            return;
        }
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new File(yaml ? "records.yaml" : "records.csv"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path out = fc.getSelectedFile().toPath();
        final LogStore s = store;
        final FilterState f = filter;
        Background.run(
                () -> {
                    String content = yaml ? RecordExporter.toYaml(s, f) : RecordExporter.toCsv(s, f);
                    try {
                        java.nio.file.Files.writeString(out, content);
                    } catch (java.io.IOException ex) {
                        throw new RuntimeException(ex);
                    }
                    return out;
                },
                p -> JOptionPane.showMessageDialog(this, UiText.inert("Exported to " + p)),
                err -> JOptionPane.showMessageDialog(this, UiText.inert("Export failed: " + rootMessage(err)),
                        "Export", JOptionPane.ERROR_MESSAGE));
    }

    private JMenu buildThemeMenu() {
        JMenu menu = new JMenu("Theme");
        ButtonGroup group = new ButtonGroup();
        for (String t : ThemeManager.THEMES) {
            JRadioButtonMenuItem item = UiText.radioMenuItem(t);
            item.setSelected(t.equals(config.theme));
            item.addActionListener(e -> applyTheme(t));
            group.add(item);
            menu.add(item);
        }
        return menu;
    }

    private void applyTheme(String theme) {
        ThemeManager.apply(theme);
        SwingUtilities.updateComponentTreeUI(this);
        if (assistantWindow != null) SwingUtilities.updateComponentTreeUI(assistantWindow);   // OA-2: the popout too
        detailPanel.refresh();     // re-colour with the theme-appropriate palette
        reportsPanel.rerender();   // the reading surface and report callouts use explicit theme-derived colours
        renderProducerFindings(false); // re-colour finding cards and severity labels on a theme switch
        sourcePanel.refresh();
        topologyPanel.refreshTheme();
        // these hold explicit colours derived from the OLD theme: updateComponentTreeUI keeps the value
        // it was given, so a stale tint survives a theme switch unless it is recomputed
        UiTheme.applyControlSurface(filterBar);
        if (navRail != null) navRail.refreshTheme();
        if (projectPanel != null) projectPanel.refreshTheme();   // owner, 2026-08-27: rows are painted from UiTheme at render time
        refreshMcpIndicator();                                  // D-AI9: its colour is explicit too, so it must be recomputed
        eventFilterPanel.refreshTheme();                          // section border + group headers likewise
        hiddenLine.refreshTheme();                                // the filter lines' muted ink likewise
        tablePanel.emptyState().refreshTheme();
        renderRecordsView(sessionSnapshot());                     // the title's border, the toggle's badge, the row inks
        assistantPanel.themeChanged();           // M74 P2/UX: the one transcript re-styles (§5.9)
        repaint();                 // charts read the theme on paint
        config.theme = theme;
        saveConfigQuietly();
    }

    private void showHelp() {
        JDialog dialog = new JDialog(this, "User guide", false);
        dialog.add(new HelpPanel());
        dialog.setSize(820, 640);
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    private void showReleaseNotes() {
        JTextArea ta = new JTextArea(ReleaseNotes.changelog());
        ta.setEditable(false);
        ta.setFont(new java.awt.Font("Monospaced", java.awt.Font.PLAIN, 12));
        ta.setCaretPosition(0);
        JDialog dialog = new JDialog(this, "Release notes", false);
        dialog.add(new JScrollPane(ta));
        dialog.setSize(660, 560);
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    /** After an upgrade to a released build, show the new version's changelog section once. */
    public void maybeShowWhatsNew() {
        if (ReleaseNotes.isDevBuild()) return;         // don't nag from the IDE or a -SNAPSHOT build
        String current = ReleaseNotes.version();
        String previous = config.lastRunVersion;
        if (current.equals(previous)) return;
        config.lastRunVersion = current;
        saveConfigQuietly();
        if (previous == null || previous.isBlank()) return;   // fresh install, not an upgrade
        String section = ReleaseNotes.sectionFor(current);
        if (section.isBlank()) return;
        JTextArea ta = new JTextArea(section);
        ta.setEditable(false);
        ta.setLineWrap(true);
        ta.setWrapStyleWord(true);
        ta.setCaretPosition(0);
        JScrollPane sp = new JScrollPane(ta);
        sp.setPreferredSize(new Dimension(520, 320));
        JOptionPane.showMessageDialog(this, sp, "What's new in " + current, JOptionPane.INFORMATION_MESSAGE);
    }

    /**
     * Narrow every view to records mentioning {@code instanceId}, from the topology's node menu (M21.5).
     * Routed through the existing search field rather than poking {@link FilterState} directly, so the
     * filter box shows what is being filtered and the user can edit or clear it as usual — the same
     * free-text scan, which is slow on a large log by nature.
     */
    private void filterToInstance(String instanceId) {
        if (filter == null || instanceId == null) return;
        filter.setText(instanceId);              // the Search box follows the snapshot (renderRecordsView)
        status.setText("Filtered to records mentioning " + instanceId + " — clear the search box to undo.");
    }

    private void openNodeSource(String instanceId, String method) {
        sourcePanel.openInstance(instanceId, method);
        if (sideTabs != null) sideTabs.setSelectedComponent(sourcePanel);
    }

    /** Files dropped on either the start page or an open workspace use the normal open entrances. */
    private void installFileDrop() {
        TransferHandler handler = new TransferHandler() {
            @Override public boolean canImport(TransferSupport s) {
                return s.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }

            @Override public boolean importData(TransferSupport s) {
                if (!canImport(s)) return false;
                try {
                    Transferable t = s.getTransferable();
                    @SuppressWarnings("unchecked")
                    List<File> files = (List<File>) t.getTransferData(DataFlavor.javaFileListFlavor);
                    return openDroppedFiles(files);
                } catch (Exception error) {
                    status.setText("Could not read dropped files: " + error.getMessage());
                    startPanel.showOperationFeedback("Could not read dropped files: " + error.getMessage());
                }
                return false;
            }
        };
        setTransferHandler(handler);
        workspaceCards.setTransferHandler(handler);
        startPanel.setTransferHandler(handler);
        installTextFileDrop(startPanel, handler);
    }

    /** Swing text components have their own native drop target, so the ancestor never sees a file drop. */
    private void installTextFileDrop(java.awt.Container parent, TransferHandler files) {
        for (java.awt.Component child : parent.getComponents()) {
            if (child instanceof javax.swing.text.JTextComponent text) {
                TransferHandler original = text.getTransferHandler();
                text.setTransferHandler(new TransferHandler() {
                    @Override public boolean canImport(TransferSupport support) {
                        return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
                                || original != null && original.canImport(support);
                    }
                    @Override public boolean importData(TransferSupport support) {
                        return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
                                ? files.importData(support)
                                : original != null && original.importData(support);
                    }
                });
            }
            if (child instanceof java.awt.Container nested) installTextFileDrop(nested, files);
        }
    }

    enum DropKind { BUNDLE, GRAPHML, DESIGN, PROMPT_PACK, LOG }

    static DropKind dropKind(String fileName) {
        if (fileName == null) return DropKind.LOG;
        String lower = fileName.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".fexp")) return DropKind.BUNDLE;
        if (lower.endsWith(".graphml")) return DropKind.GRAPHML;
        if (lower.endsWith(".xml")) return DropKind.DESIGN;
        if (lower.endsWith(".md")) return DropKind.PROMPT_PACK;   // M74 P2: a start-page prompt pack (owner, 2026-10-17)
        return DropKind.LOG; // preserve the file chooser's support for audit logs with unusual names
    }

    private boolean openDroppedFiles(List<File> files) {
        if (files == null || files.isEmpty()) return false;
        var selected = new java.util.EnumMap<DropKind, Path>(DropKind.class);
        var ignored = new java.util.ArrayList<String>();
        for (File file : files) {
            if (selected.putIfAbsent(dropKind(file.getName()), file.toPath()) != null)
                ignored.add(file.getName());
        }
        if (selected.containsKey(DropKind.PROMPT_PACK)) {
            if (files.size() != 1) {
                status.setText("Drop a prompt pack (.md) by itself; no files from this mixed drop were opened.");
                startPanel.showOperationFeedback(status.getText());
                return false;
            }
            dropPromptPack(selected.get(DropKind.PROMPT_PACK));
            return true;
        }
        if (selected.containsKey(DropKind.BUNDLE)) {
            if (files.size() != 1) {
                status.setText("Drop an .fexp by itself; no files from this mixed drop were opened.");
                startPanel.showOperationFeedback(status.getText());
                return false;
            }
            loadExperiment(selected.get(DropKind.BUNDLE));
            return true;
        }
        boolean opened = false;
        Path design = selected.get(DropKind.DESIGN);
        if (design != null) {
            sessionInteractive = true;
            clearSpotlightHere();
            var result = actionControl.openDesign(design.toString());
            if (result.ok()) {
                opened = true;
                showWorkspace(false);
                sideTabs.setSelectedComponent(sourcePanel);
            } else status.setText(result.error());
        }
        Path graph = selected.get(DropKind.GRAPHML);
        if (graph != null) {
            sessionInteractive = true;
            topologyPanel.load(graph);
            if (topologyPanel.hasGraph()) {
                opened = true;
                showWorkspace(false);
                sideTabs.setSelectedComponent(topologyPanel);
            }
        }
        Path log = selected.get(DropKind.LOG);
        if (log != null) {
            openFile(log, OpenRequest.HUMAN);
            opened = true;
        }
        if (!ignored.isEmpty()) {
            status.setText("Opened the first file of each type. Ignored: " + String.join(", ", ignored));
            startPanel.showOperationFeedback(status.getText());
        }
        return opened;
    }

    /**
     * M74 P2 (owner request 2026-10-17): the person dropped a Markdown prompt pack. The parse is PURE
     * ({@link telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack}); at most one byte past the cap is read, so an
     * oversize file is refused without reading it whole. The pack lives in this window's memory only; the session decides
     * which list is in force.
     */
    void dropPromptPack(Path file) {
        // review P2 N-c: read OFF the event thread (a slow or blocking file never freezes the window)
        Background.run(() -> readPromptPack(file), this::promptPackRead, err -> promptPackRead(
                new telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Result(null,
                        new telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Refusal(0,
                                telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Cause.NOT_READABLE))));
    }

    /** How many dropped packs have been read and reported (a frame test waits on it). */
    volatile int promptPacksRead;

    /**
     * Review P2 N-c: a dropped pack's bytes — only an ordinary file (a folder, device or pipe is refused before any read,
     * so nothing can block on it), at most one byte past the cap, and a failed read said as that.
     */
    static telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Result readPromptPack(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return new telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Result(null,
                    new telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Refusal(0,
                            telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Cause.NOT_A_FILE));
        }
        byte[] bytes;
        try (var in = Files.newInputStream(file)) {
            bytes = in.readNBytes(telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.MAX_BYTES + 1);
        } catch (java.io.IOException e) {
            return new telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Result(null,
                    new telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Refusal(0,
                            telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Cause.NOT_READABLE));
        }
        return telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.parse(bytes);
    }

    private void promptPackRead(telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Result result) {
        long ref = 0;
        if (result.ok()) {
            ref = promptPackNext++;
            promptPacks.put(ref, result.pack());
            while (promptPacks.size() > 4) promptPacks.remove(promptPacks.keySet().iterator().next());
        }
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPromptPackDropped(ref,
                result.ok() ? null : result.refusal().cause(), result.ok() ? 0 : result.refusal().line()));
        promptPacksRead++;
    }

    /** Routing rule for dropped files — {@code .graphml} goes to the Topology tab. */
    static boolean isGraphml(String fileName) {
        return fileName != null && dropKind(fileName) == DropKind.GRAPHML;
    }

    private void buildMenu() {
        JMenuBar bar = new JMenuBar();
        JMenu projectMenu = new JMenu("Project");
        JMenu sources = new JMenu("Sources");
        JMenu audit = new JMenu("Audit log");
        for (String page : List.of("Source roots", "Event processor", "Maven repos")) {
            JMenuItem item = UiText.menuItem(page + "…");
            item.addActionListener(e -> ConfigPanel.show(this, config, this::onConfigChanged,
                    this::readerSummaries, page));
            sources.add(item);
        }
        sources.addSeparator();
        JMenuItem open = new JMenuItem("Open log…");
        open.addActionListener(e -> chooseFile());
        audit.add(open);
        audit.add(recentMenu);
        JMenuItem openS3 = new JMenuItem("Open log from S3…");
        openS3.addActionListener(e -> chooseS3());
        audit.add(openS3);
        // Acquisition lives on the menu for the resource it changes.
        JMenuItem addCsv = new JMenuItem("Add series from CSV…");
        addCsv.setToolTipText("Plot an external (timestamp, value) CSV — e.g. agent-parsed FIX data — "
                + "beside the audit-derived series. The clock domain is declared, never guessed.");
        addCsv.addActionListener(e -> addExternalSeries());
        audit.add(addCsv);
        JMenuItem openGraphml = new JMenuItem("Open GraphML…");
        openGraphml.setToolTipText("Open a processor's .graphml topology");
        openGraphml.addActionListener(e -> {
            sessionInteractive = true;      // R4-F2: Sources ▸ Open GraphML goes straight to the chooser, not via the helper
            topologyPanel.chooseFile();
            if (sideTabs != null) sideTabs.setSelectedComponent(topologyPanel);
        });
        sources.add(openGraphml);
        sources.add(recentGraphmlMenu);
        JMenuItem openDesign = new JMenuItem("Open design…");
        openDesign.addActionListener(e -> chooseDesignFile(false));
        sources.add(openDesign);
        JMenuItem openDiagnostics = new JMenuItem("Open producer diagnostics…");
        openDiagnostics.addActionListener(e -> chooseDesignFile(true));
        sources.add(openDiagnostics);
        JMenuItem findGraphml = new JMenuItem("Find GraphML in source roots\u2026");
        findGraphml.setToolTipText("List the .graphml files under your source roots, ranked by how "
                + "well each fits the open log. Nothing is opened until you pick one.");
        findGraphml.addActionListener(e -> chooseDiscoveredGraph());
        sources.add(findGraphml);
        // M35.1 — the counterparts the File menu never had. Until now the only way back to a clean
        // app was to restart it, and opening a second log left the first log's graph on screen.
        closeLogItem.setToolTipText("Close the log and everything derived from it. Named graphs, "
                + "focuses and reports are profile state and stay — they will say why they cannot resolve.");
        // R3-B1: a person asked. M44.3b: and the processor hears that they asked, so a pending open is superseded
        closeLogItem.addActionListener(e -> { sessionInteractive = true;
            requestClose(telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CloseRequested.Target.LOG);
            closeLog(); });
        audit.add(closeLogItem);
        closeGraphItem.setToolTipText("Close the loaded .graphml topology, leaving the log open");
        closeGraphItem.addActionListener(e -> { sessionInteractive = true;
            requestClose(telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CloseRequested.Target.GRAPH);
            closeGraph(); });
        sources.add(closeGraphItem);
        resetItem.setToolTipText("Close both — back to a fresh start (the project profile is kept)");
        resetItem.addActionListener(e -> { sessionInteractive = true;
            requestClose(telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CloseRequested.Target.ALL);
            resetAll(); });
        rebuildRecentMenu();

        // Project actions change the profile in force; source and log actions have separate homes.
        projectMenu.add(openProjectItem());
        projectMenu.add(recentProjectsMenu);
        // A log and a topology together are a PROJECT-level act -- the pair you work on, opened as one
        // -- so it sits with the project's own open and close rather than beside either single file
        // (owner, 2026-09-30, after it first landed on Audit log and then on Sources).
        JMenuItem recentPair = new JMenuItem("Open recent log and topology…");
        recentPair.setToolTipText("Choose from the audit logs and topologies opened inside this "
                + "project — either, both or neither");
        recentPair.addActionListener(e -> openRecentPair());
        projectMenu.add(recentPair);
        projectMenu.add(newProjectFromTemplateItem());
        projectMenu.add(newProjectItem());
        saveProjectAsItem.addActionListener(e -> saveProjectAs());
        saveProjectAsItem.setToolTipText("Fork these settings to another project. There is no plain "
                                         + "Save — project edits persist as you make them.");
        projectMenu.add(saveProjectAsItem);
        closeProjectItem.addActionListener(e -> closeProject());
        projectMenu.add(closeProjectItem);
        projectMenu.addSeparator();
        projectMenu.add(resetItem);
        projectMenu.addSeparator();
        projectMenu.add(analysesMenu);          // M38.4: recall a saved analysis — the UI half of the offer
        rebuildAnalysesMenu();

        followMenuItem = new JCheckBoxMenuItem("Follow (tail)");
        followMenuItem.setToolTipText("Poll the open local file for newly-appended records and auto-scroll");
        followMenuItem.setEnabled(false);
        followMenuItem.addActionListener(e -> setFollowing(followMenuItem.isSelected()));
        audit.add(followMenuItem);
        audit.addSeparator();
        JMenuItem exportCsv = new JMenuItem("Export records (CSV)…");
        exportCsv.addActionListener(e -> exportRecords(false));
        audit.add(exportCsv);
        JMenuItem exportYaml = new JMenuItem("Export records (YAML)…");
        exportYaml.addActionListener(e -> exportRecords(true));
        audit.add(exportYaml);
        projectMenu.addSeparator();
        JMenuItem settings = new JMenuItem("Settings…");
        settings.addActionListener(e -> ConfigPanel.show(this, config, this::onConfigChanged, this::readerSummaries, null, settingsStartDir()));
        projectMenu.add(settings);
        JMenuItem exportSettings = new JMenuItem("Export settings…");
        exportSettings.setToolTipText("Share your analysis setup — roots, event processors, graphs (never your API key)");
        exportSettings.addActionListener(e -> exportSettings());
        projectMenu.add(exportSettings);
        JMenuItem importSettings = new JMenuItem("Import settings…");
        importSettings.setToolTipText("Load a shared analysis setup from a .fluxtion-settings file");
        importSettings.addActionListener(e -> importSettings());
        projectMenu.add(importSettings);
        projectMenu.addSeparator();
        JMenuItem exit = new JMenuItem("Exit");
        exit.addActionListener(e -> onExit());
        projectMenu.add(exit);

        bar.add(projectMenu);
        bar.add(sources);
        bar.add(audit);
        bar.add(buildRecordsMenu());
        // Columns is no longer a top-level menu: it lives on the nav rail and on the table's right-click,
        // which is where you are when you notice a column is missing
        bar.add(buildThemeMenu());
        bar.add(buildAiMenu());

        JMenu help = new JMenu("Help");
        // M36.1: the start page is a STATE, and the state is "no log open" — so anyone who has ever
        // opened a log reaches it only by closing one, and a returning user whose last log reopens at
        // launch never sees it at all. This recalls it without closing anything; the page shows its own
        // way back while a log is loaded, so it stays a place you visit rather than a mode you are in.
        JMenuItem startPage = new JMenuItem("Start page");
        startPage.addActionListener(e -> showStartPage());
        help.add(startPage);
        help.addSeparator();
        JMenuItem guide = new JMenuItem("User guide");
        guide.addActionListener(e -> showHelp());
        help.add(guide);
        JMenuItem releaseNotes = new JMenuItem("Release notes");
        releaseNotes.addActionListener(e -> showReleaseNotes());
        help.add(releaseNotes);
        JMenuItem about = new JMenuItem("About");
        about.addActionListener(e -> JOptionPane.showMessageDialog(this,
                UiText.inert("Fluxtion Audit Log Analyser\nVersion " + ReleaseNotes.version()
                        + "\nReads machine-readable Fluxtion event-audit logs."),
                "About", JOptionPane.INFORMATION_MESSAGE));
        help.add(about);
        bar.add(help);
        setJMenuBar(bar);
    }

    /**
     * M43.1 — the AI menu (D-AI1: the Project panel STATES what is in force, this menu ACTS).
     *
     * <p>Everything here was reachable and almost none of it was findable: MCP setup lived in Settings
     * and on the Start page, which only appears via Help ▸ Start page — invisible mid-session, which is
     * exactly when someone thinks to connect an LLM.
     *
     * <p>Two rules hold this together. Every item OPENS the one owner of a setting or is BOUND to its
     * value, never keeping a copy (D-AI2) — settings in two places drift, which is why KnownKeys exists.
     * And an item whose precondition is missing is DISABLED WITH A REASON rather than opening a dialog
     * that explains itself after the click (D-AI3); M35 spent a milestone removing six such modals, and a
     * new menu is the likeliest place to reintroduce them. Nothing here RUNS anything (D-AI4).
     */
    private JMenu buildAiMenu() {
        JMenu ai = new JMenu("AI");

        // M77-2 (spec-ai-setup-wizard.md §5 entry 3): the one door, first. M77-4 (§14.4): it replaces Connect an AI
        // client…, and opens at Your own AI client when one is set up; the client dialog is behind its More options…
        JMenuItem setUpAi = new JMenuItem(telamin.fluxtion.audit.analyser.analyser.session.AiSetupLines.SET_UP_LINK);
        setUpAi.setToolTipText("Choose how AI works here: no AI, your own client, Claude inside, or both");
        setUpAi.addActionListener(e -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                .AiSetupRequested(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Origin.CONNECT)));
        ai.add(setUpAi);

        // BOUND, not copied: it reads the same field Settings ▸ Assistant renders. M77-3 (§9.2, OD-77.4): a press is the
        // person's ask, reported; actionListener decides — on asks for the confirmation first, off is at once
        JCheckBoxMenuItem transport = new JCheckBoxMenuItem("External MCP/REST access");
        transport.addActionListener(e -> {
            requestExternalAccess(transport.isSelected(),
                    telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AccessOrigin.MENU);
            transport.setSelected(config.assistantActionsRest);   // the box follows the setting, never the press
        });
        ai.add(transport);

        ai.addSeparator();
        // CA-1: the one owner of the compiler-account connection (D-AI2). The dialog signs in, reads usage and
        // revokes its own device; it does not sign Maven builds in (D-AI4). RAPID-OFF: it is the only
        // account-management entry — the Fluxtion API key item, its dialog and its key store are retired
        JMenuItem compilerAccount = new JMenuItem("Compiler account…");
        compilerAccount.setToolTipText("Connect a compiler account by signing in through your browser; see its plan "
                + "and credits, disconnect, or revoke this device");
        compilerAccount.addActionListener(e -> openCompilerAccount());
        ai.add(compilerAccount);

        ai.addSeparator();
        JMenuItem runbooks = new JMenuItem("Runbooks…");
        runbooks.addActionListener(e -> PointerDialog.runbooks(this, config, this::onProfileEdited, projectRoot(), profileFile()));
        ai.add(runbooks);
        JMenuItem glossary = new JMenuItem("Domain glossary…");
        glossary.addActionListener(e -> PointerDialog.glossary(this, config, this::onProfileEdited, projectRoot(), profileFile()));
        ai.add(glossary);

        // M48.7 / R10: the session's posture is SET by either party; derivation is only the default. These
        // items are BOUND to the one handoff state (D-AI2) — painted from it each time the menu opens, the
        // same state an agent reads in context.handoff and writes with `open {posture | record}`.
        // Owner feedback (2026-10-17): the person reads WORK MODE — Investigate / Build; the API keeps its words
        // (open {posture: research|authoring|derived}, context.handoff.posture), and menu:AI:Posture still lights this
        ai.addSeparator();
        JMenu postureMenu = new JMenu("Work mode");
        postureMenu.setToolTipText("What this session is for — investigating a system, or building one; an AI client "
                + "you connect reads the same choice");
        JRadioButtonMenuItem postureResearch = new JRadioButtonMenuItem("Investigate");
        postureResearch.addActionListener(e -> applyHandoffFromMenu(Map.of("posture", "research")));
        JRadioButtonMenuItem postureAuthoring = new JRadioButtonMenuItem("Build");
        postureAuthoring.addActionListener(e -> applyHandoffFromMenu(Map.of("posture", "authoring")));
        JRadioButtonMenuItem postureDerived = UiText.radioMenuItem("Guess from what is open");
        postureDerived.addActionListener(e -> applyHandoffFromMenu(Map.of("posture", "derived")));
        postureMenu.add(postureResearch);
        postureMenu.add(postureAuthoring);
        postureMenu.add(postureDerived);
        ai.add(postureMenu);
        JMenuItem placeRecord = new JMenuItem("Place mode-selector record…");
        placeRecord.setToolTipText("Put the authoring mode selector's --json record on the shared canvas — "
                + "the analyser shows it and serves it in context; it never starts the selector itself");
        placeRecord.addActionListener(e -> placeHandoffRecordFromFile());
        ai.add(placeRecord);
        JMenuItem clearRecord = new JMenuItem("Clear mode-selector record");
        clearRecord.addActionListener(e -> applyHandoffFromMenu(Map.of("clear", "record")));
        ai.add(clearRecord);

        ai.addSeparator();
        JMenuItem exchange = new JMenuItem("Report exchange directory…");
        exchange.addActionListener(e -> ConfigPanel.show(this, config, this::onConfigChanged,
                this::readerSummaries, "Assistant"));
        ai.add(exchange);
        JMenuItem showExchange = new JMenuItem("Show exchange directory");
        showExchange.addActionListener(e -> revealPath(AiMenuModel.exchangePath(config)));
        ai.add(showExchange);

        ai.addSeparator();
        JMenuItem docs = new JMenuItem("Working with AI (docs)");
        docs.addActionListener(e -> openDocsPage("ai-and-runbooks/"));
        ai.add(docs);

        // D-AI3: state the remedy on the item, so the reason is read BEFORE the click, not after it
        ai.addMenuListener(new javax.swing.event.MenuListener() {
            @Override public void menuSelected(javax.swing.event.MenuEvent e) {
                // every decision here is AiMenuModel's; this method only paints them, so D-AI3 is
                // pinned by test rather than by whoever last edited this listener
                transport.setSelected(AiMenuModel.transportTicked(config));
                AiMenuModel.Item pointers = AiMenuModel.pointers(project.hasProject());
                for (JMenuItem item : new JMenuItem[]{runbooks, glossary}) {
                    item.setEnabled(pointers.enabled());
                    item.setToolTipText(UiText.tooltip(pointers.tooltip()));
                }
                AiMenuModel.Item exchange = AiMenuModel.showExchange(config);
                showExchange.setEnabled(exchange.enabled());
                showExchange.setToolTipText(UiText.tooltip(exchange.tooltip()));
                // M48.7: painted from the handoff state, never remembered here (D-AI2)
                var set = handoff.posture();
                var derived = telamin.fluxtion.audit.analyser.analyser.llm.CanvasHandoff.derive(project.hasProject());
                postureDerived.setText("Guess from what is open — now " + derived.words());
                postureDerived.setSelected(set == null);
                postureResearch.setSelected(set != null && set.posture()
                        == telamin.fluxtion.audit.analyser.analyser.llm.CanvasHandoff.Posture.RESEARCH);
                postureAuthoring.setSelected(set != null && set.posture()
                        == telamin.fluxtion.audit.analyser.analyser.llm.CanvasHandoff.Posture.AUTHORING);
                clearRecord.setEnabled(handoff.record() != null);
                clearRecord.setToolTipText(handoff.record() == null
                        ? "No record is on the canvas — AI ▸ Place mode-selector record… puts one there"
                        : UiText.tooltip("Remove the record " + handoff.record().setBy().label() + " placed"));
            }
            @Override public void menuDeselected(javax.swing.event.MenuEvent e) { }
            @Override public void menuCanceled(javax.swing.event.MenuEvent e) { }
        });
        return ai;
    }

    /** The showing items of an open menu, top to bottom: {text, bounds relative to the window}. Separators have no text and are skipped. */
    static java.util.List<Map<String, Object>> menuItemBounds(javax.swing.JMenu menu, java.awt.Rectangle windowOnScreen) {
        java.util.List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (java.awt.Component c : menu.getPopupMenu().getComponents()) {
            if (!(c instanceof JMenuItem item) || !item.isShowing() || item.getText() == null || item.getText().isBlank()) continue;
            java.awt.Point at = item.getLocationOnScreen();
            Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("text", item.getText());
            one.put("enabled", item.isEnabled());
            one.put("bounds", Map.of("x", at.x - windowOnScreen.x, "y", at.y - windowOnScreen.y,
                    "width", item.getWidth(), "height", item.getHeight()));
            items.add(one);
        }
        return items;
    }

    // ---- M64: the spotlight ------------------------------------------------------------------------

    /**
     * The glass pane. The ONLY place a spotlight exists (D-SP4): nothing here is read by the config, the
     * profile, a saved graph or a report, so a restart shows none and none can leak into an artefact.
     */
    private final SpotlightOverlay spotlight = new SpotlightOverlay(this::spotlightDismissed);

    /** M69: true while the walk lights or clears its OWN spotlight, so that is not reported as the walk ending. */
    private boolean walkOwnSpotlight;
    /** Dynamic effect origin, restored synchronously; never left ambient while a reader runs. */
    private long walkViewChangeTicket = -1;

    /** M69: performs what walkPlayback asks; decides nothing (spec-spotlight-walks.md §3.8). */
    private final WalkPresenter walkPresenter = new WalkPresenter(new WalkPresenter.Frame() {
        @Override public telamin.fluxtion.audit.analyser.analyser.config.AppConfig config() { return config; }
        @Override public LogStore store() { return store; }
        @Override public telamin.fluxtion.audit.analyser.analyser.filter.FilterState filter() { return filter; }
        @Override public GraphTabs graphs() { return graphTabs; }
        @Override public TopologyPanel topology() { return topologyPanel; }
        @Override public void selectTab(String tab) { selectSideTab(tab); if (sideTabs != null) sideTabs.validate(); }
        @Override public boolean selectRecord(int modelRow) { return tablePanel.selectModelRow(modelRow); }
        @Override public boolean recordSelected(int modelRow) {
            int[] rows = tablePanel.selectedModelRows();
            return rows.length == 1 && rows[0] == modelRow;
        }
        @Override public java.util.List<String> runBasisNow() {
            return walkRunBasisNow();
        }
        @Override public SpotlightTarget.Resolution resolve(String target) {
            return SpotlightTarget.resolve(target, spotlightSurface);
        }
        @Override public WalkPresenter.LitResult light(java.util.List<WalkPresenter.Numbered> numbered, long ticket) {
            java.util.List<Map<String, Object>> targets = new java.util.ArrayList<>();
            Map<String, Integer> numbers = new java.util.LinkedHashMap<>();
            for (WalkPresenter.Numbered nr : numbered) {
                SpotlightTarget.Request r = nr.request();
                numbers.put(r.target(), nr.n());
                Map<String, Object> one = new java.util.LinkedHashMap<>();
                one.put("target", r.target());
                if (r.caption() != null && !r.caption().isBlank()) one.put("caption", r.caption());
                targets.add(one);
            }
            Map<String, Object> params = Map.of("targets", targets);
            // #72: a Java target is READ off the event thread, so it cannot be lit inside this call. The
            // frame answers later, with the ticket, and the step stays PREPARING until it does -- the
            // same shape as any other step whose evidence takes a moment to be certain of.
            if (SpotlightTarget.hasJava(params)) {
                prepareJavaSpotlightHere(params, () -> { }, ticket).thenAccept(prepared ->
                        SwingUtilities.invokeLater(() -> {
                            boolean current = session().processor().walkPlayback.permitsSourceApplication(ticket);
                            if (current && prepared.ok()) spotlight.renumber(numbers);
                            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                                    .WalkTargetsLit(session().nextOpId(), ticket,
                                    current && prepared.ok() ? spotlight.lit().size() : 0,
                                    prepared.ok() ? "" : prepared.error()));
                        }));
                return new WalkPresenter.LitResult(0, "", true);
            }
            walkOwnSpotlight = true;
            try {
                var result = applySpotlight(params);
                if (result.ok()) spotlight.renumber(numbers);   // review PR57 R3: the session's numbers, not positions
                return result.ok() ? new WalkPresenter.LitResult(spotlight.lit().size(), "")
                        : new WalkPresenter.LitResult(0, result.error());
            } finally {
                walkOwnSpotlight = false;
            }
        }
        @Override public void clearWalkSpotlight() {
            walkOwnSpotlight = true;
            try {
                clearSpotlightHere();
            } finally {
                walkOwnSpotlight = false;
            }
        }
        @Override public void post(Object fact) { if (session != null) session().post(fact); }
    });

    private long javaSpotlightTicket;
    // Below McpBridge.CALL_TIMEOUT (60s). Package tests shorten this duration, never the transport.
    private java.time.Duration javaSourcePreparationTimeout = java.time.Duration.ofSeconds(10);
    private final java.awt.event.AWTEventListener sourcePreparationDismissal = event -> {
        if (!(event.getSource() instanceof java.awt.Component component)
                || SwingUtilities.getWindowAncestor(component) != this) return;
        if (event instanceof java.awt.event.MouseEvent mouse && mouse.getID() == java.awt.event.MouseEvent.MOUSE_PRESSED
                || event instanceof java.awt.event.KeyEvent key && key.getID() == java.awt.event.KeyEvent.KEY_PRESSED
                   && key.getKeyCode() == java.awt.event.KeyEvent.VK_ESCAPE) javaSpotlightTicket++;
    };
    private boolean applyingJavaSpotlight, sourceRemeasureQueued;
    /** M80: {@code lineFrom}/{@code lineTo} are equal for a single line, both null for the whole document. */
    private record JavaBinding(SourcePanel viewer, SourcePanel.JavaAnchor anchor, Integer lineFrom, Integer lineTo,
                               String destination, telamin.fluxtion.audit.analyser.analyser.source.SourceService.Lookup lookup) { }
    private final Map<String, JavaBinding> javaSpotlightBindings = new java.util.LinkedHashMap<>();

    private void spotlightDismissed() {
        // M69: a spotlight going out ends a showing walk — unless it is the walk's OWN light or clear (its presentation
        // origin, §3.4). This reports; walkPlayback decides. Asked only while a walk shows, so an ordinary spotlight's
        // dismissal writes nothing to the session.
        if (!walkOwnSpotlight && session != null && sessionSnapshot().walkPlayback().showing()) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkEndRequested(
                    "the spotlight went out (a click, Escape, or a view change from outside the walk)"));
        }
        if (!applyingJavaSpotlight) javaSpotlightTicket++;
        javaSpotlightBindings.clear();
        designSpotlightRevisions.clear();
    }
    // ---- M69 spotlight walks: the strip and the save menu are surfaces; walkPlayback decides ------------------

    /** A strip press, reported as the fact it is. "Open chart" is the person's own act, then the step re-prepares. */
    private void walkStripPressed(SpotlightOverlay.StripControl control) {
        if (session == null) return;
        switch (control) {
            case BACK -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkNavigated(-1));
            case NEXT -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkNavigated(1));
            case END -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkEndRequested("closed from the strip"));
            case ACTION -> {
                String chart = closedChartOfShowingStep();
                var spec = chart == null ? null : config.savedGraphs.stream().filter(g -> g.name().equals(chart)).findFirst().orElse(null);
                if (spec != null && graphTabs.openSaved(spec)) session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkNavigated(0));
            }
        }
    }

    /** The chart the showing step selects when it is saved but closed — the strip offers to open it. */
    private String closedChartOfShowingStep() {
        var state = sessionSnapshot().walkPlayback();
        if (!state.showing()) return null;
        var walk = state.definition();                  // review PR57 R6: the frozen version being shown, not config
        if (walk == null || state.step() >= walk.steps().size()) return null;
        String chart = walk.steps().get(state.step()).view().graph();
        return chart != null && graphTabs.graphNamed(chart) == null && graphTabs.hasDefinition(chart) ? chart : null;
    }

    /** Render the strip from the snapshot: a surface, deciding nothing. */
    private void renderWalkStrip(telamin.fluxtion.audit.analyser.analyser.session.WalkPlaybackState state) {
        if (!state.showing()) {
            spotlight.setStrip(null);
            return;
        }
        var walk = state.definition();
        String title = (walk == null ? state.walk() : walk.displayTitle()) + (walk == null ? "" : " · " + walk.authorLabel())
                + (walk == null || walk.conversation() == null ? "" : " · " + (walk.conversation().supported()
                ? walk.conversation().label() : "dialogue unavailable"));   // OA-4: the strip names the journey's mode
        String phase = switch (state.phase()) {
            case "PREPARING" -> "preparing…";
            case "SHOWN" -> "shown";
            case "PARTLY_SHOWN" -> "partly shown (" + state.targets().stream().filter(t -> t.available()).count()
                    + " of " + state.targets().size() + ")";
            case "NOT_SHOWN" -> "not shown";
            default -> state.phase().toLowerCase(java.util.Locale.ROOT);
        };
        java.util.List<String> reasons = new java.util.ArrayList<>();
        for (var t : state.targets()) {
            if (!t.available()) reasons.add(t.n() + ": " + t.reason());
            else if (!"CURRENT".equals(t.state())) reasons.add(t.n() + ": " + t.state().toLowerCase(java.util.Locale.ROOT) + " — " + t.reason());
        }
        if (!state.reason().isBlank()) reasons.add(0, state.reason());
        String action = closedChartOfShowingStep() == null ? null : "Open chart";
        spotlight.setStrip(new SpotlightOverlay.Strip(title, "step " + (state.step() + 1) + " of " + state.count(), phase,
                reasons, state.step() > 0, state.step() < state.count() - 1, action));
    }

    /** The right-click save menu (owner: "right click while in spotlight gives a popup menu for save"). */
    private void showWalkSaveMenu(java.awt.event.MouseEvent e) {
        javax.swing.JPopupMenu menu = new javax.swing.JPopupMenu();
        boolean lit = spotlight.isLit();
        javax.swing.JMenuItem saveNew = new javax.swing.JMenuItem("Save as new walk…");
        saveNew.setEnabled(lit);
        saveNew.addActionListener(a -> saveWalkFromSpotlight(null, -1));
        menu.add(saveNew);
        javax.swing.JMenu addTo = new javax.swing.JMenu("Add to walk");
        for (var w : config.walks) {
            javax.swing.JMenuItem item = UiText.menuItem(w.displayTitle());   // SF-2: a walk's title
            item.addActionListener(a -> saveWalkFromSpotlight(w.name(), -1));
            addTo.add(item);
        }
        addTo.setEnabled(lit && !config.walks.isEmpty());
        menu.add(addTo);
        var state = session == null ? null : sessionSnapshot().walkPlayback();
        if (state != null && state.showing()) {
            javax.swing.JMenuItem replace = new javax.swing.JMenuItem("Replace this step");
            replace.setEnabled(lit);
            replace.addActionListener(a -> saveWalkFromSpotlight(state.walk(), state.step()));
            menu.add(replace);
        }
        // OA-3 (§7): the save workflow offers dialogue — never preselected, and never the whole chat by default
        javax.swing.JMenu include = new javax.swing.JMenu("Include conversation…");
        for (var w : config.walks) {
            javax.swing.JMenuItem item = UiText.menuItem(w.displayTitle());
            item.addActionListener(a -> openConversationEditor(w.name()));
            include.add(item);
        }
        include.setEnabled(!config.walks.isEmpty());
        menu.add(include);
        menu.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
            @Override public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent ev) { }
            @Override public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent ev) {
                // its own dismissal wins: the press that closed it must not also end the walk or put the spotlight out
                spotlight.swallowPressesUntil(java.awt.EventQueue.getMostRecentEventTime());
            }
            @Override public void popupMenuCanceled(javax.swing.event.PopupMenuEvent ev) { }
        });
        lastWalkMenu = menu;
        menu.show(spotlight, e.getX(), e.getY());
    }

    /** OA-3: the dialogue editor last opened, for tests. */
    ConversationEditor lastConversationEditor;

    /**
     * OA-3 (§7): open the dialogue editor for walk {@code name}. It offers the current chat's COMPLETED turns (their visible
     * words only) and saves through WalkAuthoring, which validates before storing and reports the change to the session.
     */
    void openConversationEditor(String name) {
        var walk = telamin.fluxtion.audit.analyser.analyser.config.WalkBin.find(config.walks, name);
        if (walk == null) return;
        // M74 P2b (§6): the candidates come from the assistant in force — the Claude Code conversation in its mode
        var agent = sessionSnapshot().localAgent();
        ConversationEditor editor;
        if (agent.mode() == telamin.fluxtion.audit.analyser.analyser.session.AssistantMode.LOCAL_AGENT) {
            var offer = ConversationEditor.localAgentCandidates(agent, localAgentStore);
            var header = agent.headerRef() == 0 ? null : localAgentStore.header(agent.headerRef());
            var source = new telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec.Source(
                    telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec.CLAUDE_CODE_SOURCE,
                    header == null ? "" : header.model() != null ? header.model() : header.configuredModel(),
                    header == null ? "" : header.cliVersion());
            List<ConversationEditor.Candidate> offered = new java.util.ArrayList<>();
            for (var t : offer.turns()) offered.add(new ConversationEditor.Candidate(t.role(), t.text(), t.truncated()));
            editor = new ConversationEditor(this, walk, offered, source, offer.leftOut(),
                    (dialogue, through) -> walkAuthoring.setConversation(name, dialogue, through));
        } else {
            var offered = ConversationEditor.candidates(sessionSnapshot().assistant(), assistantTranscript);
            editor = new ConversationEditor(this, walk, offered,
                    (dialogue, through) -> walkAuthoring.setConversation(name, dialogue, through));
        }
        lastConversationEditor = editor;
        editor.setVisible(true);
    }

    /** For tests: the save menu last shown. */
    javax.swing.JPopupMenu lastWalkMenu;

    /**
     * Asks the person for a new walk's name (null = cancelled). Replaceable so a test can answer it: the real one is a
     * modal input dialog, which cannot be driven from a test, as GraphTabs' delete confirmation already found.
     */
    java.util.function.Function<String, String> walkNamePrompt = note -> {
        Object name = JOptionPane.showInputDialog(this, UiText.inert("Name for the new walk:" + note), "Save as new walk",
                JOptionPane.PLAIN_MESSAGE, null, null, "");
        return name == null ? null : name.toString();
    };

    /**
     * Play a saved walk from {@code step} (0-based; -1 = where it was last left). The entrance the Reports tab and the
     * {@code walk} verb share: it reports the request, with the step count read from config, and walkPlayback decides.
     * Returns null, or why the request could not be made.
     */
    String playWalk(String name, int step, String origin) {
        var walk = telamin.fluxtion.audit.analyser.analyser.config.WalkBin.find(config.walks, name);
        if (walk == null) return "no walk called '" + name + "' — walks: " + config.walks.stream().map(w -> w.name()).toList();
        if (session == null) return "the session is not running";
        // request 0: the strip shows what the session decided; nothing here awaits an answer
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkPlayRequested(0, walk, step, origin));
        return null;
    }

    /**
     * Save what the spotlight shows now: as a new walk ({@code walk} null), appended to {@code walk}, or replacing its
     * step {@code replaceStep}. What cannot be saved is named before anything is stored.
     */
    private void saveWalkFromSpotlight(String walk, int replaceStep) {
        WalkAuthoring.Capture capture = walkAuthoring.capture();
        String note = capture.notSaved().isEmpty() ? "" : "\n\nNot saved in this step: " + String.join("; ", capture.notSaved());
        String error;
        if (walk == null) {
            String name = walkNamePrompt.apply(note);
            if (name == null) return;
            error = walkAuthoring.save(name.toString(), "", java.util.List.of(capture.step()),
                    telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec.AUTHOR_PERSON, capture.generation());
        } else if (replaceStep >= 0) {
            error = walkAuthoring.replace(walk, replaceStep, capture);
        } else {
            error = walkAuthoring.append(walk, capture);
        }
        if (error != null) {
            JOptionPane.showMessageDialog(this, UiText.inert(error), "Walk not saved", JOptionPane.WARNING_MESSAGE);
        } else if (!note.isEmpty() && walk != null) {
            JOptionPane.showMessageDialog(this, UiText.inert("Saved." + note), "Walk saved", JOptionPane.INFORMATION_MESSAGE);
        }
    }

    /** M69: the one save path — the menu here and the {@code walk} verb both use it. */
    private final WalkAuthoring walkAuthoring = new WalkAuthoring(new WalkAuthoring.Frame() {
        @Override public telamin.fluxtion.audit.analyser.analyser.config.AppConfig config() { return config; }
        @Override public LogStore store() { return store; }
        @Override public telamin.fluxtion.audit.analyser.analyser.filter.FilterState filter() { return filter; }
        @Override public GraphTabs graphs() { return graphTabs; }
        @Override public TopologyPanel topology() { return topologyPanel; }
        @Override public String selectedTabWord() {
            if (sideTabs == null || sideTabs.getSelectedIndex() < 0) return null;
            String title = sideTabs.getTitleAt(sideTabs.getSelectedIndex());
            for (String word : SpotlightTarget.TABS) if (sideTabTitle(word).equals(title)) return word;
            return null;
        }
        @Override public int selectedRecord() {
            int[] rows = tablePanel.selectedModelRows();
            return rows.length == 1 ? rows[0] : -1;
        }
        @Override public java.util.List<SpotlightOverlay.Lit> lit() { return spotlight.lit(); }
        @Override public java.util.List<String> runBasisNow() { return walkRunBasisNow(); }
        @Override public telamin.fluxtion.audit.analyser.analyser.report.LogFingerprint fingerprint() {
            return store == null ? null : telamin.fluxtion.audit.analyser.analyser.report.LogFingerprint.of(
                    store.index(), loadedLogName(), logProvenance(), logProvenanceSource());
        }
        @Override public long generation() { return session == null ? -1 : sessionSnapshot().logGeneration(); }
        @Override public void persist() { persistWalks(); }
        @Override public void post(Object fact) { if (session != null) session().post(fact); }
        @Override public String sessionIdentity() { return session == null ? null : sessionSnapshot().logIdentity(); }
    });

    /** M69: the walks were edited — store them through the profile's edit funnel, as putReport does. */
    private void persistWalks() {
        // fix review, finding 1: every non-bulk mutation (the verb, the right-click save, the Reports tab) passes
        // through here and has already reported itself. The bulk diff's baseline must move with it, or a later import
        // that restores an older definition diffs equal against a stale baseline and reports nothing.
        walksLastReported = java.util.List.copyOf(config.walks);
        onGraphsEdited();
        if (reportsPanel != null) reportsPanel.refresh();
        if (walksPanel != null) walksPanel.refresh();
    }

    /** M69 S4: the Reports tab's walk list. */
    WalksPanel walksPanel;

    /**
     * Review PR57 R6 (second round): report to the session every walk a BULK path changed. The verb reports its own
     * mutations; a Settings import and a project transition replace the list wholesale, and used to tell the session
     * nothing — so a walk being shown from a definition that had just been replaced or removed carried on.
     * This reports; {@link telamin.fluxtion.audit.analyser.analyser.session.node.WalkPlayback} decides.
     */
    private java.util.List<telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec> walksLastReported = java.util.List.of();

    private void reportWalkChanges() {
        var before = walksLastReported;
        walksLastReported = java.util.List.copyOf(config.walks);
        if (session == null) return;
        for (var c : telamin.fluxtion.audit.analyser.analyser.walk.WalkChanges.between(before, walksLastReported)) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkDefinitionChanged(
                    c.name(), c.now(), null));
        }
    }

    /** M69 §3.5: the run basis — the read identity's file digests for what is loaded now. */
    private java.util.List<String> walkRunBasisNow() {
        // review PR57 R1: the opening file digests PLUS the session's current record count, so a Follow append —
        // which the opening digests do not see — moves the run a chart describes
        return telamin.fluxtion.audit.analyser.analyser.walk.WalkIdentity.runBasisOf(
                loadedLogIdentity.stream().map(i -> i.sha256()).toList(),
                session == null ? store == null ? 0 : store.size() : sessionSnapshot().total());
    }

    /** M69 S4: the {@code walk} verb, through the save path above and the session for play and end. */
    private final WalkVerb walkVerb = new WalkVerb(new WalkVerb.Frame() {
        @Override public telamin.fluxtion.audit.analyser.analyser.config.AppConfig config() { return config; }
        @Override public WalkAuthoring authoring() { return walkAuthoring; }
        @Override public boolean logOpen() { return store != null; }
        @Override public java.util.List<String> runBasisNow() { return walkRunBasisNow(); }
        @Override public void persist() { persistWalks(); }
        @Override public void post(Object fact) { if (session != null) session().post(fact); }
        @Override public telamin.fluxtion.audit.analyser.analyser.session.WalkPlaybackState state() {
            return session == null ? telamin.fluxtion.audit.analyser.analyser.session.WalkPlaybackState.IDLE
                    : sessionSnapshot().walkPlayback();
        }
    });

    // ---- #82: a walk recorded as a sendable reel -----------------------------------------------------------------

    /**
     * Issue #82 — plays a walk and photographs each settled step. It asks for its steps through {@link #playWalk},
     * the entrance the Reports tab and the verb share, and reads where the walk actually is from the snapshot: the
     * session decides the walk, this only records it.
     */
    private final WalkReelRecorder walkReelRecorder = new WalkReelRecorder(new WalkReelRecorder.Frame() {
        @Override public telamin.fluxtion.audit.analyser.analyser.session.WalkPlaybackState playback() {
            return session == null ? telamin.fluxtion.audit.analyser.analyser.session.WalkPlaybackState.IDLE
                    : sessionSnapshot().walkPlayback();
        }
        @Override public boolean lightingPending() {
            // walkOwnSpotlight spans the WHOLE of the walk's lighting, including the off-thread source read a
            // Java step needs (#72). A frame taken while it is up would show a step whose spotlights are not there.
            return walkOwnSpotlight;
        }
        @Override public String play(String walk, int step) {
            return playWalk(walk, step, "reel");
        }
        @Override public void end(String reason) {
            if (session != null) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkEndRequested(reason));
            }
        }
        @Override public java.awt.image.BufferedImage compose() {
            return composeImage(getContentPane());
        }
    });

    /**
     * Record {@code walkName} as a reel at {@code out}. On the event thread; {@code onDone} is called there when the
     * file has been written or the recording was given up on. Returns null, or why it could not be started.
     */
    String recordReel(String walkName, java.nio.file.Path out,
                      java.util.function.Consumer<telamin.fluxtion.audit.analyser.analyser.llm.ActionResult> onDone) {
        var walk = telamin.fluxtion.audit.analyser.analyser.config.WalkBin.find(config.walks, walkName);
        if (walk == null) {
            return "no walk called '" + walkName + "' — walks: " + config.walks.stream().map(w -> w.name()).toList();
        }
        if (walkReelRecorder.recording()) return "a reel is already being recorded";
        String recordedAt = java.time.Instant.now().toString();
        walkReelRecorder.start(walk, recording -> {
            if (!recording.ok()) {
                onDone.accept(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "the reel was not recorded: " + recording.error()));
                return;
            }
            var reel = reelOf(walk, recording.frames(), recordedAt);
            // #113: the page's text is redacted by the evidence bundle's own rule; a path it will not guess the end of
            // refuses the page, as it refuses a bundle
            telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.Rendered page;
            try {
                page = telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.render(reel);
            } catch (java.io.IOException e) {
                onDone.accept(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "the reel was not written: " + e.getMessage()));
                return;
            }
            // a failed write must leave NOTHING at `out`: a truncated reel renders as one whose finish page --
            // the evidence disclosure -- was simply cut off. WalkReel.write stages and moves into place.
            try {
                telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.write(out, page.bytes());
            } catch (java.io.IOException e) {
                onDone.accept(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "could not write " + out + ": " + e.getMessage()));
                return;
            }
            Map<String, Object> wrote = new java.util.LinkedHashMap<>();
            wrote.put("path", out.toAbsolutePath().toString());
            wrote.put("steps", reel.frames().size());
            wrote.put("bundle", reel.fromBundle() ? reel.evidence().identity() : null);
            // what the sender is owed before sending: which paths the text lost, and that the pictures lost none
            wrote.put("redacted", page.redacted());
            wrote.put("frames", "not redacted — screenshots may show local file paths; the title page says so");
            // the rule this feature exists for, said back to the caller rather than left to be discovered on the page
            wrote.put("evidence", !reel.fromBundle()
                    ? "NOT captured from an evidence bundle — the finish page says so, and there is nothing to verify "
                      + "these frames against"
                    : reel.evidence().coversTheseFrames()
                            ? "the finish page names the bundle, its identity and its limits"
                            : "a bundle is in force but it does NOT carry the log in these frames — the finish page "
                              + "says so instead of inviting the recipient to replay them against it");
            onDone.accept(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("walk", "reel", wrote));
        });
        return null;
    }

    /**
     * Empty when the log on screen is one this bundle unpacked, otherwise why the bundle is not the evidence for
     * these frames.
     *
     * <p>A bundle's provenance is about the PROJECT, not whichever log happens to be open — opening an unrelated
     * log leaves it in force, by design. The reel is the one surface that then puts an identity next to pictures
     * of other records, so it has to say which it is describing.</p>
     */
    private String logRelationTo(telamin.fluxtion.audit.analyser.analyser.session.BundleProvenance provenance) {
        String copy = provenance.workingCopy();
        if (copy == null || copy.isBlank() || logDisplayLocation == null || logDisplayLocation.isBlank()) {
            // nothing to compare: say the weaker thing rather than imply the stronger one
            return "The analyser could not establish whether the log shown above came from this bundle.";
        }
        java.nio.file.Path root = java.nio.file.Path.of(copy).toAbsolutePath().normalize();
        java.nio.file.Path shown;
        try {
            shown = java.nio.file.Path.of(logDisplayLocation).toAbsolutePath().normalize();
        } catch (RuntimeException notAPath) {   // an s3:// or other non-filesystem location is never in a copy
            return "The log shown above was opened from " + logDisplayLocation
                   + ", which is not a member of this bundle.";
        }
        return shown.startsWith(root) ? ""
                : "The log shown above was opened separately, not from this bundle's unpacked copy.";
    }

    /** What the page states about this session: what was being shown, and what evidence stands behind it. */
    private telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.Reel reelOf(
            telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec walk,
            java.util.List<telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.Frame> frames, String recordedAt) {
        var info = store == null ? null : currentLogFileInfo();
        String span = store == null || store.minLogTime() == null ? ""
                : TimeFormat.utc(store.minLogTime()) + " → " + TimeFormat.utc(store.maxLogTime()) + " UTC";
        var provenance = session == null
                ? telamin.fluxtion.audit.analyser.analyser.session.BundleProvenance.NONE : sessionSnapshot().bundle();
        String processor = config.selectedEventProcessor == null ? "" : config.selectedEventProcessor;
        if (!processor.isEmpty() && provenance.fromBundle() && processor.equals(provenance.processor())) {
            // the same qualification context.project.bundle makes: a bundle's processor is the SENDER's selection
            processor += " — the sender's claim at capture, not paired against this log";
        }
        // the log's FILE NAME, never its path: a reel travels, and a path is both unusable elsewhere and a
        // disclosure nobody asked for (the same choice 1.30.0 made for the window title)
        var log = new telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.Log(
                loadedLogName(), info == null ? 0 : info.recordCount(), span, processor);
        telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.Evidence evidence = null;
        if (provenance.fromBundle()) {
            evidence = new telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.Evidence(
                    provenance.identity(), bundleFileName(provenance.source()),
                    provenance.limits() == null || provenance.limits().isBlank()
                            ? java.util.List.of() : java.util.List.of(provenance.limits().split("\n")),
                    provenance.notes(), logRelationTo(provenance));
        }
        // a purpose is the walk's own title; when it has none, the page says so rather than repeating the name
        String purpose = walk.title().isBlank() || walk.title().equals(walk.name()) ? "" : walk.title();
        var dialogue = walk.conversation();
        return new telamin.fluxtion.audit.analyser.analyser.walk.WalkReel.Reel(
                walk.name(), purpose, walk.authorLabel(), walk.updatedAt(), recordedAt,
                dialogue == null || !dialogue.supported() ? "" : dialogue.label(), log, evidence, frames);
    }

    /**
     * #82: the Reports tab's <i>Record reel…</i> — ask where to write it, then record. It does NOT wait: the walk
     * has to play on this thread, so the answer arrives as a status line (and a dialog when it refused).
     */
    private void recordReelWithChooser(String name) {
        if (walkReelRecorder.recording()) {
            JOptionPane.showMessageDialog(this, "A reel is already being recorded.", "Record reel",
                    JOptionPane.WARNING_MESSAGE);
            return;
        }
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Record reel");
        fc.setSelectedFile(new File(name.replaceAll("[^A-Za-z0-9._-]", "-") + "-reel.html"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.nio.file.Path out = fc.getSelectedFile().toPath();
        status.setText("Recording the reel for \"" + name + "\" — playing it step by step…");
        String refused = recordReel(name, out, result -> {
            if (result.ok()) {
                status.setText("Wrote " + out.getFileName());
            } else {
                status.setText("The reel was not recorded");
                JOptionPane.showMessageDialog(this, UiText.inert(result.error()), "Record reel", JOptionPane.WARNING_MESSAGE);
            }
        });
        if (refused != null) {
            status.setText("The reel was not recorded");
            JOptionPane.showMessageDialog(this, UiText.inert(refused), "Record reel", JOptionPane.WARNING_MESSAGE);
        }
    }

    /**
     * #82: the {@code walk {name, reel}} operation, from the action socket. It blocks the CALLING thread — never
     * the event thread, which has to stay free to apply each step and wait for it to settle.
     */
    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult walkReelVerb(
            java.util.Map<String, Object> params, String resolvedPath) {
        if (SwingUtilities.isEventDispatchThread()) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                    "a reel cannot be recorded from the event thread: recording plays the walk and waits for each "
                    + "step to settle, which needs that thread");
        }
        var chosen = WalkVerb.choose(params, () -> config.walks.stream().map(w -> w.name()).toList());
        if (!chosen.ok()) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(chosen.error());
        if (!"reel".equals(chosen.op())) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                    "walk '" + chosen.op() + "' does not record a reel");
        }
        Object name = params.get("name");
        if (name == null || String.valueOf(name).isBlank()) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("recording a reel needs 'name'");
        }
        java.nio.file.Path out = java.nio.file.Path.of(resolvedPath);
        var answer = new java.util.concurrent.CompletableFuture<
                telamin.fluxtion.audit.analyser.analyser.llm.ActionResult>();
        SwingUtilities.invokeLater(() -> {
            String refused = recordReel(String.valueOf(name), out, answer::complete);
            if (refused != null) answer.complete(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(refused));
        });
        try {
            // generous, and bounded: the recorder gives each step its own bound and reports which one stalled, so
            // this only ever fires if the event thread itself stopped answering
            int steps = Math.max(1, telamin.fluxtion.audit.analyser.analyser.config.WalkBin.find(config.walks,
                    String.valueOf(name)) instanceof telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec w
                    ? w.steps().size() : 1);
            return answer.get((long) steps * WalkReelRecorder.STEP_BOUND_MS + 10_000,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            SwingUtilities.invokeLater(() -> walkReelRecorder.cancel("the caller stopped waiting"));
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("recording the reel timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("recording the reel was interrupted");
        } catch (java.util.concurrent.ExecutionException e) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                    "recording the reel failed: " + e.getCause());
        }
    }

    private static String bundleFileName(String source) {
        return source == null || source.isBlank() ? "" : java.nio.file.Path.of(source).getFileName().toString();
    }

    private void sourceViewportChanged() {
        if (applyingJavaSpotlight) return;
        if (sourceRemeasureQueued) return;
        sourceRemeasureQueued = true;
        SwingUtilities.invokeLater(() -> { sourceRemeasureQueued = false; relightSpotlight(); });
    }

    /** Capture the effect origin now; marshal only the fact, never a later ambient origin. */
    private void reportWalkViewChanged() {
        if (session == null) return;
        var fact = new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkViewChanged(walkViewChangeTicket);
        Runnable report = () -> session.post(fact);
        if (SwingUtilities.isEventDispatchThread()) report.run();
        else SwingUtilities.invokeLater(report);
    }
    private static Integer javaLineFrom(SpotlightTarget t) {
        return t.family() == SpotlightTarget.Family.JAVA_LINE ? t.lineFrom() : null;
    }
    private static Integer javaLineTo(SpotlightTarget t) {
        return t.family() == SpotlightTarget.Family.JAVA_LINE ? t.lineTo() : null;
    }
    private java.util.Optional<java.awt.Rectangle> javaSpotlightBounds(SpotlightTarget t) {
        JavaBinding binding = javaSpotlightBindings.get(t.name());
        if (binding == null || !sourceService.isCurrent(binding.lookup())) return java.util.Optional.empty();
        return binding.viewer().javaBounds(binding.anchor(), binding.lineFrom(), binding.lineTo()).flatMap(b -> inOverlay(binding.viewer(), b.bounds()));
    }

    /** EDT capture / background immutable preparation / EDT apply. Never wait on the event thread. */
    private java.util.concurrent.CompletableFuture<telamin.fluxtion.audit.analyser.analyser.llm.ActionResult> prepareJavaSpotlightHere(
            Map<String, Object> params, Runnable revealRows) {
        return prepareJavaSpotlightHere(params, revealRows, -1);
    }

    /**
     * @param walkTicket the owning walk effect, or -1 for an ordinary spotlight. The session decides
     *     whether that ticket survived external navigation; the adapter only installs accepted work.
     */
    private java.util.concurrent.CompletableFuture<telamin.fluxtion.audit.analyser.analyser.llm.ActionResult> prepareJavaSpotlightHere(
            Map<String, Object> params, Runnable revealRows, long walkTicket) {
        var result = new java.util.concurrent.CompletableFuture<telamin.fluxtion.audit.analyser.analyser.llm.ActionResult>();
        if (!SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("Capture belongs on EDT");
        var asked = SpotlightTarget.requests(params);
        String wrong = SpotlightTarget.precheck(asked, spotlight.lit().stream().map(SpotlightOverlay.Lit::target).toList(),
                store == null ? -1 : store.index().size());
        if (wrong != null) {
            result.complete(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(wrong)); return result;
        }
        long ticket = ++javaSpotlightTicket;
        long deadlineNanos = System.nanoTime() + javaSourcePreparationTimeout.toNanos();
        Runnable expire = () -> {
            if (result.isDone()) return;
            if (javaSpotlightTicket == ticket) javaSpotlightTicket++;
            result.complete(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Java source lookup still running; retry (preparation deadline expired)"));
        };
        javax.swing.Timer deadlineTimer = new javax.swing.Timer((int) javaSourcePreparationTimeout.toMillis(), e -> expire.run());
        deadlineTimer.setRepeats(false);
        var worker = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>>();
        result.whenComplete((value, failure) -> {
            var running = worker.get();
            if (running != null) running.cancel(true); // best effort; the terminal/ticket checks are the correctness boundary
            Runnable finish = () -> {
                deadlineTimer.stop();
                if (result.isCancelled() && javaSpotlightTicket == ticket) javaSpotlightTicket++;
            };
            if (SwingUtilities.isEventDispatchThread()) finish.run(); else SwingUtilities.invokeLater(finish);
        });
        deadlineTimer.start();
        // The view is captured only once the source panes' own reads have landed. A read a previous verb started
        // (topology {select, source: true}, a goto, a revalidation) installs its text and scrolls when it lands;
        // captured before that, its landing reads as a navigation and the spotlight bounced "superseded" although
        // nothing newer had asked for anything. A newer spotlight still supersedes a waiting one by its ticket.
        whenSourceReadsSettle(() -> {
            if (result.isDone()) return;
            if (ticket != javaSpotlightTicket) {
                result.complete(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Java source spotlight superseded; retry against the current view")); return;
            }
            worker.set(startJavaSpotlightPreparation(params, revealRows, walkTicket, asked, ticket, deadlineNanos, expire, result));
        });
        return result;
    }

    /**
     * Run {@code then} on the EDT once neither source viewer has a pane read outstanding AND the work those reads'
     * continuations queued has run: a read's continuation may defer its scroll until after layout
     * ({@link SourcePanel#openEventHandler}), so one more turn of the event queue follows the last read.
     */
    private void whenSourceReadsSettle(Runnable then) {
        SourcePanel topologyViewer = topologyPanel.sourceViewer();
        if (sourcePanel.reading()) sourcePanel.whenReadsSettle(() -> whenSourceReadsSettle(then));
        else if (topologyViewer.reading()) topologyViewer.whenReadsSettle(() -> whenSourceReadsSettle(then));
        else SwingUtilities.invokeLater(() -> {
            if (sourcePanel.reading() || topologyViewer.reading()) whenSourceReadsSettle(then);
            else then.run();
        });
    }

    /** Capture the settled view on the EDT, prepare off it, and apply back on it unless something newer moved it. */
    private java.util.concurrent.Future<?> startJavaSpotlightPreparation(Map<String, Object> params, Runnable revealRows,
            long walkTicket, SpotlightTarget.Requests asked, long ticket, long deadlineNanos, Runnable expire,
            java.util.concurrent.CompletableFuture<telamin.fluxtion.audit.analyser.analyser.llm.ActionResult> result) {
        var lookup = sourceService.captureLookup();
        var capturedStore = store;
        var capturedSourceView = sourcePanel.spotlightViewState();
        var capturedTopologyView = topologyPanel.sourceViewer().spotlightViewState();
        var capturedTab = sideTabs.getSelectedComponent();
        var retained = asked.add() ? javaSpotlightBindings.values().stream().map(b -> b.anchor().document()).toList() : List.<telamin.fluxtion.audit.analyser.analyser.source.SourceDocument>of();
        var names = new java.util.ArrayList<>(asked.requests().stream().map(SpotlightTarget.Request::target).toList());
        if (asked.add()) names.addAll(spotlight.lit().stream().map(SpotlightOverlay.Lit::target).toList());
        boolean topology = sideTabs.getSelectedComponent() == topologyPanel || names.stream().anyMatch(n -> {
            var t = SpotlightTarget.parse(n).target();
            return t.family() == SpotlightTarget.Family.TOPOLOGY || t.family() == SpotlightTarget.Family.TOPOLOGY_NODE
                    || t.family() == SpotlightTarget.Family.TOPOLOGY_VERDICT;
        });
        return telamin.fluxtion.audit.analyser.analyser.core.Background.run(
                () -> JavaSpotlightPlan.read(lookup, asked.requests(), retained), plan -> {
                    if (result.isDone()) return;
                    if (System.nanoTime() - deadlineNanos >= 0) { expire.run(); return; }
                    boolean viewMoved = walkTicket < 0
                            && (capturedTab != sideTabs.getSelectedComponent()
                            || !capturedSourceView.equals(sourcePanel.spotlightViewState())
                            || !capturedTopologyView.equals(topologyPanel.sourceViewer().spotlightViewState()));
                    if (ticket != javaSpotlightTicket || !sourceService.isCurrent(lookup) || capturedStore != store
                            || !isDisplayable() || viewMoved
                            || walkTicket >= 0 && !session().processor().walkPlayback.permitsSourceApplication(walkTicket)) {
                        result.complete(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Java source spotlight superseded; retry against the current view")); return;
                    }
                    String refusal = SpotlightTarget.precheck(asked, spotlight.lit().stream().map(SpotlightOverlay.Lit::target).toList(), store == null ? -1 : store.index().size());
                    if (refusal != null) { result.complete(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(refusal)); return; }
                    applyingJavaSpotlight = true;
                    long displacedViewTicket = walkViewChangeTicket;
                    boolean displacedSpotlightOrigin = walkOwnSpotlight;
                    walkViewChangeTicket = walkTicket;
                    walkOwnSpotlight = walkTicket >= 0;
                    try {
                        // All source/line refusals have happened BEFORE goto can relax a record filter.
                        revealRows.run();
                        javaSpotlightTabBefore = capturedTab;
                        SourcePanel viewer = topology ? topologyPanel.ensureSourcePaneVisible() : sourcePanel;
                        if (viewer == null) throw new IllegalArgumentException("Java source viewer is unavailable");
                        selectSideTab(topology ? "topology" : "source");
                        Map<String, JavaBinding> staged = new java.util.LinkedHashMap<>();
                        for (var prepared : plan.targets().values()) {
                            var anchor = viewer.showJavaSnapshot(prepared.target().sourceFqn(), prepared.document(), prepared.model());
                            sourceService.acceptSpotlightModel(lookup, prepared.target().sourceFqn(), prepared.model());
                            staged.put(prepared.target().name(), new JavaBinding(viewer, anchor, javaLineFrom(prepared.target()),
                                    javaLineTo(prepared.target()), topology ? "topology-source" : "source-tab", lookup));
                        }
                        result.complete(applySpotlight(params, staged));
                    } catch (RuntimeException ex) {
                        result.complete(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Java source spotlight refused: " + ex.getMessage()));
                    } finally {
                        applyingJavaSpotlight = false; relightSpotlight();
                        walkViewChangeTicket = displacedViewTicket;
                        walkOwnSpotlight = displacedSpotlightOrigin;
                    }
                }, ex -> result.complete(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Java source spotlight refused: " + ex.getMessage())));
    }

    /** Install the overlay, and keep a live spotlight on its target when the frame is resized. */
    private void installSpotlight() {
        setGlassPane(spotlight);
        java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(sourcePreparationDismissal,
                java.awt.AWTEvent.MOUSE_EVENT_MASK | java.awt.AWTEvent.KEY_EVENT_MASK);
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosed(java.awt.event.WindowEvent e) {
                clearSpotlightHere();
                java.awt.Toolkit.getDefaultToolkit().removeAWTEventListener(sourcePreparationDismissal);
                sourcePanel.onSourceViewChanged(null);
                topologyPanel.sourceViewer().onSourceViewChanged(null);
            }
        });
        spotlight.setOnPressed(this::spotlightPressed);   // M64.11: a press on a lit menu item chooses it
        // M69: the strip's presses and a right-click are REPORTED; walkPlayback decides what they mean
        spotlight.setOnStrip(this::walkStripPressed);
        spotlight.setOnPopup(this::showWalkSaveMenu);
        spotlight.setPassThrough(this::assistantPassThrough);   // OA-2: the docked assistant's presses are its own
        addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override public void componentResized(java.awt.event.ComponentEvent e) {
                if (!applyingJavaSpotlight) relightSpotlight();
            }
        });
    }

    /**
     * Re-measure a live spotlight's target WITHOUT revealing it again: after a resize, or once the layout
     * a reveal queued has actually run (a tab shown for the first time has no size until then). A target
     * that can no longer be measured puts the spotlight out — pointing at where something used to be is
     * the failure this whole feature is careful about.
     */
    private java.util.List<String> relightSpotlight() {
        if (!spotlight.isLit()) { javaSpotlightBindings.clear(); return java.util.List.of(); }
        var departed = spotlight.remeasure(name -> {
            SpotlightTarget.Parsed parsed = SpotlightTarget.parse(name);
            return parsed.ok() ? spotlightSurface.bounds(parsed.target()) : java.util.Optional.empty();
        });
        javaSpotlightBindings.keySet().retainAll(spotlight.lit().stream().map(SpotlightOverlay.Lit::target).toList());
        refreshKeepClear();
        return departed;
    }

    /**
     * #42 — tell each lit target's callout what to keep clear of: the topology's other visible nodes for a node, the
     * lines either side for a Java line. Measured like the targets themselves, so it is current after every relight.
     */
    private void refreshKeepClear() {
        for (SpotlightOverlay.Lit l : spotlight.lit()) {
            SpotlightTarget.Parsed parsed = SpotlightTarget.parse(l.target());
            if (!parsed.ok()) continue;
            SpotlightTarget t = parsed.target();
            java.util.List<java.awt.Rectangle> keep = new java.util.ArrayList<>();
            switch (t.family()) {
                case TOPOLOGY_NODE -> {
                    var canvas = topologyPanel.canvas();
                    if (canvas.isShowing()) {
                        java.awt.Rectangle view = canvas.getVisibleRect();
                        canvas.screenBoundsOfAll().forEach((id, at) -> {
                            if (!id.equals(t.argument()) && at.intersects(view))
                                inOverlay(canvas, at.intersection(view)).ifPresent(keep::add);
                        });
                    }
                }
                case JAVA_LINE -> {
                    JavaBinding binding = javaSpotlightBindings.get(t.name());
                    if (binding != null && binding.lineFrom() != null && sourceService.isCurrent(binding.lookup())) {
                        // M80: a range's neighbours are the lines just above its first and just below its last
                        for (int line : new int[]{binding.lineFrom() - 1, binding.lineTo() + 1}) {
                            if (line < 1) continue;
                            binding.viewer().javaBounds(binding.anchor(), line)
                                    .flatMap(b -> inOverlay(binding.viewer(), b.bounds())).ifPresent(keep::add);
                        }
                    }
                }
                default -> { }
            }
            spotlight.keepClear(l.target(), keep);
        }
    }

    /** The frame's answer to "where is this, and can you bring it on screen?" — Swing behind a pure interface. */
    private final SpotlightTarget.Surface spotlightSurface = new SpotlightTarget.Surface() {

        @Override public void reveal(SpotlightTarget t) {
            switch (t.family()) {
                case DESIGN, DESIGN_BEAN, DESIGN_LINE -> {
                    var state = session().processor().designSession;
                    var before = state.document();
                    if (state.path() != null) designs().refreshed(telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.read(designFiles(), state.path(), false, state.generation()));
                    refreshDesignView(before == null ? null : before.revision());
                    var doc = state.document();
                    Integer line = designTargetLine(t);
                    if (state.revision() != null && line != null) {
                        String name = t.family() == SpotlightTarget.Family.DESIGN_BEAN ? t.argument() : null;
                        sourcePanel.showFile(doc != null ? telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.view(doc, line, name)
                                : telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.view(state.builder(), line, name), designNote(), false);
                        selectSideTab("source");
                        validate();
                        // Codex review F1: a DESIGN_LINE range reveals its WHOLE band, not just its first line.
                        if (t.family() == SpotlightTarget.Family.DESIGN_LINE && t.lineFrom() != t.lineTo())
                            sourcePanel.revealDesignLine(line, t.lineTo());
                        else sourcePanel.revealDesignLine(line);
                    }
                }
                case PROJECT, PROJECT_ROW -> {
                    if (projectPanel != null && !projectPanel.isVisible() && projectRailToggle != null)
                        projectRailToggle.doClick();
                    validate();
                    if (projectPanel != null && t.family() == SpotlightTarget.Family.PROJECT_ROW) {
                        // reveal scrolls; measuring (bounds) never does — see ProjectPanel#sectionBounds
                        String section = projectSectionTitle(t.argument());
                        projectPanel.revealSection(section);
                        var bounds = projectPanel.sectionBounds(section);
                        if (bounds != null) projectPanel.scrollRectToVisible(bounds);
                    }
                }
                case TAB -> selectSideTab(t.argument());
                case GRAPH, GRAPH_NOTE, GRAPH_SERIES -> {
                    selectSideTab("graph");
                    // M64.10: a target that NAMES its chart selects that chart first — a reveal, like a tab
                    if (t.graph() != null && graphTabs.graphNamed(t.graph()) != null) graphTabs.selectGraph(t.graph());
                    // Review F2: a chart shown for the first time has not PAINTED, and a note's place on it exists only
                    // once it has (the column map is built in paint). Measuring before that refused a note that was
                    // there, and a retry lit it. Lay the chart out and paint it now, so bounds() sees the truth.
                    GraphPanel g = graphFor(t);
                    if (g != null) {                       // the plot rectangle and the notes' columns are both paint-time facts
                        if (sideTabs != null) sideTabs.validate();
                        ChartPanel chart = g.chartPanel();
                        if (chart.isShowing() && chart.getWidth() > 0 && chart.getHeight() > 0) {
                            chart.paintImmediately(0, 0, chart.getWidth(), chart.getHeight());
                        }
                    }
                }
                case MENU, MENU_ITEM -> openMenuForSpotlight(t.menuName());   // M64.11: the reveal IS opening the menu
                case TOPOLOGY, TOPOLOGY_VERDICT -> selectSideTab("topology");
                case TOPOLOGY_NODE -> {
                    selectSideTab("topology");
                    var canvas = topologyPanel.canvas();
                    java.awt.Rectangle at = canvas.screenBoundsOf(t.argument());
                    // centred only when it is not already fully in view: a jump nobody needed loses context
                    if (at != null && !canvas.getVisibleRect().contains(at)) canvas.centreOn(t.argument());
                }
                case DETAIL_NODE -> detailPanel.revealNodeBlock(t.argument());
                case RECORDS_ROW -> {
                    int view = tablePanel.viewRowOf(t.number());          // the row itself was revealed by goto
                    if (view >= 0) tablePanel.table().scrollRectToVisible(tablePanel.table().getCellRect(view, 0, true));
                }
                default -> { }                                            // always on screen, or not revealable
            }
            // a tab selected a moment ago has not been laid out yet; do it now so bounds() measures the truth
            if (sideTabs != null) sideTabs.validate();
        }

        @Override public java.util.Optional<java.awt.Rectangle> bounds(SpotlightTarget t) {
            return switch (t.family()) {
                case JAVA, JAVA_LINE -> javaSpotlightBounds(t);
                case DESIGN, DESIGN_BEAN, DESIGN_LINE -> {
                    var design = session().processor().designSession;
                    if (design.revision() != null && t.family() == SpotlightTarget.Family.DESIGN_LINE && t.lineFrom() != t.lineTo()) {
                        // M80: a range may show PARTLY (unlike a single design line, all-or-nothing below)
                        yield sourcePanel.designBounds(design.path(), t.lineFrom(), t.lineTo())
                                .map(DesignSourcePanel.DesignBand::bounds)
                                .flatMap(r -> inOverlay(sourcePanel.designComponent(), r));
                    }
                    Integer line = designTargetLine(t);
                    yield design.revision() == null || line == null ? java.util.Optional.empty()
                            : sourcePanel.designBounds(design.path(), t.family() == SpotlightTarget.Family.DESIGN ? null : line)
                            .flatMap(r -> inOverlay(sourcePanel.designComponent(), r));
                }
                case TAB -> {
                    int i = sideTabs == null ? -1 : sideTabs.indexOfTab(sideTabTitle(t.argument()));
                    yield i < 0 ? java.util.Optional.empty() : inOverlay(sideTabs, sideTabs.getBoundsAt(i));
                }
                case RECORDS -> visiblePart(tablePanel);
                case RECORDS_ROW -> {
                    JTable table = tablePanel.table();
                    int view = tablePanel.viewRowOf(t.number());
                    if (view < 0) yield java.util.Optional.empty();
                    java.awt.Rectangle row = table.getCellRect(view, 0, true);
                    row.x = 0;
                    row.width = table.getWidth();
                    yield inOverlay(table, row.intersection(table.getVisibleRect()));
                }
                case DETAIL -> visiblePart(detailPanel);
                case DETAIL_NODE -> inOverlay(detailPanel, detailPanel.nodeBlockBounds(t.argument()));
                case TOPOLOGY -> visiblePart(topologyPanel.canvas());
                case TOPOLOGY_NODE -> {
                    var canvas = topologyPanel.canvas();
                    java.awt.Rectangle at = canvas.isShowing() ? canvas.screenBoundsOf(t.argument()) : null;
                    yield at == null ? java.util.Optional.empty()
                            : inOverlay(canvas, at.intersection(canvas.getVisibleRect()));
                }
                case TOPOLOGY_VERDICT -> visiblePart(topologyPanel.statusComponent());
                case GRAPH -> {
                    GraphPanel g = graphFor(t);
                    yield g == null ? java.util.Optional.empty()
                            : inOverlay(g.chartPanel(), g.chartPanel().isShowing() ? g.chartPanel().plotBounds() : null);
                }
                case GRAPH_NOTE -> {
                    GraphPanel g = graphFor(t);
                    yield g == null || !g.chartPanel().isShowing() ? java.util.Optional.empty()
                            : inOverlay(g.chartPanel(), g.chartPanel().noteBounds(t.number()));
                }
                case GRAPH_SERIES -> {
                    GraphPanel g = graphFor(t);
                    java.awt.Component entry = g == null ? null : g.seriesLegendEntry(t.argument());
                    yield entry instanceof JComponent c ? visiblePart(c) : java.util.Optional.empty();
                }
                case PROJECT -> visiblePart(projectPanel);
                case PROJECT_ROW -> inOverlay(projectPanel, projectPanel == null ? null
                        : projectPanel.sectionBounds(projectSectionTitle(t.argument())));
                case TOOLBAR -> {
                    JComponent button = null;
                    if (toolBar != null) {
                        for (java.awt.Component c : toolBar.getComponents()) {
                            if (c instanceof AbstractButton b && (t.argument().equalsIgnoreCase(b.getText())
                                    || t.argument().equalsIgnoreCase(String.valueOf(b.getClientProperty("spotlight.name"))))) {
                                button = b;
                            }
                        }
                    }
                    yield visiblePart(button);
                }
                case MENU -> {
                    javax.swing.JMenu m = topLevelMenu(t.menuName());
                    yield m == null ? java.util.Optional.empty() : inWindowPopupPart(m.getPopupMenu());
                }
                case MENU_ITEM -> {
                    JMenuItem item = menuItemFor(t);
                    yield item == null ? java.util.Optional.empty() : inWindowPopupPart(item);
                }
                case STATUS -> visiblePart(status);
            };
        }

        @Override public String whyNotVisible(SpotlightTarget t) {
            return switch (t.family()) {
                case DESIGN, DESIGN_BEAN, DESIGN_LINE -> designNotVisible(t);
                case RECORDS_ROW -> store == null ? "no log is open, so there is no record " + t.argument()
                        : "record " + t.argument() + " is not in the table — it is out of range, or still filtered out";
                case DETAIL_NODE -> "'" + t.argument() + "' has no block in the record detail — select a record in "
                        + "which it logged (records:row:<n>), and use the Logical view";
                case TOPOLOGY, TOPOLOGY_NODE, TOPOLOGY_VERDICT -> !topologyPanel.hasTopology()
                        ? "no topology is open — open {graphml} first"
                        : "'" + t.name() + "' is not in the graph as currently shown (it may be hidden scaffolding, or filtered by focus)";
                case GRAPH_SERIES -> {
                    GraphPanel g = graphFor(t);
                    if (t.graph() != null && g == null) yield noSuchGraph(t.graph());
                    int matches = g == null ? 0 : g.seriesLegendMatches(t.argument());
                    yield g == null ? "no graph is open — the graph verb draws one"
                            // re-review R4: two rows can read identically (the same external given twice; a formula
                            // labelled with the legend's own suffix). Lighting the first would be a guess.
                            : matches > 1 ? matches + " series on " + chartWord(t) + " are labelled '" + t.argument()
                            + "' — a spotlight cannot tell which you mean. Redraw the graph with distinct labels"
                            : g.hasMarkerLabel(t.argument()) ? "markers are not targetable by series spotlights; spotlight the graph plot instead"
                            : "'" + t.name() + "' is not on " + chartWord(t) + alsoOn(t);
                }
                case GRAPH, GRAPH_NOTE -> {
                    GraphPanel g = graphFor(t);
                    if (t.graph() != null && g == null) yield noSuchGraph(t.graph());
                    yield g == null ? "no graph is open — the graph verb draws one"
                            : "'" + t.name() + "' is not on " + chartWord(t) + alsoOn(t);
                }
                case MENU -> topLevelMenu(t.menuName()) == null
                        ? "no menu '" + t.menuName() + "' — the menus are " + topLevelMenuNames() + retiredNote(t.menuName())
                        : "the " + t.menuName() + " menu opened as a separate window here — it does not fit inside the "
                        + "analyser window, so it cannot be lit. Enlarge the window and try again";
                case MENU_ITEM -> {
                    javax.swing.JMenu m = topLevelMenu(t.menuName());
                    yield m == null ? "no menu '" + t.menuName() + "' — the menus are " + topLevelMenuNames()
                            + retiredNote(t.menuName()) + whereIsNote(t)
                            : menuItemFor(t) == null ? "no item '" + t.menuItem() + "' in the " + m.getText() + " menu — its items are "
                            + menuItemTexts(m) + " (a submenu's items cannot be lit)" + whereIsNote(t)
                            : "the " + m.getText() + " menu opened as a separate window here — it does not fit inside the "
                            + "analyser window, so it cannot be lit. Enlarge the window and try again";
                }
                case PROJECT, PROJECT_ROW -> "the Project panel is hidden or has no such section — its rail toggle shows it";
                default -> "'" + t.name() + "' is not on screen";
            };
        }
    };

    /**
     * Why a design target is not lit, said as the one reason that applies. It used to be one sentence for all of
     * them ("unavailable, or missing, ambiguous or outside"), which a model read as "the design is not open" when
     * the design was open and the XML was simply too narrow to show the line.
     */
    private String designNotVisible(SpotlightTarget t) {
        var design = session().processor().designSession;
        if (design.revision() == null) return "no session design is open — open {design: <path>} first";
        String noun = design.builder() == null ? "bean" : "node";
        if (t.family() == SpotlightTarget.Family.DESIGN_BEAN) {
            int n = design.namedLines(t.argument()).size();
            if (n == 0) return "no " + noun + " '" + t.argument() + "' in " + design.path() + (design.builder() == null ? " (context.design.beans lists them)" : " (context.design.nodes lists literal names)");
            if (n > 1) return noun + " id '" + t.argument() + "' is declared " + n + " times in " + design.path()
                    + "; light it by line with source:design:line:<n>";
        }
        // M80: a range's TO line past the end refuses the whole range (not clamped) — the single-line policy, said
        // for the range it was asked for.
        if (t.family() == SpotlightTarget.Family.DESIGN_LINE && t.lineTo() > design.lines())
            return "line " + (t.lineFrom() == t.lineTo() ? String.valueOf(t.lineFrom()) : t.lineFrom() + "-" + t.lineTo())
                    + " is outside " + design.path() + " (1–" + design.lines() + ")";
        if (t.family() == SpotlightTarget.Family.DESIGN)
            return "the design is open but its view is not on screen: the Source pane is hidden or too small";
        if (t.family() == SpotlightTarget.Family.DESIGN_LINE && t.lineFrom() != t.lineTo())
            return "the design is open but that range is not on screen: the Source pane is too small to show it. "
                    + "Widen the window or the side panel, or light source:design";
        return "the design is open but that line is not on screen: the Source pane is too small to show it. "
                + "Widen the window or the side panel, or light source:design";
    }

    /** M80: for DESIGN_LINE, the reveal/scroll target is always the FIRST line — the range's start. */
    private Integer designTargetLine(SpotlightTarget target) {
        var design = session().processor().designSession;
        if (design.revision() == null) return null;
        if (target.family() == SpotlightTarget.Family.DESIGN) return 1;
        if (target.family() == SpotlightTarget.Family.DESIGN_LINE) return target.lineTo() <= design.lines() ? target.lineFrom() : null;
        var lines = design.namedLines(target.argument());
        return lines.size() == 1 ? lines.getFirst() : null;
    }

    // ---- M64.10: a graph target's chart — the named one, else the selected one -------------------------------

    private GraphPanel graphFor(SpotlightTarget t) {
        return t.graph() == null ? selectedGraphPanel() : graphTabs.graphNamed(t.graph());
    }

    private String noSuchGraph(String name) {
        return "no graph named '" + name + "' — the open graphs are " + graphTabs.graphNames();
    }

    private String chartWord(SpotlightTarget t) {
        return t.graph() != null ? "graph '" + t.graph() + "'" : "the selected graph ('" + graphTabs.selectedGraphName() + "')";
    }

    /** The refusal names the charts that DO have the target, so the caller can name one: graph:<name>:… */
    private String alsoOn(SpotlightTarget t) {
        java.util.List<String> have = new java.util.ArrayList<>();
        for (String name : graphTabs.graphNames()) {
            GraphPanel g = graphTabs.graphNamed(name);
            // never the chart the call was about: the selected one for a bare target, the NAMED one otherwise (review F2:
            // the refusal used to say "not on graph 'Spread'. It is on [Spread]")
            String about = t.graph() != null ? t.graph() : graphTabs.selectedGraphName();
            if (g == null || name.equals(about)) continue;
            boolean has = switch (t.family()) {
                case GRAPH_SERIES -> g.seriesLegendMatches(t.argument()) == 1;
                case GRAPH_NOTE -> g.chartPanel().noteCount() >= t.number();   // a fact, not a measurement of a chart that is not showing
                default -> false;
            };
            if (has) have.add(name);
        }
        if (have.isEmpty()) return "";
        boolean note = t.family() == SpotlightTarget.Family.GRAPH_NOTE;
        String part = note ? ":note:" + t.argument() : ":series:" + t.argument();
        // a note is numbered as the chart shows it (only notes in its window count), so a count is "may be", not "is"
        return (note ? ". It may be on " : ". It is on ") + have + " — name the chart: graph:" + have.get(0) + part;
    }

    // ---- M64.11: menu targets — the reveal opens the menu; it goes out when the menu closes ------------------

    /** Put every spotlight out — and a menu that was opened only to be lit closes with them. */
    private void clearSpotlightHere() {
        spotlightDismissed();
        boolean litMenu = spotlight.lit().stream().anyMatch(l -> l.target().regionMatches(true, 0, "menu:", 0, 5));
        spotlight.clearSpotlight();
        designSpotlightRevisions.clear();
        if (litMenu) javax.swing.MenuSelectionManager.defaultManager().clearSelectedPath();
    }

    private final java.util.Set<javax.swing.JMenu> menusWiredForSpotlight = new java.util.HashSet<>();

    private void openMenuForSpotlight(String menuName) {
        javax.swing.JMenu m = topLevelMenu(menuName);
        if (m == null) return;
        if (menusWiredForSpotlight.add(m)) {
            m.getPopupMenu().addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
                @Override public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e) { }
                @Override public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e) { }
                @Override public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e) {
                    // a lit menu that closes (Escape, a click elsewhere, the item chosen) takes ITS spotlights with it:
                    // pointing at where a menu used to be is the failure this feature is careful about. Only its own
                    // (review F3): opening a second menu closes the first, and this used to clear EVERYTHING — the
                    // second menu's fresh spotlight and any non-menu one — leaving that menu open with nothing lit
                    // while the echo said lit.
                    SwingUtilities.invokeLater(() -> {
                        if (m.getPopupMenu().isShowing()) return;
                        for (SpotlightOverlay.Lit l : spotlight.lit()) {
                            SpotlightTarget.Parsed p = SpotlightTarget.parse(l.target());
                            if (p.ok() && (p.target().family() == SpotlightTarget.Family.MENU
                                    || p.target().family() == SpotlightTarget.Family.MENU_ITEM)
                                    && p.target().menuName().equalsIgnoreCase(m.getText())) {
                                spotlight.remove(l.target());
                            }
                        }
                    });
                }
            });
        }
        if (!m.getPopupMenu().isShowing()) {
            // FlatLaf shows menus as HEAVYWEIGHT windows when it paints a drop shadow (always on macOS) — above the
            // glass pane, so nothing could be dimmed or cut out. For a menu that is going to be lit, ask for no
            // shadow and a lightweight popup: it then lives in this window's layered pane, under the overlay.
            m.getPopupMenu().putClientProperty("Popup.dropShadowPainted", Boolean.FALSE);
            m.getPopupMenu().putClientProperty("Popup.forceHeavyWeight", Boolean.FALSE);
            m.getPopupMenu().setLightWeightPopupEnabled(true);
            javax.swing.MenuSelectionManager.defaultManager().setSelectedPath(
                    new javax.swing.MenuElement[]{getJMenuBar(), m, m.getPopupMenu()});
        }
    }

    private JMenuItem menuItemFor(SpotlightTarget t) {
        javax.swing.JMenu m = topLevelMenu(t.menuName());
        if (m == null) return null;
        JMenuItem found = menuItemNamed(m, t.menuItem());
        // owner feedback (2026-10-17): an agent's old name for a renamed item still lights it (menu:AI:Posture)
        String alias = found == null ? MenuHints.alias(t.menuName(), t.menuItem()) : null;
        return alias == null ? found : menuItemNamed(m, alias);
    }

    private static JMenuItem menuItemNamed(javax.swing.JMenu m, String name) {
        for (java.awt.Component c : m.getPopupMenu().getComponents()) {
            if (c instanceof JMenuItem item && item.getText() != null && item.getText().trim().equalsIgnoreCase(name.trim())) return item;
        }
        return null;
    }

    /** Every top-level menu and its item texts, in menu-bar order — context's `menus`, and MenuHints' input. */
    java.util.Map<String, java.util.List<String>> menuMap() {
        java.util.Map<String, java.util.List<String>> out = MenuHints.ordered();
        javax.swing.JMenuBar bar = getJMenuBar();
        for (int i = 0; bar != null && i < bar.getMenuCount(); i++) {
            javax.swing.JMenu m = bar.getMenu(i);
            if (m != null && m.getText() != null) out.put(m.getText(), menuItemTexts(m));
        }
        return out;
    }

    /** " — <where the item is>" when a missed item exists elsewhere or was renamed; otherwise nothing. */
    private String whereIsNote(SpotlightTarget t) {
        String hint = MenuHints.whereIs(t.menuName(), t.menuItem(), menuMap());
        return hint == null ? "" : ". " + hint;
    }

    private static String retiredNote(String menu) {
        String note = MenuHints.retired(menu);
        return note == null ? "" : " (" + note + ")";
    }

    private static java.util.List<String> menuItemTexts(javax.swing.JMenu m) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (java.awt.Component c : m.getPopupMenu().getComponents()) {
            if (c instanceof JMenuItem item && item.getText() != null && !item.getText().isBlank()) out.add(item.getText());
        }
        return out;
    }

    /**
     * A popup (or an item in it) as the overlay sees it — only when the popup is LIGHTWEIGHT, i.e. inside this
     * window's layered pane, under the glass pane. A popup that does not fit the window becomes a heavyweight
     * window above everything: it cannot be dimmed or cut out, so it is "not visible" to the spotlight.
     */
    private java.util.Optional<java.awt.Rectangle> inWindowPopupPart(JComponent c) {
        if (c == null || !c.isShowing() || SwingUtilities.getWindowAncestor(c) != this) return java.util.Optional.empty();
        return visiblePart(c);
    }

    /** The overlay's dismissing press, with what was lit: a press ON a lit menu item chooses it (M64.11). */
    private void spotlightPressed(java.awt.Point at, java.util.List<SpotlightOverlay.Lit> wasLit) {
        for (SpotlightOverlay.Lit l : wasLit) {
            if (!l.target().regionMatches(true, 0, "menu:", 0, 5) || !l.bounds().contains(at)) continue;
            SpotlightTarget.Parsed parsed = SpotlightTarget.parse(l.target());
            if (!parsed.ok() || parsed.target().family() != SpotlightTarget.Family.MENU_ITEM) continue;
            JMenuItem item = menuItemFor(parsed.target());
            if (item != null && item.isEnabled()) SwingUtilities.invokeLater(item::doClick);
            return;
        }
    }

    /** Shared picture/reel boundary: human history is not an assistant-readable surface. */
    private boolean captureContainsPrivateHistory() {
        if (session != null) {
            var disk = session.processor().profileOnDisk.state();
            if (disk != null && disk.get("setAside") instanceof String previous
                    && !previous.isBlank() && status.getText() != null && status.getText().contains(previous)) return true;
        }
        if (startPanel != null && startPanel.isVisible()) {
            if (!config.recentProjects.isEmpty() || !config.recentBundles.isEmpty()) return true;
            if (session != null) {
                Object state = session.processor().sessionRecovery.echo().get("state");
                if (!java.util.Set.of("idle", "none", "checking").contains(state)) return true;
            }
        }
        for (javax.swing.MenuElement item : javax.swing.MenuSelectionManager.defaultManager().getSelectedPath()) {
            if (item == recentMenu || item == recentGraphmlMenu || item == recentProjectsMenu) return true;
        }
        return false;
    }

    /**
     * Paint {@code target} into an image, with the open menus and the live spotlight composited onto it — what the
     * {@code screenshot} verb writes, and what a reel's frames are (#82). Extracted so the two cannot diverge: a
     * reel whose frames were missing the spotlight would be a walkthrough that points at nothing.
     */
    java.awt.image.BufferedImage composeImage(java.awt.Component target) {
        if (target == null || target.getWidth() <= 0 || target.getHeight() <= 0
                || captureContainsPrivateHistory()) return null;
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(
                target.getWidth(), target.getHeight(), java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        try {
            target.paint(g);
            // M64.11: a lightweight popup (an open menu) lives in the layered pane's POPUP layer, not in the
            // content pane — paint it into the shot at its place, so a lit menu item is where it is on screen
            for (java.awt.Component popup : getLayeredPane().getComponentsInLayer(javax.swing.JLayeredPane.POPUP_LAYER)) {
                if (!popup.isShowing() || !holdsAMenu(popup)) continue;   // a tooltip is a popup too; it is not the point
                java.awt.Point at = SwingUtilities.convertPoint(popup.getParent(), popup.getLocation(), target);
                java.awt.Graphics2D pg = (java.awt.Graphics2D) g.create(at.x, at.y, popup.getWidth(), popup.getHeight());
                popup.paint(pg);
                pg.dispose();
            }
            // M64: the glass pane is NOT part of the content pane (or of a panel), so a live spotlight
            // has to be composited here — otherwise the shot a tutor takes to check what it lit would
            // show no spotlight at all. spec-spotlight assumed the opposite; it is corrected there.
            spotlight.paintOnto(g, target);
        } finally {
            g.dispose();
        }
        return img;
    }

    /** Is this POPUP-layer component a menu, or the panel a lightweight popup wraps one in? */
    private static boolean holdsAMenu(java.awt.Component c) {
        if (c instanceof javax.swing.JPopupMenu) return true;
        if (c instanceof java.awt.Container ct) {
            for (java.awt.Component child : ct.getComponents()) if (holdsAMenu(child)) return true;
        }
        return false;
    }

    private GraphPanel selectedGraphPanel() {
        String name = graphTabs.selectedGraphName();
        return name == null ? null : graphTabs.graphNamed(name);
    }

    private static String sideTabTitle(String word) {
        return switch (word) {
            case "summary" -> "Summary";
            case "source" -> "Source";
            case "graph" -> "Graph";
            case "topology" -> "Topology";
            case "reports" -> "Reports";
            default -> "Analyser assistant";
        };
    }

    private void selectSideTab(String word) {
        int i = sideTabs == null ? -1 : sideTabs.indexOfTab(sideTabTitle(word));
        if (i >= 0 && sideTabs.getSelectedIndex() != i) sideTabs.setSelectedIndex(i);
    }

    private static String projectSectionTitle(String word) {
        return switch (word) {
            case "log" -> ProjectModel.LOG;
            case "graph" -> ProjectModel.GRAPH;
            case "processors" -> ProjectModel.PROCESSORS;
            default -> ProjectModel.ROOTS;
        };
    }

    /** A rectangle in {@code c}'s coordinates, as the overlay sees it; empty for null or no area. */
    private java.util.Optional<java.awt.Rectangle> inOverlay(java.awt.Component c, java.awt.Rectangle r) {
        if (c == null || r == null || r.isEmpty() || !c.isShowing()) return java.util.Optional.empty();
        java.awt.Rectangle visible = SwingUtilities.convertRectangle(c, r, spotlight)
                .intersection(new java.awt.Rectangle(0, 0, spotlight.getWidth(), spotlight.getHeight()));
        return visible.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(visible);
    }

    /** The part of a component that is actually on screen — a scrolled-away target is not "here". */
    private java.util.Optional<java.awt.Rectangle> visiblePart(JComponent c) {
        return c == null ? java.util.Optional.empty() : inOverlay(c, c.getVisibleRect());
    }

    /**
     * The socket's entrance: resolve, light, and say exactly where — or refuse with the reason.
     *
     * <p>A call lights ONE target or a SET ({@code targets}), and a set is all-or-nothing. Without
     * {@code add} it replaces what is lit; with it, what is lit stays. Either way the reveal of a new target
     * can take a standing one off screen (another tab) — that one goes OUT, and the answer says so, because
     * a spotlight left pointing at a hidden thing is the failure this feature exists to avoid.
     */
    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult applySpotlight(Map<String, Object> params) {
        return applySpotlight(params, Map.of());
    }
    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult applySpotlight(Map<String, Object> params, Map<String, JavaBinding> prepared) {
        SpotlightTarget.Surface surface = prepared.isEmpty() ? spotlightSurface : new SpotlightTarget.Surface() {
            public void reveal(SpotlightTarget target) {
                JavaBinding binding = prepared.get(target.name());
                if (binding == null) spotlightSurface.reveal(target);
                else binding.viewer().revealJava(binding.anchor(), binding.lineFrom(), binding.lineTo());
            }
            public java.util.Optional<java.awt.Rectangle> bounds(SpotlightTarget target) {
                JavaBinding binding = prepared.get(target.name());
                return binding == null ? spotlightSurface.bounds(target)
                        : binding.viewer().javaBounds(binding.anchor(), binding.lineFrom(), binding.lineTo()).flatMap(b -> inOverlay(binding.viewer(), b.bounds()));
            }
            public String whyNotVisible(SpotlightTarget target) {
                return target.javaSource() ? "Java source anchor is no longer visible in its bound document" : spotlightSurface.whyNotVisible(target);
            }
        };
        if (!applyingJavaSpotlight) javaSpotlightTicket++;
        java.awt.Component tabBefore = applyingJavaSpotlight ? javaSpotlightTabBefore
                : sideTabs == null ? null : sideTabs.getSelectedComponent();
        if (Boolean.TRUE.equals(params.get("clear"))) {
            boolean was;
            Object only = params.get("target");
            if (only == null) {
                was = spotlight.isLit();
                clearSpotlightHere();
            } else {
                was = spotlight.remove(only.toString().trim());
                javaSpotlightBindings.remove(only.toString().trim());
            }
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            echo.put("cleared", only == null ? "all" : only.toString().trim());
            echo.put("wasLit", was);
            echo.put("lit", litEcho(false));
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("spotlight", "spotlight", echo);
        }
        SpotlightTarget.Requests asked = SpotlightTarget.requests(params);
        // the same judgement the executor made before it revealed any row — repeated here because this is the
        // frame's entrance too, and a rule stated once in a pure function costs nothing to apply twice
        String wrong = SpotlightTarget.precheck(asked, spotlight.lit().stream().map(SpotlightOverlay.Lit::target).toList(),
                store == null ? -1 : store.index().size());
        if (wrong != null) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(wrong);
        java.util.List<String> names = asked.requests().stream().map(SpotlightTarget.Request::target).toList();
        SpotlightTarget.SetResolution set = SpotlightTarget.resolveAll(names, surface);
        if (!set.ok()) {
            // refused: nothing new is lit. What WAS lit stays — unless the attempt's reveal hid it, in which
            // case it goes out and the refusal says so rather than leaving it pointing at a hidden tab.
            java.util.List<String> hidden = relightSpotlight();
            reportCanvasLeftAssistant(tabBefore);           // robot re-walk #1: the reveal may have moved the canvas
            // M64.11: a menu opened for a target that was then refused must not be left hanging open
            if (names.stream().anyMatch(n -> n.regionMatches(true, 0, "menu:", 0, 5))
                    && spotlight.lit().stream().noneMatch(l -> l.target().regionMatches(true, 0, "menu:", 0, 5))) {
                javax.swing.MenuSelectionManager.defaultManager().clearSelectedPath();
            }
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(set.reason() + (hidden.isEmpty() ? ""
                    : ". Trying brought another view forward, so " + hidden + " is no longer on screen and went out"));
        }
        java.util.List<String> wentOut = java.util.List.of();
        if (asked.add()) wentOut = relightSpotlight();
        else if (names.stream().anyMatch(n -> n.regionMatches(true, 0, "menu:", 0, 5))) spotlight.clearSpotlight();  // the new set needs the menu open
        else clearSpotlightHere();
        for (int i = 0; i < set.lit().size(); i++) {
            SpotlightTarget.Resolution r = set.lit().get(i);
            spotlight.add(r.target().name(), r.bounds(), asked.requests().get(i).caption());
            if (prepared.containsKey(r.target().name()))
                javaSpotlightBindings.put(r.target().name(), prepared.get(r.target().name()));
            if (r.target().name().startsWith("source:design") && session().processor().designSession.revision() != null)
                designSpotlightRevisions.put(r.target().name(), session().processor().designSession.revision());
        }
        // keep-clear is measured in relightSpotlight alone: litEcho below relights synchronously, before any paint
        SwingUtilities.invokeLater(this::relightSpotlight);     // once the layout the reveal queued has run
        reportCanvasLeftAssistant(tabBefore);               // robot re-walk #1: the answer is now behind another tab
        Map<String, Object> echo = new java.util.LinkedHashMap<>();
        echo.put("lit", litEcho(true));
        if (!wentOut.isEmpty()) echo.put("wentOut", wentOut);
        echo.put("note", "lit in the window; bounds are in the coordinates of a default `screenshot` — take one to "
                + "check each is where you meant. "
                + (spotlight.lit().size() > 1 ? "Each carries its number (n) on screen: use it in your sentence. " : "")
                + "They go out on any click, Escape, {clear: true}, or a verb that changes the view.");
        // keyed "spotlight", and shaped as context.spotlight is: a client learns {lit: [...]} once
        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("spotlight", "spotlight", echo);
    }

    /** What is lit, as {@code context} and the verb's echo both state it — one shape, so a client learns it once. */
    private java.util.List<Map<String, Object>> litEcho(boolean withBounds) {
        if (!applyingJavaSpotlight) relightSpotlight();
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (SpotlightOverlay.Lit l : spotlight.lit()) {
            Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("n", l.n());
            one.put("target", l.target());
            if (l.caption() != null) one.put("caption", l.caption());
            if (l.target().startsWith("source:design") && session().processor().designSession.revision() != null) {
                var design = session().processor().designSession;
                one.put("file", design.path()); one.put("revision", design.revision());
                one.put("captionRevision", designSpotlightRevisions.getOrDefault(l.target(), design.revision()));
                one.put("relationship", "unverified");
                // M80: a design line range echoes its bounds (line/toLine) and, like a Java range, whether the
                // viewport clipped it — unlike a single design line, which is all-or-nothing and never partial
                SpotlightTarget.Parsed dp = SpotlightTarget.parse(l.target());
                if (dp.ok() && dp.target().family() == SpotlightTarget.Family.DESIGN_LINE) {
                    SpotlightTarget dt = dp.target();
                    one.put("line", dt.lineFrom());
                    if (dt.lineFrom() != dt.lineTo()) {
                        one.put("toLine", dt.lineTo());
                        sourcePanel.designBounds(design.path(), dt.lineFrom(), dt.lineTo())
                                .ifPresent(band -> one.put("partial", band.partial()));
                    }
                }
            }
            JavaBinding binding = javaSpotlightBindings.get(l.target());
            if (binding != null) {
                var doc = binding.anchor().document();
                one.put("fqn", binding.anchor().fqn()); one.put("document", doc.identity());
                one.put("revision", doc.revision()); one.put("revisionBasis", "rendered-text-utf8");
                one.put("lookup", "source-viewer"); one.put("selectionPolicy", "first-match");
                one.putAll(doc.origin()); one.put("relationship", "unverified");
                one.put("destination", binding.destination());
                one.put("anchor", binding.lineFrom() == null ? "document" : "line");
                if (binding.lineFrom() != null) {
                    one.put("line", binding.lineFrom());
                    if (!binding.lineFrom().equals(binding.lineTo())) one.put("toLine", binding.lineTo());
                    binding.viewer().javaBounds(binding.anchor(), binding.lineFrom(), binding.lineTo())
                            .ifPresent(band -> one.put("partial", band.partial()));
                }
            }
            if (withBounds) {
                java.awt.Rectangle c = SwingUtilities.convertRectangle(spotlight, spotlight.cutOutOf(l.target()), getContentPane());
                one.put("bounds", Map.of("x", c.x, "y", c.y, "width", c.width, "height", c.height));
            }
            out.add(one);
        }
        return out;
    }

    /**
     * M48.7 — the shared canvas's handoff section: the session's posture and the mode selector's record.
     * ONE state with two writers (`open {posture | record}` and the AI menu) and two readers (`context.handoff`
     * and the Project panel). Session-scoped: a project transition clears it; nothing is persisted.
     */
    private final telamin.fluxtion.audit.analyser.analyser.llm.CanvasHandoff.State handoff =
            new telamin.fluxtion.audit.analyser.analyser.llm.CanvasHandoff.State();

    /** The person's half of the write path — the same rules as the socket's, attributed to "you". */
    private void applyHandoffFromMenu(Map<String, Object> params) {
        var refused = handoff.apply(params, telamin.fluxtion.audit.analyser.analyser.llm.CanvasHandoff.Author.HUMAN,
                java.time.Instant.now());
        if (refused.isPresent()) {
            JOptionPane.showMessageDialog(this, UiText.inert(refused.get()), "Handoff not changed", JOptionPane.WARNING_MESSAGE);
            return;
        }
        refreshProjectPanel();
        status.setText("Shared canvas updated — an AI client sees it in context.handoff");
    }

    /**
     * Place the selector's {@code --json} output from a file the person chooses. The analyser reads the
     * file and nothing else: it does not start the selector (D-AI4 — nothing on this menu runs anything).
     */
    private void placeHandoffRecordFromFile() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("The mode selector's --json record");
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Object parsed;
        try {
            Path file = fc.getSelectedFile().toPath();
            if (Files.size(file) > 1_000_000) throw new java.io.IOException("larger than 1 MB — not a selector record");
            parsed = telamin.fluxtion.audit.analyser.analyser.llm.Json.parse(Files.readString(file));
        } catch (java.io.IOException | RuntimeException ex) {
            JOptionPane.showMessageDialog(this, UiText.inert("Could not read a JSON record from that file: " + ex.getMessage()),
                    "Handoff not changed", JOptionPane.WARNING_MESSAGE);
            return;
        }
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("record", parsed);
        applyHandoffFromMenu(params);
    }

    /** The profile file a pointer edit lands in — named in the dialog, because it is committed (D-AI7). */
    private Path profileFile() {
        return project.hasProject() ? project.activeFile() : null;
    }

    /** The project root pointers are stored relative to, or null when no project is open. */
    private Path projectRoot() {
        return project.hasProject()
                ? telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile())
                : null;
    }

    /**
     * Where the Source panel's roots came from, and the way to change that — the tail of its "No source
     * to show" placeholder. The roots alone cannot tell "the wrong project is in force" from "a root is
     * missing". Found 2026-09-16: a log was opened over the socket while an older checkout's project was
     * active; the offer to load the log's own project (M35.7 never shows a dialog on that path) went by as
     * a status-line note, and the placeholder listed the old project's root as if it were the right one.
     */
    private String sourceLookupHint() {
        StringBuilder sb = new StringBuilder();
        if (project.hasProject()) {
            sb.append("These roots come from the project \"").append(project.activeName()).append("\" at\n")
              .append("    ").append(projectRoot()).append('\n');
        }
        if (pendingProjectOffer != null) {
            Path root = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(pendingProjectOffer);
            if (!sb.isEmpty()) sb.append('\n');
            sb.append("The open log sits inside a project whose settings are NOT in force:\n")
              .append("    ").append(root).append('\n')
              .append("Load it and its own source roots are searched instead:\n")
              .append("    Project ▸ Open project…  and choose  ").append(pendingProjectOffer).append('\n')
              .append("    or over the socket:  open {project: \"").append(pendingProjectOffer).append("\"}\n");
        }
        return sb.toString();
    }

    /**
     * AI ▸ Compiler account… and the start page's Compiler account chip: the one door to the CA-1 dialog. RAPID-OFF
     * (2026-11-07): compiler sign-in is the only route to the hosted generator.
     */
    private void openCompilerAccount() {
        CompilerAccountDialog.show(this, config, this::saveConfigQuietly);
    }

    /** A profile edit: persist, then re-render every surface that states what is in force. */
    private void onProfileEdited() {
        onConfigChanged();
        refreshProjectPanel();
    }

    private void revealPath(String path) {
        if (path == null || path.isBlank()) return;
        try {
            java.awt.Desktop.getDesktop().open(new java.io.File(path));
        } catch (Exception ignored) {
            // the item is only enabled when the directory is configured; a failure here is not worth a modal
        }
    }

    private void openDocsPage(String page) {
        try {
            java.awt.Desktop.getDesktop().browse(java.net.URI.create(
                    "https://telaminai.github.io/fluxtionauditlog-analyser/" + page));
        } catch (Exception ignored) {
        }
    }


    private void buildLayout() {
        // The records table and the detail pane compute their own minimums from their rows and lines
        // (owner, 2026-10-18): small, so the splits still move freely -- the content's own minimum would
        // pin them -- but never below a readable floor. See factsSplit.

        // Search sits directly above the Records table it filters
        searchField.setToolTipText("Filter by eventToString / thread / nodeLogs (case-insensitive); combines with the other filters. Enter to remember.");
        searchField.setEnabled(false);
        searchField.setPreferredSize(new Dimension(260, searchField.getPreferredSize().height));
        searchField.setHistory(config.searchHistory);
        // Search grows to fill the width; a Clear-history button sits on the right of the same row
        // Label, box, controls: one line while the box keeps a usable width, the controls on a second line below it in
        // a narrow Facts column (robot walk, 900x680: the controls were laid over the label and the box vanished)
        SearchRowLayout searchLayout = new SearchRowLayout(6, 4);
        JPanel searchRow = new JPanel(searchLayout);
        searchRow.setBorder(BorderFactory.createEmptyBorder(0, 0, 4, 0));   // a little room below search
        searchRow.add(new JLabel("Search:"));
        searchRow.add(searchField);                        // takes the width the label and the controls leave
        JButton clearHistory = new JButton("Clear history");
        clearHistory.setToolTipText("Clear the saved search history (does not change the current search)");
        clearHistory.addActionListener(e -> clearSearchHistory());
        // Event types and Columns live HERE, next to Search: all three narrow what the Records table
        // shows, and the two that sat on the west rail were a column away from the thing they filtered.
        eventTypesToggle.setSelected(!config.eventFilterCollapsed);
        eventTypesToggle.setHorizontalTextPosition(SwingConstants.LEADING);   // the selection badge follows the name
        eventTypesToggle.addActionListener(e -> showEventTypes(eventTypesToggle.isSelected()));
        renderEventTypesToggle(null);
        JButton columnsButton = new JButton("Columns");
        columnsButton.setToolTipText("Choose which columns the Records table shows");
        columnsButton.addActionListener(e -> {
            JPopupMenu popup = new JPopupMenu();
            for (java.awt.Component item : buildColumnsMenu().getMenuComponents()) popup.add(item);
            popup.show(columnsButton, 0, columnsButton.getHeight());
        });
        JPanel recordControls = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 4, 0));
        recordControls.setOpaque(false);
        recordControls.add(eventTypesToggle);
        recordControls.add(columnsButton);
        recordControls.add(clearHistory);
        searchRow.add(recordControls);
        searchRow.addComponentListener(new java.awt.event.ComponentAdapter() {
            private Boolean wrapped;
            @Override public void componentResized(java.awt.event.ComponentEvent e) {
                boolean now = searchLayout.wraps(searchRow, searchRow.getWidth());
                if (wrapped == null || wrapped != now) { wrapped = now; searchRow.revalidate(); }
            }
        });
        // "Records" header on top, then the Search row, then the event-type checklist it toggles,
        // then the table. The checklist FILTERS these records, so it belongs in the Facts column with
        // them -- it sat in Context, a column away from the thing it acts on, which the column names
        // made plain the moment they went up (owner, 2026-09-30).
        tableArea = new JPanel(new BorderLayout()) {
            /**
             * The Search row, the checklist's full floor and its divider when it shows, and the records
             * table's floor: the records/detail split honours this on a drag, so neither list is squeezed.
             */
            @Override public Dimension getMinimumSize() {
                java.awt.Insets in = getInsets();
                java.awt.Component north = ((BorderLayout) getLayout()).getLayoutComponent(BorderLayout.NORTH);
                int h = in.top + in.bottom + (north == null ? 0 : north.getPreferredSize().height)
                        + tablePanel.getMinimumSize().height;
                if (eventFilterPanel.isVisible() && eventTypesSplit != null) {
                    h += eventFilterPanel.rowsFloor() + eventTypesSplit.getDividerSize();
                }
                return new Dimension(100, h);
            }
        };
        tableArea.setBorder(UiTheme.section("Records"));
        // the Search row, then what the filters hide (each with its undo) while some records are hidden
        JPanel recordsNorth = new JPanel(new BorderLayout());
        recordsNorth.setOpaque(false);
        recordsNorth.add(hiddenLine, BorderLayout.NORTH);
        recordsNorth.add(searchRow, BorderLayout.CENTER);
        tableArea.add(recordsNorth, BorderLayout.NORTH);
        tablePanel.setEmptyStateUndo(this::undoRecordsFilter);
        eventFilterPanel.setVisible(!config.eventFilterCollapsed);
        // RESIZABLE, not a fixed band. BorderLayout.NORTH grants a component its full preferred
        // height, and the checklist grows with the log's event types: on a log with many it took the
        // whole Facts column and starved the records table (CI caught a native press missing it). A
        // fixed fraction fixed that and produced the opposite complaint -- "too small when we have a
        // lot of event types" (owner, 2026-09-30). No constant serves both, so the person decides: a
        // split with a sensible default and a floor for each side, and the divider is remembered.
        eventTypesSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, eventFilterPanel, tablePanel);
        eventTypesSplit.setBorder(BorderFactory.createEmptyBorder());
        eventTypesSplit.setContinuousLayout(true);
        eventTypesSplit.setResizeWeight(0);        // growing the window grows the TABLE
        // No one-touch arrows: collapsing to nothing is what the Event types toggle is for, and the arrow
        // ignored the checklist's three-row floor (owner, 2026-10-18).
        // The checklist's minimum size is its own, computed from its rows -- see EventFilterPanel.
        eventTypesSplit.addPropertyChangeListener(JSplitPane.DIVIDER_LOCATION_PROPERTY, e -> {
            if (eventFilterPanel.isVisible() && eventTypesSplit.getDividerLocation() > 0) {
                config.eventTypesDivider = eventTypesSplit.getDividerLocation();
            }
        });
        // A divider the person did not just drag can still sit under the checklist's floor: the floor
        // grows when a log's rows arrive, and the column can shrink. Re-fit whenever either happens.
        java.awt.event.ComponentAdapter refit = new java.awt.event.ComponentAdapter() {
            @Override public void componentResized(java.awt.event.ComponentEvent e) { fitFactsColumnLater(); }
        };
        eventFilterPanel.addComponentListener(refit);
        eventTypesSplit.addComponentListener(refit);
        eventFilterPanel.addPropertyChangeListener(EventFilterPanel.FLOOR_PROPERTY, e -> fitFactsColumnLater());
        layoutEventTypes();

        // The investigation keeps records, detail and output tabs together. The start page is a
        // separate workspace card, so its choices can use the full content width when no log is open.
        JPanel factsColumn = new JPanel(new BorderLayout());
        factsColumn.add(columnHeading("Facts",
                "What the run did: the audit log, as recorded. Nothing here is editable."), BorderLayout.NORTH);
        JSplitPane mainSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tableArea, detailPanel);
        factsSplit = mainSplit;
        mainSplit.addComponentListener(refit);
        mainSplit.setResizeWeight(0.45);
        mainSplit.setDividerLocation(330);
        mainSplit.setContinuousLayout(true);   // live relayout while dragging
        // No one-touch arrows: they jumped past the records' and checklist's floors (owner, 2026-10-18).

        sideTabs = UiText.plain(new JTabbedPane());   // right pane = outputs only (Event types moved to the left rail)
        sideTabs.addTab("Summary", summaryPanel);
        sideTabs.addTab("Source", sourcePanel);
        sideTabs.addTab("Graph", graphTabs);
        sideTabs.addTab("Topology", topologyPanel);
        reportsPanel = new ReportsPanel(
                () -> java.util.List.copyOf(config.reports),
                spec -> telamin.fluxtion.audit.analyser.analyser.report.ReportResolver.resolve(
                        spec, store == null ? null : store.index(), loadedLogName(), logProvenance(),
                        findings, new java.util.HashSet<>(graphTabs.graphNames()), focusNames(),
                        filter),
                sec -> store == null
                        ? new telamin.fluxtion.audit.analyser.analyser.report.ReportVerb.AssembledTable(
                                new telamin.fluxtion.audit.analyser.analyser.report.ReportRenderer.TableData(
                                        sec.columns(), java.util.List.of(), new boolean[0],
                                        sec.rowWhen(), sec.rowWhenLabel()),
                                java.util.List.of("no log is loaded"))
                        : telamin.fluxtion.audit.analyser.analyser.report.ReportVerb
                                .assembleTable(sec, store, this::coverageForReport),
                row -> openRecordFromReport(row),
                gname -> { sideTabs.setSelectedComponent(graphTabs); revealGraphByName(gname); },
                // #198 review F4: a topology section with no focus is the whole graph, so its link shows the whole graph —
                // it also leaves a focus narrowed earlier, as the topology verb's showAll does
                fname -> { sideTabs.setSelectedComponent(topologyPanel);
                    if (fname != null) topologyPanel.recallFocus(fname); else topologyPanel.showAll(); },
                snap -> snap.applyTo(filter),
                name -> exportReportPdfWithChooser(name),
                this::removeReport,
                this::renameReport);
        reportsPanel.setLogFindings(() -> store == null ? null : sessionSnapshot().producerFindings());   // D-MA0c
        reportsPanel.setRestore(this::restorableReports, this::restoreReport);   // PR #33: a delete is recoverable
        walksPanel = new WalksPanel(() -> java.util.List.copyOf(config.walks),
                params -> walkVerb.run(params, WalkVerb.ORIGIN_REPORTS_TAB),
                () -> telamin.fluxtion.audit.analyser.analyser.config.WalkBin.restorable(config));
        walksPanel.onConversation = w -> openConversationEditor(w.name());   // OA-3
        walksPanel.onReel = w -> recordReelWithChooser(w.name());            // #82
        reportsPanel.addWalks(walksPanel);
        walksPanel.refresh();
        sideTabs.addTab("Reports", reportsPanel);
        projectOutputsPanel.installTab(sideTabs);
        reportsPanel.refresh();
        assistantDock.add(assistantPanel, BorderLayout.CENTER);
        sideTabs.addTab("Analyser assistant", assistantDock);

        mainSplit.setMinimumSize(new Dimension(200, 120));
        sideTabs.setMinimumSize(new Dimension(200, 120));
        // Each tab's content has its own preferred size — the canvas asks for 640x420, a chart more — and
        // a JTabbedPane reports the SELECTED tab's preference as its own. Left alone the split re-lays out
        // to suit whichever tab is showing, so the divider walks about as you switch between them. Pinning
        // the minimums stops the content forcing a move; restoring the location below covers the rest.
        for (java.awt.Component tab : new java.awt.Component[]{
                summaryPanel, sourcePanel, graphTabs, topologyPanel, projectOutputsPanel, assistantDock}) {
            if (tab instanceof JComponent c) c.setMinimumSize(new Dimension(200, 120));
        }
        startPanel = new StartPanel(new StartPanel.Actions() {
            @Override public void openDemo(Path log, boolean withGraph) { openDemoLog(log, withGraph); }
            @Override public void openSampleProject() { MainFrame.this.openSampleProject(); }
            @Override public void openGuidedTour() { MainFrame.this.openSampleProject(true); }
            @Override public void openExistingProject() { chooseAndOpenProject(); }
            @Override public void showTab(String name) { selectTab(name); }
            @Override public void openOwnLog() { chooseFile(); }
            @Override public void openSettings() {
                ConfigPanel.show(MainFrame.this, config, MainFrame.this::onConfigChanged,
                        MainFrame.this::readerSummaries);
            }
            @Override public void openCompilerAccount() { MainFrame.this.openCompilerAccount(); }
            // M74 P2 (§5.8): the prompt's button and the no-AI fallbacks, through the page's one Actions interface
            @Override public void pressStartPrompt(String entryId, String text) {
                MainFrame.this.pressStartPrompt(entryId, text);
            }
            @Override public void answerStartNoLog(long request, StartPromptView.NoLogAction c) {
                MainFrame.this.answerStartNoLog(request,
                        telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.NoLogChoice.valueOf(c.name()));
            }
            @Override public void openUserGuide(String page) {
                if (page == null || page.isBlank()) showHelp(); else openDocsPage(page);
            }
            @Override public void copyStartPrompt(String entryId, String text) { MainFrame.this.copyStartPrompt(entryId, text); }
            @Override public void installClaudeCode() { openDocsUrl("https://docs.claude.com/en/docs/claude-code/setup"); }
            @Override public String claudeSearched() { return claudeSearchedLine(); }
            @Override public telamin.fluxtion.audit.analyser.analyser.assistant.PromptPack.Pack promptPack(long ref) {
                return promptPacks.get(ref);
            }
            @Override public void returnToMainOptions() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ReturnToMainOptions("start page"));
            }
            @Override public void downloadExample(int entryIndex) { MainFrame.this.downloadExample(entryIndex); }
            // M77-2: the AI block and line — the person's acts, reported; aiSetup decides
            @Override public void setUpAiChoose(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Choice c) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupChoiceMade(c));
            }
            @Override public void setUpAiContinue() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupContinue(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Step.CHOICE));
            }
            @Override public void setUpAiNotNow() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupFirstRunDismissed());
            }
            @Override public void openSetUpAi() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupRequested(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Origin.START_LINE));
            }
            @Override public void openClientSetUp() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupRequested(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Origin.CONNECT));
            }
            @Override public void setUpAiTurnOffAccess() {
                requestExternalAccess(false, telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AccessOrigin.SETUP);
            }
            @Override public void setUpAiAlsoTurnOff(boolean on) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupAlsoTurnOffChosen(on));
            }
            @Override public void backToRecords() { syncRecordsCard(); }
            @Override public void openProjectDesign() { chooseDesignFile(false); }
            @Override public void openProjectDiagnostics() { chooseDesignFile(true); }
            @Override public void openProjectTopology() {
                sessionInteractive = true;
                topologyPanel.chooseFile();
                showTab("Topology");
                if (topologyPanel.hasGraph()) showWorkspace(false);
            }
            @Override public void openGraphml() { openProjectTopology(); }
            @Override public void newProject() { chooseAndCreateProject(); }
            @Override public void newProjectFromTemplate() { chooseTemplateProject(); }
            @Override public void openExperiment() { chooseExperiment(); }
            @Override public void investigateIncident() { chooseIncidentEvidence(); }
            @Override public void openRecentBundle(String path) { loadExperiment(Path.of(path)); }

            @Override public void forgetRecent(String path, boolean bundle) {
                // The LIST is machine-local navigation; the file is not touched.
                if (bundle) config.recentBundles.removeIf(b -> b.path().equals(path));
                else config.recentProjects.remove(path);
                saveConfigQuietly();
                rebuildRecentMenu();
                refreshStartRecents();
            }

            @Override public void revealRecent(String path) {
                Path file = Path.of(path);
                try {
                    // Desktop.browseFileDirectory is the portable reveal, but it is unimplemented on
                    // several platforms and throws; fall back to opening the containing folder.
                    if (java.awt.Desktop.isDesktopSupported()
                            && java.awt.Desktop.getDesktop().isSupported(
                                    java.awt.Desktop.Action.BROWSE_FILE_DIR)) {
                        java.awt.Desktop.getDesktop().browseFileDirectory(file.toFile());
                    } else if (file.getParent() != null) {
                        java.awt.Desktop.getDesktop().open(file.getParent().toFile());
                    }
                } catch (RuntimeException | java.io.IOException ex) {
                    status.setText("Could not reveal " + file.getFileName() + ": " + ex.getMessage());
                }
            }

            @Override public void renameRecent(String path, boolean bundle) {
                Path file = Path.of(path);
                if (!Files.isRegularFile(file)) {
                    status.setText("Cannot rename: " + path + " is no longer there.");
                    return;
                }
                String chosen = JOptionPane.showInputDialog(MainFrame.this, "New name for this file:",
                        file.getFileName().toString());
                if (chosen == null || chosen.isBlank()
                        || chosen.equals(file.getFileName().toString())) {
                    return;
                }
                if (chosen.contains("/") || chosen.contains("\\")) {
                    status.setText("A name, not a path: " + chosen);
                    return;
                }
                Path target = file.resolveSibling(chosen);
                if (Files.exists(target)) {
                    status.setText("Already there: " + chosen);
                    return;
                }
                try {
                    Files.move(file, target);
                } catch (java.io.IOException ex) {
                    status.setText("Could not rename: " + ex.getMessage());
                    return;
                }
                // the recent entry follows the file, keeping everything keyed on it — for a bundle that
                // is its remembered source anchor, which is keyed on the .fexp path
                if (bundle) {
                    for (int i = 0; i < config.recentBundles.size(); i++) {
                        var b = config.recentBundles.get(i);
                        if (b.path().equals(path)) {
                            config.recentBundles.set(i, new telamin.fluxtion.audit.analyser.analyser.config
                                    .AppConfig.RecentBundle(target.toString(), b.identity(), b.notes(),
                                    b.sourceRoots()));
                        }
                    }
                } else {
                    int at = config.recentProjects.indexOf(path);
                    if (at >= 0) config.recentProjects.set(at, target.toString());
                }
                saveConfigQuietly();
                rebuildRecentMenu();
                refreshStartRecents();
                status.setText("Renamed to " + chosen);
            }
            @Override public void openRecentProject(String path) {
                requestProject(Path.of(path), telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.EXPLICIT_SWITCH, "start-recent");
            }
            @Override public void restoreSession(long generation) { if (recovery != null) recovery.restore(generation); }
            @Override public void dismissSessionRestore(long generation) { if (recovery != null) recovery.dismiss(generation); }
        }, text -> status.setText(text));
        factsColumn.add(mainSplit, BorderLayout.CENTER);
        JPanel canvasColumn = new JPanel(new BorderLayout());
        JPanel canvasNorth = new JPanel(new BorderLayout());
        canvasNorth.add(columnHeading("Canvas",
                "What you make of it: charts, source, topology, reports — your working views."), BorderLayout.NORTH);
        buildAnswerAway();
        canvasNorth.add(answerAway, BorderLayout.SOUTH);           // robot re-walk #1: the way back to the answer
        canvasColumn.add(canvasNorth, BorderLayout.NORTH);
        canvasColumn.add(sideTabs, BorderLayout.CENTER);
        JSplitPane center = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, factsColumn, canvasColumn);
        center.setDividerSize(9);          // constant, rather than whatever the tab's content implies
        sideTabs.addChangeListener(e -> {
            reportWalkViewChanged();
            // robot re-walk #1: the docked assistant's tab is shown again — the way back is no longer needed
            if (session != null && sideTabs.getSelectedComponent() == assistantDock) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantTabShown(
                        "canvas tab"));
            }
            sourceViewportChanged();
            // read now, restore after the tab change has re-laid out
            int location = center.getDividerLocation();
            SwingUtilities.invokeLater(() -> {
                if (center.getDividerLocation() != location) center.setDividerLocation(location);
            });
        });
        center.setResizeWeight(0.55);
        center.setDividerLocation(630);
        center.setContinuousLayout(true);
        center.setOneTouchExpandable(true);

        // top = toolbar over filter bar; left rail = event-type checklist
        JPanel north = new JPanel(new BorderLayout());
        north.add(buildToolBar(), BorderLayout.NORTH);
        north.add(buildFilterBar(), BorderLayout.CENTER);
        workspaceChrome = north;
        add(north, BorderLayout.NORTH);
        // m6: no fixed preferred height — the checklist asks for its rows' height, up to its own maximum
        // M37 (owner, 2026-08-27): the west column is DRAGGABLE, not a fixed 240px. The Project panel put
        // paths and class names in it, and a width chosen for a checklist of event names is the wrong
        // width for those. Persisted like every other layout choice (config.westWidth).
        westOuter = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, buildWestRail(), center);
        westOuter.setResizeWeight(0.0);              // extra window width goes to the records, as before
        westOuter.setContinuousLayout(true);
        westOuter.setBorder(BorderFactory.createEmptyBorder());
        // the SAME rule layoutWest applies on a toggle — a frame that starts with both panels off starts collapsed
        westOuter.setDividerLocation(westDividerFor(westHasPanel(), config.westWidth, navRail.getPreferredSize().width));
        westOuter.addPropertyChangeListener(JSplitPane.DIVIDER_LOCATION_PROPERTY, e -> {
            if (westHasPanel()) config.westWidth = westOuter.getDividerLocation();   // a collapsed rail is not a choice of width
        });
        workspaceCards.add(startPanel, "start");
        workspaceCards.add(westOuter, "investigation");
        // owner hands-on 2026-10-18b: a proposal waiting for the person is said ABOVE the start page and the workspace, so it
        // is seen wherever the assistant is — docked behind another tab, or popped out behind this window
        buildProposalCue();
        JPanel workspaceArea = new JPanel(new BorderLayout());
        JPanel workspaceNotices = new JPanel();
        workspaceNotices.setLayout(new javax.swing.BoxLayout(workspaceNotices, javax.swing.BoxLayout.Y_AXIS));
        workspaceNotices.add(proposalCue);
        workspaceNotices.add(profileBanner);
        workspaceArea.add(workspaceNotices, BorderLayout.NORTH);
        workspaceArea.add(workspaceCards, BorderLayout.CENTER);
        add(workspaceArea, BorderLayout.CENTER);

        JPanel statusBar = new JPanel(new BorderLayout());
        workspaceStatusBar = statusBar;
        java.awt.Color statusLine = UIManager.getColor("Component.borderColor");
        statusBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0,
                        statusLine != null ? statusLine : java.awt.Color.GRAY),
                BorderFactory.createEmptyBorder(4, 8, 4, 8)));
        UiTheme.status(status);
        // M77-3 (OD-77.11): the closing line's one-click "Turn it off", shown only while aiSetup offers it
        JPanel statusWest = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
        statusWest.setOpaque(false);
        statusWest.add(status);
        aiSetupTurnOff.setVisible(false);
        aiSetupTurnOff.setBorderPainted(false);
        aiSetupTurnOff.setContentAreaFilled(false);
        aiSetupTurnOff.setMargin(new java.awt.Insets(0, 6, 0, 0));
        aiSetupTurnOff.setForeground(UiTheme.accentText());
        aiSetupTurnOff.addActionListener(e -> requestExternalAccess(false,
                telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AccessOrigin.SETUP));
        statusWest.add(aiSetupTurnOff);
        statusBar.add(statusWest, BorderLayout.WEST);
        statusBar.add(mcpLight, BorderLayout.CENTER);      // D-AI9: is an AI client reaching THIS window?
        progress.setIndeterminate(true);
        progress.setVisible(false);
        progress.setPreferredSize(new Dimension(140, 14));
        statusBar.add(progress, BorderLayout.EAST);
        add(statusBar, BorderLayout.SOUTH);
    }

    /** Kept so a spotlight can find a button by the word on it (M64 {@code toolbar:<name>}). */
    private JToolBar toolBar;

    private JToolBar buildToolBar() {
        JToolBar tb = new JToolBar();
        toolBar = tb;
        tb.setFloatable(false);
        tb.setBorder(BorderFactory.createEmptyBorder(3, 4, 3, 4));   // a little breathing room
        tb.add(toolButton("Open", ToolIcons.open(), "Open a log file", this::chooseFile));
        tb.add(toolButton("Open S3", ToolIcons.bucket(), "Open s3://bucket/key (via the aws CLI)", this::chooseS3));
        tb.addSeparator();
        tb.add(toolButton("Flag", ToolIcons.flag(), "Flag / unflag the selected rows (F)",
                () -> toggleFlags(tablePanel.selectedModelRows())));
        JToggleButton flaggedOnlyBtn = new JToggleButton("Flagged only", ToolIcons.funnel());
        flaggedOnlyBtn.setToolTipText("Show only flagged rows");
        flaggedOnlyBtn.setFocusable(false);
        flaggedOnlyBtn.setIconTextGap(6);
        flaggedOnlyButton = flaggedOnlyBtn;
        flaggedOnlyBtn.addActionListener(e -> setFlaggedOnly(flaggedOnlyBtn.isSelected()));
        tb.add(flaggedOnlyBtn);
        tb.addSeparator();
        tb.add(toolButton("Next", ToolIcons.warning(), "Jump to the next anomaly — parse-error / breach / NaN (F3)",
                () -> gotoAnomaly(true)));
        tb.add(toolButton("Prev", ToolIcons.warning(), "Jump to the previous anomaly (Shift+F3)", () -> gotoAnomaly(false)));
        tb.addSeparator();
        askToolButton = toolButton(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("surface.TOOLBAR.label"),
                ToolIcons.chat(), telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("surface.TOOLBAR.none"),
                () -> askSingle(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.TOOLBAR));
        askToolButton.setEnabled(false);
        // the pinned spotlight vocabulary names this entrance toolbar:explain (M64); its word is now the catalogue's "Ask"
        askToolButton.putClientProperty("spotlight.name", "explain");          // §5.5: with no selection, disabled — "Select a record to ask about it"
        tb.add(askToolButton);
        tb.add(toolButton("Export CSV", ToolIcons.download(), "Export the filtered records to CSV", () -> exportRecords(false)));
        tb.addSeparator();
        followButton = new JToggleButton("Follow", ToolIcons.play());
        followButton.setToolTipText("Tail the file: poll for newly-appended records and auto-scroll (local, heap-loaded files)");
        followButton.setFocusable(false);
        followButton.setIconTextGap(6);
        followButton.setEnabled(false);
        followButton.addActionListener(e -> setFollowing(followButton.isSelected()));
        tb.add(followButton);
        return tb;
    }

    private static JButton toolButton(String text, Icon icon, String tip, Runnable action) {
        JButton b = UiText.button(text);
        b.setIcon(icon);
        b.setToolTipText(UiText.tooltip(tip));
        b.setFocusable(false);
        b.setIconTextGap(6);           // icon left of the label
        b.addActionListener(e -> action.run());
        return b;
    }

    /**
     * The ONE construction of the verb dispatcher, shared by the external bridge and the onboard assistant (OA-A17):
     * the same schema, scope and identity refusal, and record verbs refuse cleanly while no log is loaded instead of the
     * whole manifest being withheld. The server checks the header token, so the dispatcher itself is token-free.
     */
    telamin.fluxtion.audit.analyser.analyser.llm.ActionDispatcher actionDispatcher() {
        return new telamin.fluxtion.audit.analyser.analyser.llm.ActionDispatcher(
                false, null,
                () -> {
                    if (store == null) throw new IllegalStateException("no log loaded");
                    return store.index().snapshot();
                },
                row -> store == null ? null : store.rawText(row),
                row -> store == null ? null : store.record(row),   // parsed under the reader's grammar
                actionExecutor);
    }

    // ---- OA-1: the onboard assistant — the adapter performs, the panel reports and renders; assistantLoop decides ----

    private void installAssistant() {
        assistantAdapter = new telamin.fluxtion.audit.analyser.analyser.assistant.AssistantAdapter(assistantTranscript, new telamin.fluxtion.audit.analyser.analyser.assistant.AssistantAdapter.Environment() {
            @Override public telamin.fluxtion.audit.analyser.analyser.config.AppConfig config() { return config; }
            @Override public java.util.List<LogRecord> selection() { return selectedRecords; }
            @Override public String epFqn() { return sourceService.selectedFqn(); }
            @Override public telamin.fluxtion.audit.analyser.analyser.llm.LogFileInfo fileInfo() { return currentLogFileInfo(); }
            @Override public String vocabulary() { return vocabularyText(); }
            @Override public telamin.fluxtion.audit.analyser.analyser.source.SourceService sources() { return sourceService; }
            @Override public telamin.fluxtion.audit.analyser.analyser.llm.ActionDispatcher dispatcher() { return actionDispatcher(); }
            @Override public telamin.fluxtion.audit.analyser.analyser.session.AssistantState current() {
                return sessionSnapshot().assistant();
            }
            @Override public void post(Object fact) {
                SwingUtilities.invokeLater(() -> { if (session != null) session().post(fact); });
            }
            @Override public String showHost(boolean docked) { return showAssistantHost(docked); }
        }, (route, key) -> assistantClients.create(route, key));
        // M74 UX: under the Off profile no provider counts as configured, though a key may be stored
        assistantPanel.setProviderConfigured(() -> config != null && config.apiKey != null && !config.apiKey.isBlank()
                && !telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.off(config));
        // OA-2: the host preference is machine-tier; a popped-out assistant comes back popped out, once the window shows
        addWindowListener(new java.awt.event.WindowAdapter() {
            // the assistant's window is UNOWNED (so it does not float above the analyser), which also means nothing
            // disposes it with the analyser: found on CI, where a disposed analyser left its assistant window showing
            @Override public void windowClosed(java.awt.event.WindowEvent e) {
                bundleCopies.close();
                if (projectOutputsTimer != null) projectOutputsTimer.stop();
                if (assistantWindow != null) assistantWindow.dispose();
            }
            @Override public void windowOpened(java.awt.event.WindowEvent e) {
                if (config.assistantPoppedOut && session != null) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantHostRequested(
                            false, "restored from the last session"));
                }
            }
        });
        assistantPanel.setIntents(new AssistantPanel.Intents() {
            @Override public void send(String draft) {
                sendBound(draft, java.util.List.of());
            }
            @Override public void sendBound(String draft, java.util.List<Long> binding) {
                long entry = assistantTranscript.add(telamin.fluxtion.audit.analyser.analyser.assistant.AssistantTranscript.Kind.USER, draft);
                assistantSendRequest++;
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantSendRequested(
                        assistantSendRequest, entry, assistantRoute(), binding));
            }
            @Override public void cancel() { session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantCancelRequested("Cancel pressed")); }
            @Override public void newChat() { session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantNewChatRequested("")); }
            @Override public void copyPrompt(String draft) { copyAssistantPrompt(draft); }
            @Override public void host(boolean docked) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantHostRequested(docked, "assistant panel"));
            }
            @Override public void configureProvider() {
                // robot walkthrough #6 (2026-10-18): on the page that holds the provider, model and key — not the first tab
                ConfigPanel.show(MainFrame.this, config, MainFrame.this::onConfigChanged, MainFrame.this::readerSummaries,
                        ConfigPanel.PROVIDER_PAGE);
            }
            // M77-4 (OD-77.12): the client dialog is behind Set up AI ▸ More options…; this door opens Set up AI at 2b
            @Override public void connectCliAssistant() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupRequested(
                        telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Origin.CONNECT));
            }
            @Override public void showAnalyser() { toFront(); requestFocus(); }
            @Override public void askAboutEvidence() {
                var walk = sessionSnapshot().walkPlayback();
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantHandoffRequested("assistant panel"));
                revealAssistant();                      // the fresh thread, ready for the person's own question
                if (askMode() == telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.Mode.CLAUDE_CODE && walk.showing()) {
                    // §5.5 Journeys: the walk ends (through the session) and Start is ARMED with the journey's draft,
                    // the last part left for the person; a process already running gets the draft placed instead
                    int position = 1 + Math.max(0, config.walks.indexOf(
                            telamin.fluxtion.audit.analyser.analyser.config.WalkBin.find(config.walks, walk.walk())));
                    composeDraft(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.composeJourney(
                            walk.walk(), position, askContext().build()), "journey handoff");
                } else {
                    assistantPanel.focusComposer();
                }
            }
            @Override public void chooseMode(telamin.fluxtion.audit.analyser.analyser.session.AssistantMode mode) {
                rememberMode(mode);                     // OD-74.23: machine tier, never exported
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantModeChosen(mode,
                        "assistant tab"));
            }
            // M77-4: the Assistant ▾ quick switch and Set up AI… — the person's acts, reported; aiSetup decides
            @Override public void openSetUpAi() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupRequested(
                        telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Origin.MENU));
            }
            @Override public void applyProfile(long request,
                                               telamin.fluxtion.audit.analyser.analyser.session.AssistantProfile profile) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantProfileChosen(
                        request, profile, telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileOrigin.MENU));
            }
        });
        installLocalAgent();
        // M77-2: Settings ▸ Assistant ▸ Set up AI… is the person's act, reported like every other door
        // M77-3 (§9.2): Settings ▸ Assistant on save and the client dialog ask for external access through the one owner
        ExternalAccessDoor.install(this::requestExternalAccess);
        ConfigPanel.setUpAi = () -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                .AiSetupRequested(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Origin.SETTINGS));
    }

    // ---- M74: Claude Code as the local agent — the adapter performs, the panel reports and renders; localAgentSession
    // decides. Nothing here starts a process: Start and Send are facts, and the node decides. (Warm start was cut by the
    // owner, 2026-10-17: Start is always the explicit button.) ----------

    private void installLocalAgent() {
        java.util.concurrent.ThreadFactory daemon = r -> {
            Thread t = new Thread(r, "analyser-local-agent");
            t.setDaemon(true);
            return t;
        };
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newCachedThreadPool(daemon);
        java.util.concurrent.ScheduledExecutorService timers =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(daemon);
        var clock = new telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentAdapter.Clock() {
            @Override public long nowMillis() { return System.currentTimeMillis(); }
            @Override public void schedule(long delayMs, Runnable task) {
                if (delayMs <= 0) timers.execute(task);
                else timers.schedule(task, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        };
        var env = new telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentAdapter.Environment() {
            @Override public String model() { return config.claudeCodeModel; }
            @Override public Path workingDirectory() { return localAgentDirectory(); }
            @Override public String restUrl() { return restUrl; }
            @Override public String restToken() { return restToken; }
            @Override public java.util.Optional<java.util.List<String>> bridgeLauncher() { return localAgentBridgeLauncher(); }
            @Override public java.util.Map<String, String> environment() {
                return localAgentEnvironmentForTest != null ? localAgentEnvironmentForTest : System.getenv();
            }
            @Override public Path userHome() { return Path.of(System.getProperty("user.home")); }
            @Override public void post(Object fact) {
                SwingUtilities.invokeLater(() -> { if (session != null) session().post(fact); });
            }
            @Override public boolean scratchForProject() { return projectRootIsAnalyserOwned(); }
            @Override public java.util.List<String> fullTrustRecords() { return config.claudeCodeTrustedFullFolders; }
            @Override public Path scratchFolder() { return localAgentScratch; }
            @Override public telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ChartState charts() {
                return MainFrame.this::chartExistsNow;
            }
            @Override public Path sampleProjectRoot() { return sampleProjectRootNow(); }
            @Override public telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportState reports() {
                return hostedReportState;
            }
            @Override public telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.OutputScope outputs() {
                return onEdtOr(() -> {
                    var state = session().snapshot().projectOutputs();
                    return state.watching() ? new telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.OutputScope(
                            state.watch(), state.projectGeneration()) : null;
                }, null);
            }
            @Override public boolean activityCurrent(long generation, long ticket) {
                var s = session == null ? null : session.snapshot().localAgent();
                return s != null && s.generation() == generation
                        && (ticket == 0 ? s.starting() : s.openTicket() == ticket);
            }
        };
        localAgentAdapter = new telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentAdapter(
                new telamin.fluxtion.audit.analyser.analyser.assistant.localagent.ClaudeCodeProvider(),
                // read at each spawn, so a frame test can put a fake process in (ClaudeCodeTabFrameTest)
                (command, extra, removed, dir, out) -> localAgentLauncher.start(command, extra, removed, dir, out),
                localAgentStore, hostedCredentials, env, workers, clock);
        localAgentAdapter.installShutdownHook();
        assistantPanel.setLocalAgentPanel(localAgentPanel);
        localAgentPanel.setTranscriptLinks(transcriptChips(), transcriptNavigator());
        // M74 P2 (§5.5): the topology, chart and time-slider questions, from the one registry
        AskMenus asks = askMenus();
        sourcePanel.setCodeExplainActions(this::copyCodeExplanation, this::askCodeExplanation);
        topologyPanel.setCodeExplainActions(this::copyCodeExplanation, this::askCodeExplanation);
        topologyPanel.setAskMenus(asks);
        graphTabs.setAskMenus(asks);
        timeSlider.setAskMenus(asks);
        localAgentPanel.setIntents(new LocalAgentPanel.Intents() {
            @Override public void start() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentStartRequested(
                        ++localAgentRequest, localAgentConsent()));
            }
            @Override public void stop() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentStopRequested("Stop pressed"));
            }
            @Override public void send(String draft, java.util.List<Long> binding) {
                var slash = localAgentAdapter.classify(draft);
                // a passed command is sent as the CLI runs it (no leading blank); everything else as typed
                long entry = localAgentStore.add(
                        telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentTranscript.Kind.USER,
                        slash.line(draft));
                localAgentSendRequest = ++localAgentRequest;
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentSendRequested(
                        localAgentSendRequest, entry, slash.slash(), slash.command(), localAgentConsent(), binding));
            }
            @Override public void newChat() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentNewChatRequested("New chat"));
            }
            @Override public void keepWaiting(long generation, long ticket) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentActivityAcknowledged(
                        generation, ticket));
            }
            @Override public void closeExternalAccess(long generation) {
                // review B2: the person's choice, reported; actionListener decides
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExternalAccessChosen(
                        generation, true));
            }
            @Override public void openSettings() {
                ConfigPanel.show(MainFrame.this, config, MainFrame.this::onConfigChanged, MainFrame.this::readerSummaries);
            }
            // M74 P2b (§5.6): the banner and the set-up button are the person's acts, reported as facts
            @Override public void reviewProposal(String proposalId) { MainFrame.this.reviewProposal(proposalId); }
            @Override public void dismissProposal(String proposalId) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalDismissed(proposalId));
            }
            @Override public void setUpProject() { pressStartPrompt("S2", ""); }
            // owner, 2026-10-18: the person's answer to the restart offer, and the chip, reported; the node decides
            @Override public void answerRestart(long offer, boolean restart) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentRestartAnswered(
                        ++localAgentRequest, offer, restart, localAgentConsent()));
            }
            @Override public void askAgain(java.util.List<Long> bindings) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentAskAgainRequested(
                        ++localAgentRequest, bindings));
            }
            @Override public void reopenRestartOffer() {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                        .LocalAgentRestartOfferRequested("restart chip"));
            }
            // owner decision 2026-10-18: the person's answer to the Build-mode offer, reported; aiSetup decides
            @Override public void answerBuildMode(long offer, boolean switchMode) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupBuildModeAnswered(
                        offer, switchMode));
            }
        });
    }

    /**
     * OfferLocalAgentRestartEffect (owner, 2026-10-18): localAgentSession offered a restart for a settings change. The
     * offer itself is rendered from the snapshot; this only brings the assistant forward and says the node's words on the
     * status line. Nothing is stopped or started here.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result offerLocalAgentRestart(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferLocalAgentRestartEffect e) {
        SwingUtilities.invokeLater(this::revealAssistant);
        status.setText(e.status());
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentEffectStarted(e.opId(),
                e.generation(), "offerRestart");
    }

    /** r6 §4.2: the hosted bridge is this running jar; JBang only when the running jar cannot be launched. */
    private java.util.Optional<java.util.List<String>> localAgentBridgeLauncher() {
        var launch = telamin.fluxtion.audit.analyser.analyser.mcp.McpLaunchCommand.runningJar()
                .or(() -> telamin.fluxtion.audit.analyser.analyser.mcp.McpLaunchCommand.installedJbang(
                        Path.of(System.getProperty("user.home"))));
        return launch.map(telamin.fluxtion.audit.analyser.analyser.mcp.McpLaunchCommand::launcher);
    }

    /**
     * §4.3: the session's working directory — the confirmed project root, or, with no project, the analyser's own
     * private empty scratch directory (never the home directory, which holds credentials and the endpoint files).
     */
    private Path localAgentDirectory() {
        // M74 P2b (§5.6 step 1): the set-up folder the person chose, held by localAgentSession for this run — rendered
        // from its state, never decided here
        String setup = session == null ? null : factRefs.get(sessionSnapshot().localAgent().extra().setupDirRef());
        if (setup != null) return Path.of(setup);
        // OD-74.22: the sample project and a bundle's working copy are the analyser's own folders, never one Claude Code
        // is started in — the session works in the scratch folder instead and reads the evidence through the verbs
        return telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentFolders.workingDirectory(
                projectRoot(), Path.of(System.getProperty("user.home")),
                telamin.fluxtion.audit.analyser.bundle.EvidenceBundle::isWorkingCopy, this::localAgentScratchDirectory);
    }

    /**
     * Owner 2026-10-18: the active project's reports, observed for a hosted {@code report} call's judgement — read on the
     * EDT (the project and its reports are EDT state; the session's record comes from the snapshot). From another thread
     * each read waits at most 2 s and, unanswered, is the fail-closed answer: no project, a name taken, nothing the
     * session's, nowhere to write.
     */
    private final telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportState hostedReportState =
            new telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportState() {
                @Override public telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportObservation observe(
                        long generation, String name, String path) {
                    return onEdtOr(() -> {
                        var driver = session();
                        var r = reportByName(name);
                        String revision = telamin.fluxtion.audit.analyser.analyser.config.ConfigStore.reportRevision(r);
                        return new telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportObservation(
                                projectRoot(), driver.processor().activeProject.generation(), r != null, revision,
                                driver.snapshot().permission().sessionWrote(generation, reportOwnerKey(name), revision),
                                path == null ? null : resolveOutput(path));
                    }, null);
                }
                @Override public Path projectRoot() { return onEdtOr(MainFrame.this::projectRoot, null); }

                @Override public boolean holds(String name) { return onEdtOr(() -> reportByName(name) != null, true); }

                @Override public String revision(String name) {
                    return onEdtOr(() -> {
                        var r = reportByName(name);
                        return telamin.fluxtion.audit.analyser.analyser.config.ConfigStore.reportRevision(r);
                    }, null);
                }

                @Override public boolean sessionWrote(long generation, String name, String revision) {
                    return onEdtOr(() -> sessionSnapshot().permission().sessionWrote(generation, reportOwnerKey(name), revision), false);
                }

                @Override public Path resolveOutput(String path) {
                    return onEdtOr(() -> {
                        var out = telamin.fluxtion.audit.analyser.analyser.config.ExchangeDir.resolveWrite(config, path, null);
                        return out.ok() ? out.path() : null;
                    }, null);
                }
            };

    /** {@code read} on the EDT; from another thread at most 2 s, else {@code otherwise}. */
    private <T> T onEdtOr(java.util.concurrent.Callable<T> read, T otherwise) {
        try {
            if (SwingUtilities.isEventDispatchThread()) return read.call();
            var task = new java.util.concurrent.FutureTask<>(read);
            SwingUtilities.invokeLater(task);
            return task.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            return otherwise;
        }
    }

    /**
     * Owner hands-on test (2026-10-18): the active project's root when it is the analyser's own sample, read on the EDT
     * (the project is EDT state); from another thread it waits at most 2 s and, unanswered, is null — asked, fail-closed.
     */
    Path sampleProjectRootNow() {
        java.util.concurrent.Callable<Path> read = () ->
                telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentFolders.sampleRoot(projectRoot(),
                        Path.of(System.getProperty("user.home")));
        try {
            if (SwingUtilities.isEventDispatchThread()) return read.call();
            var task = new java.util.concurrent.FutureTask<>(read);
            SwingUtilities.invokeLater(task);
            return task.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            return null;
        }
    }

    /** OD-74.22: the active project's root is one the analyser owns (the sample, a bundle's working copy). */
    private boolean projectRootIsAnalyserOwned() {
        return telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentFolders.analyserOwned(projectRoot(),
                Path.of(System.getProperty("user.home")), telamin.fluxtion.audit.analyser.bundle.EvidenceBundle::isWorkingCopy);
    }

    /** The private, empty scratch folder, made once per run (never the home directory). */
    private Path localAgentScratchDirectory() {
        if (localAgentScratch == null) {
            try {
                localAgentScratch = java.nio.file.Files.createTempDirectory("analyser-claude-",
                        java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            } catch (UnsupportedOperationException | java.io.IOException e) {
                try {
                    localAgentScratch = java.nio.file.Files.createTempDirectory("analyser-claude-");
                } catch (java.io.IOException ex) {
                    return null;
                }
            }
        }
        return localAgentScratch;
    }

    private static String realPathOf(Path p) {
        return telamin.fluxtion.audit.analyser.analyser.assistant.localagent.ClaudeCodeProvider.realPath(p);
    }

    /**
     * What this machine says about starting Claude Code now — observed here, decided by localAgentSession. P1b: the full
     * switch and its mode (already normalised by ConfigStore), and whether the folder's FULL trust record matches the
     * digest of its settings and .mcp.json now (OD-74.12) — an observation; the node decides what it means.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentConsent localAgentConsent() {
        return telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentConsents.of(localAgentDirectory(),
                localAgentScratch, Path.of(System.getProperty("user.home")),
                new telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentConsents.Settings(
                        config.claudeCodeAllowed, config.claudeCodeFull, config.claudeCodeFullMode,
                        config.claudeCodeTrustedFolders, config.claudeCodeTrustedFullFolders, config.claudeCodeBudgetUsd,
                        config.claudeCodeModel),
                telamin.fluxtion.audit.analyser.bundle.EvidenceBundle::isWorkingCopy);
    }


    /**
     * OD-74.5: ask, outside the dispatch, and report the answer as a fact (review M8). The node already refused a folder
     * that may not be used; it decides what the answer means and asks for the trust record and the start as effects.
     * Nothing here checks a folder or starts anything.
     */
    /**
     * OD-74.5: ask, outside the dispatch, and report the answer as a fact (review M8). The node already refused a folder
     * that may not be used; it decides what the answer means and asks for the trust record and the start as effects.
     * Nothing here checks a folder or starts anything.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result confirmLocalAgentFolderNow(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmLocalAgentFolderEffect e) {
        Path dir = localAgentDirectory();
        if (e.full() && dir != null) {
            // OD-74.12, review H6: read the files Start would load (bounded, names only) NOW, name them, and bind the
            // trust to exactly the content that was shown — the answer says whether it still matches when given
            var scan = telamin.fluxtion.audit.analyser.analyser.assistant.localagent.FullFolderTrust.scan(dir);
            SwingUtilities.invokeLater(() -> {
                boolean yes = LocalAgentFolderDialog.confirmFull(this, dir, scan,
                        java.util.List.copyOf(config.claudeCodeTrustedFullFolders), realPathOf(dir));
                if (session == null) return;
                boolean unchanged = scan.digest().equals(
                        telamin.fluxtion.audit.analyser.analyser.assistant.localagent.FullFolderTrust.scan(dir).digest());
                if (yes) localAgentFolderAsked.put(e.request(), new FolderAsked(realPathOf(dir), scan.digest()));
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentFolderAnswered(
                        e.request(), yes, unchanged, localAgentConsent()));
            });
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentEffectStarted(e.opId(), 0,
                    "confirmFolder:full");
        }
        SwingUtilities.invokeLater(() -> {
            // review M74 usability #7/F2/F3: the shared rule (Don't trust is the default, at the right), verb labels, and
            // the analyser's own scratch folder said in words before its path
            boolean yes = dir != null && LocalAgentFolderDialog.confirmSafe(this, dir, dir.equals(localAgentScratch));
            if (session == null) return;
            if (yes) localAgentFolderAsked.put(e.request(), new FolderAsked(realPathOf(dir), null));
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentFolderAnswered(
                    e.request(), yes, true, localAgentConsent()));
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentEffectStarted(e.opId(), 0,
                "confirmFolder");
    }

    /** Review M8: the node accepted a yes — record the folder that dialog named, on this machine. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result trustLocalAgentFolder(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.TrustLocalAgentFolderEffect e) {
        FolderAsked asked = localAgentFolderAsked.remove(e.request());
        if (asked != null && asked.fullDigest() != null) {
            // the full posture's trust is bound to the content the dialog showed (OD-74.12)
            java.util.List<String> records = telamin.fluxtion.audit.analyser.analyser.assistant.localagent.FullFolderTrust
                    .recorded(config.claudeCodeTrustedFullFolders, asked.real(), asked.fullDigest());
            config.claudeCodeTrustedFullFolders.clear();
            config.claudeCodeTrustedFullFolders.addAll(records);
            saveConfigQuietly();
        } else if (asked != null && !config.claudeCodeTrustedFolders.contains(asked.real())) {
            config.claudeCodeTrustedFolders.add(asked.real());
            saveConfigQuietly();
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentEffectStarted(e.opId(), 0,
                asked == null ? "trustFolder:unknown" : asked.fullDigest() != null ? "trustFolder:full" : "trustFolder");
    }

    /**
     * Review H4: a listener for the hosted bridge — the REST server when the person turned it on, else a HOSTED-ONLY one
     * that writes no well-known file and refuses external clients. Reports whether it listens; decides nothing.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result serveHostedBridge(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ServeHostedBridgeEffect e) {
        // review B5: actionListener decided up, and whether external; this only makes the listener match
        matchActionListener(true, e.external());
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentBridgeServed(e.opId(),
                e.generation(), actionServer != null, actionServer != null && !actionServer.externalAllowed(),
                actionServer == null ? null : actionServer.url());
    }

    /** Review H4/B5: no process needs the bridge — the listener matches actionListener's decision (up or not, external). */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result releaseHostedBridge(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ReleaseHostedBridgeEffect e) {
        String failure = matchActionListener(e.keepListening(), e.external());
        if (actionServer != null) actionServer.setClosedForSession(e.closedForSession());   // final review #6: the node's
        return configured(e.opId(), failure);
    }

    /** ConfigureActionListenerEffect (review B5): the REST switch or the person's B2 choice, as actionListener decided. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result configureActionListener(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfigureActionListenerEffect e) {
        String failure = matchActionListener(e.listen(), e.external());
        if (actionServer != null) actionServer.setClosedForSession(e.closedForSession());   // review #11: the words only
        return configured(e.opId(), failure);
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result configured(long opId, String failure) {
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ActionListenerConfigured(opId,
                actionServer != null, actionServer != null && actionServer.externalAllowed(),
                actionServer == null ? null : actionServer.url(),
                failure == null ? null : telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(failure));
    }

    /**
     * Review B5: make the listener match {@code listen} / {@code external} — start, stop, or open/close it to external
     * clients. Decides nothing (actionListener did); null when it matches, else why it could not start.
     */
    private String matchActionListener(boolean listen, boolean external) {
        if (!listen) {
            if (actionServer != null) stopActionServer();
            return null;
        }
        if (actionServer == null) return startActionServer(external);
        if (actionServer.externalAllowed() != external) actionServer.setExternalAllowed(external);
        return null;
    }

    /** The route a Send is made by, captured now: provider, model, whether a key exists (never the key), the budgets. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantRoute assistantRoute() {
        // M74 UX: under the Off profile the route has no key, so assistantLoop refuses a Send by name
        boolean hasKey = config.apiKey != null && !config.apiKey.isBlank()
                && !telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.off(config);
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantRoute(config.llmProvider, config.llmModel, config.llmBaseUrl, hasKey,
                config.assistantActionsInProcess, config.maxActionRounds, config.maxActionsPerReply, config.maxActionsPerTurn);
    }

    /**
     * Copy prompt (§4.1): an explicitly LOCAL clipboard action. It is not a conversation turn and nothing is sent; the
     * prompt is shown in a dialog saying so, never in the conversation, so it cannot be mistaken for a reply.
     *
     * <p>SF-1: the dialog names every part it copied, and the REST token — a live credential for this analyser — is
     * copied only when the person ticks the box, off every time the dialog opens. What is copied is composed by
     * {@link telamin.fluxtion.audit.analyser.analyser.llm.PromptBuilder#copyPrompt} and rendered by
     * {@link CopyPromptDialog}. The box is a choice about this one copy, not session state: nothing remembers it.
     */
    private void copyAssistantPrompt(String draft) {
        JPanel body = CopyPromptDialog.body(
                withToken -> telamin.fluxtion.audit.analyser.analyser.llm.PromptBuilder.copyPrompt(selectedRecords,
                        sourceService.selectedFqn(), sourceService, currentLogFileInfo(), vocabularyText(), draft,
                        // the endpoint is offered only when external clients are served (review H4)
                        restUrl != null && actionServer != null && actionServer.externalAllowed() ? restUrl : null,
                        restToken, config.maxActionsPerReply, withToken),
                text -> java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                        new java.awt.datatransfer.StringSelection(text), null));
        JOptionPane.showMessageDialog(SwingUtilities.getWindowAncestor(assistantPanel), body,
                "Copied to your clipboard — NOT sent anywhere", JOptionPane.INFORMATION_MESSAGE);
    }

    /** Bring the assistant's active host forward: its tab when docked, its window otherwise (OA-2). */
    private void revealAssistant() {
        if (sideTabs != null && assistantDock.isAncestorOf(assistantPanel)) sideTabs.setSelectedComponent(assistantDock);
        java.awt.Window w = SwingUtilities.getWindowAncestor(assistantPanel);
        if (w != null && w != this) w.toFront();
    }

    // ---- OA-2: one assistant, two hosts. The SAME AssistantPanel is reparented, so there is one composer, one draft,
    // one conversation and one active request; the side tab holds a placeholder while it is in its own window. -------

    /** The assistant's own window: unowned, so it is not always above the analyser; resizable, never modal. */
    private JFrame assistantWindow;
    private JPanel assistantPlaceholder;

    /** Performs the host effect: move the one panel, preserving its draft, selection and scroll. */
    private String showAssistantHost(boolean docked) {
        java.awt.Point scroll = assistantPanel.scrollPosition();
        if (docked) {
            if (assistantWindow != null) {
                rememberAssistantBounds();
                assistantWindow.getContentPane().remove(assistantPanel);
                assistantWindow.setVisible(false);
                assistantWindow.dispose();
            }
            if (assistantPlaceholder != null) assistantDock.remove(assistantPlaceholder);
            assistantDock.add(assistantPanel, BorderLayout.CENTER);
        } else {
            if (assistantWindow == null) assistantWindow = buildAssistantWindow();
            assistantDock.remove(assistantPanel);
            if (assistantPlaceholder == null) assistantPlaceholder = buildAssistantPlaceholder();
            assistantDock.add(assistantPlaceholder, BorderLayout.CENTER);
            assistantWindow.getContentPane().add(assistantPanel, BorderLayout.CENTER);
            assistantWindow.setBounds(assistantWindowBounds());
            assistantWindow.setVisible(true);
        }
        config.assistantPoppedOut = !docked;
        saveConfigQuietly();
        assistantDock.revalidate();
        assistantDock.repaint();
        assistantPanel.revalidate();
        assistantPanel.restoreScrollPosition(scroll);
        return null;
    }

    private JFrame buildAssistantWindow() {
        JFrame w = new JFrame(AssistantPanel.WINDOW_TITLE);
        w.setIconImages(getIconImages());
        w.getContentPane().setLayout(new BorderLayout());
        w.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        w.getRootPane().getAccessibleContext().setAccessibleName("Analyser assistant window");
        w.addWindowListener(new java.awt.event.WindowAdapter() {
            // Closing the window DOCKS the assistant: it never resets the chat, cancels a request or exits (§3)
            @Override public void windowClosing(java.awt.event.WindowEvent e) {
                if (session != null) session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantHostRequested(true, "the assistant window was closed"));
            }
        });
        w.addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override public void componentMoved(java.awt.event.ComponentEvent e) { rememberAssistantBounds(); }
            @Override public void componentResized(java.awt.event.ComponentEvent e) { rememberAssistantBounds(); }
        });
        return w;
    }

    private JPanel buildAssistantPlaceholder() {
        JPanel p = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 8));
        p.getAccessibleContext().setAccessibleName("The assistant is in a separate window");
        p.add(new JLabel("The assistant is in a separate window."));
        JButton show = new JButton("Show");
        show.addActionListener(e -> { if (assistantWindow != null) assistantWindow.toFront(); });
        JButton dock = new JButton("Dock");
        dock.addActionListener(e -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantHostRequested(true, "placeholder")));
        p.add(show);
        p.add(dock);
        return p;
    }

    private void rememberAssistantBounds() {
        if (assistantWindow == null || !assistantWindow.isShowing()) return;
        java.awt.Rectangle b = assistantWindow.getBounds();
        config.assistantX = b.x;
        config.assistantY = b.y;
        config.assistantW = b.width;
        config.assistantH = b.height;
    }

    /** Where the window goes: its remembered place when that is still on a screen, else beside the analyser. */
    java.awt.Rectangle assistantWindowBounds() {
        java.awt.Rectangle remembered = new java.awt.Rectangle(config.assistantX, config.assistantY,
                Math.max(360, config.assistantW), Math.max(320, config.assistantH));
        java.util.List<java.awt.Rectangle> screens = usableScreens();
        return placeWithin(remembered, screens, getBounds());
    }

    /** Each screen's usable area (its bounds less the menu bar, dock or task bar). */
    private static java.util.List<java.awt.Rectangle> usableScreens() {
        java.util.List<java.awt.Rectangle> out = new java.util.ArrayList<>();
        java.awt.Toolkit tk = java.awt.Toolkit.getDefaultToolkit();
        for (java.awt.GraphicsDevice d : java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
            java.awt.GraphicsConfiguration gc = d.getDefaultConfiguration();
            java.awt.Rectangle b = gc.getBounds();
            java.awt.Insets in = tk.getScreenInsets(gc);
            out.add(new java.awt.Rectangle(b.x + in.left, b.y + in.top, b.width - in.left - in.right, b.height - in.top - in.bottom));
        }
        return out;
    }

    /**
     * Pure placement (tested headless): keep {@code wanted} when its title bar is on a usable screen, shrunk to fit it;
     * otherwise put it beside {@code owner} on the owner's screen. A removed monitor never strands the window.
     */
    static java.awt.Rectangle placeWithin(java.awt.Rectangle wanted, java.util.List<java.awt.Rectangle> screens,
                                          java.awt.Rectangle owner) {
        if (screens.isEmpty()) return wanted;
        if (wanted.x >= -10000 && wanted.y >= -10000 && (wanted.x != -1 || wanted.y != -1)) {
            java.awt.Rectangle titleBar = new java.awt.Rectangle(wanted.x, wanted.y, wanted.width, 32);
            for (java.awt.Rectangle s : screens) {
                java.awt.Rectangle seen = s.intersection(titleBar);
                if (!seen.isEmpty() && seen.width >= 120) {
                    int w = Math.min(wanted.width, s.width), h = Math.min(wanted.height, s.height);
                    int x = Math.max(s.x, Math.min(wanted.x, s.x + s.width - w));
                    int y = Math.max(s.y, Math.min(wanted.y, s.y + s.height - h));
                    return new java.awt.Rectangle(x, y, w, h);
                }
            }
        }
        java.awt.Rectangle home = screens.get(0);
        for (java.awt.Rectangle s : screens) if (s.contains(owner.getLocation())) home = s;
        int w = Math.min(Math.max(360, wanted.width), home.width), h = Math.min(Math.max(320, wanted.height), home.height);
        int x = Math.min(owner.x + owner.width, home.x + home.width - w);
        int y = Math.max(home.y, Math.min(owner.y, home.y + home.height - h));
        return new java.awt.Rectangle(Math.max(home.x, x), y, w, h);
    }

    /** OA-2: the frame's overlay lets presses inside the DOCKED assistant through — so scrolling or copying there keeps a walk. */
    private java.awt.Rectangle assistantPassThrough() {
        // robot re-walk #1: the way back to the answer is pressed through a standing spotlight, never eaten by it
        if (answerAway.isShowing()) {
            return SwingUtilities.convertRectangle(answerAway.getParent(), answerAway.getBounds(), spotlight);
        }
        if (!assistantDock.isShowing() || !assistantDock.isAncestorOf(assistantPanel)) return null;
        return SwingUtilities.convertRectangle(assistantDock.getParent(), assistantDock.getBounds(), spotlight);
    }

    /** Render the assistant from the snapshot: a surface, deciding nothing. */
    private void renderAssistant(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        var state = next.assistant();
        if (state.answer().accepted() && state.answer().request() == assistantSendRequest
                && assistantDraftCleared != assistantSendRequest) {
            assistantDraftCleared = assistantSendRequest;
            assistantPanel.draftAccepted();
        }
        boolean hasKey = config != null && config.apiKey != null && !config.apiKey.isBlank();
        assistantPanel.setRoute(!hasKey ? "no provider configured"
                : "via " + config.llmProvider + (config.llmModel == null || config.llmModel.isBlank() ? "" : " · " + config.llmModel)
                        + " — your question and its context are sent there");
        AssistantPanel.Demo demo = demoProjection(next.walkPlayback());
        // M74: the mode and the local agent, as the session decided them; a walk with a conversation shows in every mode.
        // M74 UX: the mode first — it says which assistant draws the one panel's transcript and composer
        var agent = next.localAgent();
        assistantPanel.renderMode(agent.mode(), demo != null);
        assistantPanel.renderSetup(next.aiSetup());        // M77-2: before the chips are drawn
        assistantPanel.renderProfiles(next.profiles());
        assistantPanel.renderOpenLog(next.logOpen(), next.logGeneration(), next.logOpenedAt());   // final review #12
        assistantPanel.render(state, demo);
        if (agent.answer().accepted() && agent.answer().request() == localAgentSendRequest
                && localAgentDraftCleared != localAgentSendRequest) {
            localAgentDraftCleared = localAgentSendRequest;
            localAgentPanel.draftAccepted();
        }
        localAgentPanel.renderListener(next.listener());   // review B2/B5: before render, which redraws the limits line
        localAgentPanel.render(agent);
        localAgentPanel.renderProposal(next.proposal());
        renderProposalCue(next.proposal());
        localAgentPanel.renderBuildModeOffer(next.profiles());
        localAgentPanel.renderPermission(next.permission());
        LocalAgentPermissionDialog open = permissionDialogs.get(next.permission().pendingRef());
        if (open != null) open.setWaiting(next.permission().queued());     // review #10c: rendered, never decided
        renderFullPostureMarkers(agent);
        renderStartPrompt(next);
        renderAiSetup(next);
        renderAnswerAway(state);
    }

    // ---- robot re-walk #1 (2026-10-18): a spotlight never hides the answer the person was reading -------------------

    /** The canvas's way back to the docked assistant, shown while a spotlight has the canvas on another tab. */
    private final JPanel answerAway = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 2));
    private final FitLine answerAwayLine = new FitLine(" ");
    private final FitButton answerAwayBack = UiText.plain(new FitButton());
    static final String BACK_TO_ANSWER = "↩ Back to the answer";

    static String answerAwayWords(String tab) {
        return "Spotlight on " + tab + " — the answer is in Analyser assistant";
    }

    private void buildAnswerAway() {
        answerAway.setVisible(false);
        answerAway.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, UiTheme.controlBorder()),
                BorderFactory.createEmptyBorder(4, 6, 4, 6)));
        answerAway.getAccessibleContext().setAccessibleName("Where the answer is");
        answerAwayLine.setForeground(UiTheme.noteForeground());
        answerAwayBack.setWords(BACK_TO_ANSWER, "↩ Answer");
        answerAwayBack.getAccessibleContext().setAccessibleName("Back to the answer, in the Analyser assistant tab");
        answerAwayBack.addActionListener(e -> {
            // presentation: show the tab; the change listener reports it, and assistantLoop takes the way back down
            if (sideTabs != null) sideTabs.setSelectedComponent(assistantDock);
            // M78 D1 (robot walk): back at the answer's FIRST line, not its end
            localAgentPanel.showLatestAnswer();
        });
        answerAway.add(answerAwayLine);
        answerAway.add(answerAwayBack);
    }

    /**
     * Owner hands-on 2026-10-18b ("I can't see a prompt in the analyser"): the proposal banner lives only in the assistant
     * panel, which can be a side tab behind Topology or Reports, or a separate window behind this one. This strip says,
     * above the start page and the workspace, that a proposal is the person's to answer; its Review… shows the assistant
     * and opens the same review as the banner's. Rendered from {@code onboardingProposal}'s state; it decides nothing.
     */
    private final JPanel proposalCue = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 2));
    private final WrapLine proposalCueLine = new WrapLine(" ");
    private final JButton proposalCueReview = UiText.button(PROPOSAL_CUE_REVIEW);
    static final String PROPOSAL_CUE_REVIEW = "Review…";
    /** The id the strip was last rendered for (null: none waiting). */
    private String proposalCueId;

    private void buildProposalCue() {
        proposalCue.setVisible(false);
        proposalCue.setOpaque(true);
        proposalCue.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, UiTheme.controlBorder()),
                BorderFactory.createEmptyBorder(4, 8, 4, 8)));
        proposalCue.getAccessibleContext().setAccessibleName("Claude Code's proposal is waiting for you");
        proposalCueReview.getAccessibleContext().setAccessibleName("Review Claude Code's proposal");
        proposalCueReview.addActionListener(e -> {
            String id = proposalCueId;
            if (id == null) return;
            // presentation: bring the assistant into sight (the banner is there too), then the person's review
            if (assistantWindow != null && assistantWindow.isShowing()) assistantWindow.toFront();
            else if (sideTabs != null && assistantDock.isAncestorOf(assistantPanel)) sideTabs.setSelectedComponent(assistantDock);
            reviewProposal(id);
        });
        proposalCue.add(proposalCueLine);
        proposalCue.add(proposalCueReview);
    }

    /** The strip as the node decided it: shown exactly while the proposal is the person's to answer. */
    private void renderProposalCue(telamin.fluxtion.audit.analyser.analyser.session.ProposalState p) {
        boolean show = p != null && p.awaitingPerson();
        proposalCueId = show ? p.id() : null;
        if (show) proposalCueLine.setText(LocalAgentPanel.cueText(p));
        proposalCue.setBackground(UiTheme.accentWash(0.14f));
        if (show != proposalCue.isVisible()) {
            proposalCue.setVisible(show);
            proposalCue.revalidate();
            proposalCue.repaint();
        }
    }

    /** For the tests: the strip and its Review…. */
    JPanel proposalCueBar() {
        return proposalCue;
    }

    JButton proposalCueButton() {
        return proposalCueReview;
    }

    /** Rendered from {@code AssistantState.away()}, which assistantLoop decides; nothing is decided here. */
    private void renderAnswerAway(telamin.fluxtion.audit.analyser.analyser.session.AssistantState state) {
        boolean show = state.answerBehindTab();
        if (show) answerAwayLine.setText(answerAwayWords(state.away()));
        if (show != answerAway.isVisible()) {
            answerAway.setVisible(show);
            answerAway.revalidate();
            answerAway.repaint();
        }
    }

    /** For the tests: the way back, and its button. */
    JPanel answerAwayBar() {
        return answerAway;
    }

    JButton answerAwayButton() {
        return answerAwayBack;
    }

    /**
     * A spotlight's reveal took the canvas from the docked assistant's tab (it was showing, and now another is): report
     * it as the observation it is. {@code before} is the tab the canvas showed before the reveal.
     */
    private void reportCanvasLeftAssistant(java.awt.Component before) {
        if (session == null || sideTabs == null || before != assistantDock || !assistantDock.isAncestorOf(assistantPanel)) return;
        int at = sideTabs.getSelectedIndex();
        if (at < 0 || sideTabs.getComponentAt(at) == assistantDock) return;
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CanvasLeftAssistant(
                sideTabs.getTitleAt(at)));
    }

    /** The tab the canvas showed before the Java source spotlight's own reveal (its apply runs later, off the capture). */
    private java.awt.Component javaSpotlightTabBefore;

    /**
     * Owner, 2026-10-18: when a walk's dialogue was recorded — its saved {@code createdAt} (else {@code updatedAt}), an
     * ISO instant in the frozen definition; 0 when neither reads as one. Read from the definition, never a clock.
     */
    static long recordedAt(telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec walk) {
        for (String at : new String[]{walk.createdAt(), walk.updatedAt()}) {
            if (at == null || at.isBlank()) continue;
            try {
                return java.time.Instant.parse(at.trim()).toEpochMilli();
            } catch (java.time.format.DateTimeParseException ignored) {
                // not an instant: try the next
            }
        }
        return 0;
    }

    /**
     * OA-4 (§6): while a walk with dialogue shows, the assistant host shows its conversation — a PROJECTION of walkPlayback's
     * frozen definition and step, deciding nothing. Two things side by side: the saved narrative, attributed and labelled,
     * up to the last step that was actually shown; and what this analyser actually showed for the requested step.
     * Nothing here runs: no text is interpreted, no provider is called, nothing is written.
     */
    static AssistantPanel.Demo demoProjection(telamin.fluxtion.audit.analyser.analyser.session.WalkPlaybackState w) {
        if (!w.showing() || w.definition() == null || w.definition().conversation() == null) return null;
        var walk = w.definition();
        var c = walk.conversation();
        String title = walk.displayTitle() + " · step " + (w.step() + 1) + " of " + w.count()
                + (c.author().isBlank() ? "" : " · " + c.author() + " (declared)");
        java.util.List<String> lines = new java.util.ArrayList<>();
        if (!c.supported()) {
            lines.add("This walk's dialogue is version " + c.version() + ", newer than this analyser reads. The evidence "
                    + "plays; the dialogue cannot be shown here. Upgrade the analyser to see it.");
            return new AssistantPanel.Demo("Dialogue unavailable (newer version)", title, "Evidence only", lines);
        }
        boolean refused = "NOT_SHOWN".equals(w.phase());
        boolean preparing = "PREPARING".equals(w.phase());
        // the narrative reveals up to what was actually shown: a refused or preparing step never shows its own answer
        int upTo = refused || preparing ? w.accepted() : w.step();
        String speaker = switch (c.kind()) {
            case telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec.RECORDED -> "recorded";
            case telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec.EDITED_RECORDING -> "recorded, edited";
            default -> "scripted";
        };
        for (var t : telamin.fluxtion.audit.analyser.analyser.walk.WalkConversation.prefix(walk, upTo)) {
            lines.add(("user".equals(t.role()) ? "Question (" + speaker + ")" : "Answer (" + speaker + " — not a live model)")
                    + ":\n" + t.text() + "\n");
        }
        lines.add("── What the analyser shows for step " + (w.step() + 1) + " ──");
        if (preparing) {
            lines.add("Preparing evidence…");
        } else if (refused) {
            lines.add("NOT SHOWN: " + (w.reason().isBlank() ? "the step's view was refused" : w.reason())
                    + ". The conversation stays at the last step that was shown; this step's words are not shown as if "
                    + "its evidence were.");
        } else {
            lines.add(("SHOWN".equals(w.phase()) ? "Shown" : "Partly shown") + (w.reason().isBlank() ? "" : " — " + w.reason()));
            for (var t : w.targets()) {
                lines.add("  " + t.n() + ". " + t.target() + " — " + (t.available() ? t.state().toLowerCase(java.util.Locale.ROOT)
                        : "not available: " + t.reason()));
            }
        }
        String status = preparing ? "Preparing evidence…" : refused ? "Not shown" : "SHOWN".equals(w.phase()) ? "Shown" : "Partly shown";
        return new AssistantPanel.Demo(c.label(), title, status, lines, recordedAt(walk));
    }


    /**
     * Review B5 (2026-10-17): the REST switch is REPORTED; actionListener decides whether a listener is up and whether it
     * serves external clients (it used to be decided here, from a frame field, with the status line composed here too).
     */
    private void reportRestSwitch() {
        if (session != null) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RestSwitchObserved(
                    config.assistantActionsRest));
        }
    }

    /**
     * @param external serve external clients and publish the well-known file (the REST switch), else hosted-only
     * @return null when it started, else why not (actionListener says it)
     */
    private String startActionServer(boolean external) {
        try {
            // the server checks the header token, so the dispatcher itself is token-free; a null store
            // yields a clean "no log loaded" error rather than an NPE
            telamin.fluxtion.audit.analyser.analyser.llm.ActionDispatcher d = actionDispatcher();
            // publish the live url+token to the well-known file so an MCP client (M13) can find this
            // run's ephemeral port/token from a static config; removed again on stop/exit. Hosted-only (H4)
            // publishes nothing and serves only the hosted credential.
            var wellKnown = telamin.fluxtion.audit.analyser.analyser.net.RestEndpointFile.wellKnown();
            actionServer = external
                    ? new telamin.fluxtion.audit.analyser.analyser.net.ActionServer(d, actionToken, config.maxActionsPerReply,
                            10.0, wellKnown)
                    : telamin.fluxtion.audit.analyser.analyser.net.ActionServer.hostedOnly(d, actionToken,
                            config.maxActionsPerReply, 10.0, wellKnown);
            // M74 r6 §4.2: a hosted credential maps to its generation; the session decides, on its thread, whether a
            // call is admitted (review M6)
            // M74 P3: the session decides admission, the destructive verbs' grants and records the server's refusals
            actionServer.setHostedGate(hostedCredentials.gate(hostedAdmission));
            // owner decision 2026-10-18: a hosted graph call that would replace an existing chart is asked, not pre-allowed
            actionServer.setChartState(this::chartExistsNow);
            // owner 2026-10-18: a Full session's open of its own project's log or GraphML is judged as the adapter did
            actionServer.setHostedScopes(g -> localAgentAdapter == null ? null : localAgentAdapter.hostedScope(g));
            // M74 P2b (§5.6): the hosted credential alone may reach `propose`; the offer is the session's to record
            d.setProposer(this::proposeFromHosted);
            actionServer.start();
            applyClientWatch();          // M77-3 (R1-18): an armed live check survives a rebuilt server
            restUrl = actionServer.url();
            restToken = actionToken;
            if (external) {
                // M74 §4.7: the full token is no longer printed to stdout; the endpoint file (mode 600) carries it
                String tokenHint = actionToken.substring(0, Math.min(8, actionToken.length())) + "…";
                System.out.println("[analyser] assistant REST: " + actionServer.url() + "  (token " + tokenHint + ")");
            }
            return null;
        } catch (Exception e) {
            actionServer = null;
            return rootMessage(e);
        }
    }

    private void stopActionServer() {
        actionServer.stop();
        actionServer = null;
        restUrl = null;
        restToken = null;
    }

    private LogStore observedLogStore;
    private List<Map<String,Object>> logObservations = List.of();
    private String snapshotNote() {
        return "loaded snapshot; log " + logFreshness().get("state") + "; graph "
                + topologyPanel.fileFreshness().get("state") + " (metadata observation, not content verification)"
                + trailingPendingNote();
    }
    private Map<String,Object> logFreshness() {
        return telamin.fluxtion.audit.analyser.analyser.core.FileObservation.compare(
                observedLogStore == store ? logObservations : List.of());
    }

    /** Describes the loaded log so the LLM prompt can seed file access (path, shape, byte anchors). */
    private telamin.fluxtion.audit.analyser.analyser.llm.LogFileInfo currentLogFileInfo() {
        if (store == null) return null;
        long size = observedLogStore == store && !logObservations.isEmpty()
                && logObservations.stream().allMatch(m -> m.get("sizeBytes") instanceof Number)
                ? logObservations.stream().mapToLong(m -> ((Number)m.get("sizeBytes")).longValue()).sum() : -1;
        return new telamin.fluxtion.audit.analyser.analyser.llm.LogFileInfo(
                logDisplayLocation, logLocalPath, size, store.size(), store.minLogTime(), store.maxLogTime());
    }

    /** Click on the graph → select the record whose logTime is closest to the clicked time and scroll to it. */
    private void gotoNearestRecordByTime(long timeMillis) {
        if (store == null) return;
        LogIndex idx = store.index();
        int best = -1;
        long bestDelta = Long.MAX_VALUE;
        for (int i = 0; i < idx.size(); i++) {
            Long lt = idx.logTime(i);
            if (lt == null) continue;
            long d = Math.abs(lt - timeMillis);
            if (d < bestDelta) { bestDelta = d; best = i; }
        }
        if (best < 0) return;
        if (!tablePanel.selectModelRow(best)) {
            status.setText("Nearest record at " + TimeFormat.utc(idx.logTime(best)) + " UTC is filtered out of the view.");
        }
    }

    /** Jump to the next/prev anomaly row (respects the current filter/sort); reports if there are none. */
    private void gotoAnomaly(boolean forward) {
        if (store == null) return;
        if (!tablePanel.selectNextAnomaly(forward)) {
            status.setText("No anomalies (parse-error / breach / NaN) in the filtered records.");
        }
    }

    /** M38.4: a load is in flight (log, S3, rolled set). Read off the EDT by the analysis runner, hence volatile. */
    private volatile boolean loadInFlight;

    private void setBusy(boolean busy) {
        loadInFlight = busy;
        progress.setVisible(busy);
        refreshCloseItems();        // a pending load is something to close: at start, supersede and completion
        // M44.4c: nothing to do for the verdict. Whether it is PENDING is the session's fact (its gate knows an open is in
        // flight), so the snapshot published at the end of this operation says so, and the listener renders it. Review
        // B1's rule still holds — no verdict about the previous pair while a log loads — it just has one owner now.
        // §I1: with a graph and no log, the no-log note gives way while a load is in flight, and returns when one
        // fails or is cancelled — a snapshot need not change for either, so render it here.
        if (store == null && topologyPanel.hasGraph()) publishPairing();
    }

    private JPanel buildFilterBar() {
        // the time-window controls (window size, slider, pan) — search now lives above the Records table
        JPanel bar = new JPanel(new BorderLayout(8, 0));
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createEmptyBorder(2, 6, 2, 6),
                UiTheme.section("Time range")));
        // a control cluster, not a content surface: tinted the other way so the two read as different
        // kinds of thing rather than as one continuous panel
        UiTheme.applyControlSurface(bar);
        this.filterBar = bar;

        // top row above the slider: Window (left) · showing N of M (centre).
        // Search moved to sit directly above the Records table (see buildLayout).
        windowCombo.setToolTipText("Shrink the visible time window so a short span isn't a sliver of the whole log; pan with the bar below.");
        windowCombo.setEnabled(false);
        JPanel windowCluster = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        windowCluster.add(new JLabel("Window:"));
        windowCluster.add(windowCombo);

        showingLabel.setHorizontalAlignment(SwingConstants.CENTER);
        UiTheme.status(showingLabel);

        JPanel top = new JPanel(new BorderLayout(8, 0));
        top.add(showingLabel, BorderLayout.CENTER);
        top.add(windowCluster, BorderLayout.WEST);

        windowScroll.setEnabled(false);
        windowScroll.setToolTipText("Pan the visible window across the full log range.");

        JPanel timeArea = new JPanel(new BorderLayout(0, 2));
        timeArea.add(top, BorderLayout.NORTH);
        timeArea.add(timeSlider, BorderLayout.CENTER);
        timeArea.add(windowScroll, BorderLayout.SOUTH);
        bar.add(timeArea, BorderLayout.CENTER);

        windowCombo.addActionListener(e -> {
            if (syncingWindow) return;
            WindowSpan ws = (WindowSpan) windowCombo.getSelectedItem();
            if (ws != null) timeSlider.setWindowMillis(ws.millis());
            syncWindowScroll();
        });
        windowScroll.addAdjustmentListener(e -> {
            if (syncingWindow || !timeSlider.isWindowed()) return;
            int span = 1000 - windowScroll.getModel().getExtent();
            double f = span <= 0 ? 0 : windowScroll.getValue() / (double) span;
            timeSlider.setWindowStartFraction(f);
        });
        // when the slider auto-pans its window (edge-drag), keep the pan bar in step
        timeSlider.setWindowChangeListener(this::syncWindowScroll);

        // debounced text filter
        searchDebounce = new Timer(250, e -> {
            // only a CHANGE: the box also changes when it renders the snapshot's text, which is already in force
            if (filter != null && !searchField.getText().trim().equals(filter.text())) filter.setText(searchField.getText());
        });
        searchDebounce.setRepeats(false);
        searchField.onTextChanged(searchDebounce::restart);
        // Enter (or picking from the dropdown) commits the term to history
        searchField.addActionListener(e -> {
            if (filter == null || searchField.isAdjusting()) return;
            String term = searchField.getText();
            filter.setText(term);
            if (!term.isBlank()) {
                config.addSearch(term);
                searchField.setHistory(config.searchHistory);
                saveConfigQuietly();
            }
        });
        return bar;
    }

    private void wireSelection() {
        tablePanel.setSelectionListener(this::onRowsSelected);
    }

    private void onRowsSelected(int[] modelRows) {
        refreshAskEntrances(modelRows.length);
        if (store == null || modelRows.length == 0) {
            selectedRecords = List.of();
            detailPanel.clear();
            topologyPanel.showRecord(null);
            return;
        }
        List<LogRecord> records = new ArrayList<>();
        int limit = Math.min(modelRows.length, MAX_DETAIL_RECORDS);
        for (int i = 0; i < limit; i++) records.add(store.record(modelRows[i]));
        // The whole selected range feeds the LLM as context; the FINAL record is the focus that is
        // shown in the detail viewer and scrolled to in the source (records are in ascending row order).
        selectedRecords = records;
        LogRecord focus = records.get(records.size() - 1);
        detailPanel.showRecords(java.util.List.of(focus));
        detailPanel.setSelectionInfo(records.size());
        syncSourceForRecord(focus);
        // the table's selection IS the step cursor (M21.4/M21.10); skip when the move came FROM stepping
        if (!steppingSelection) {
            topologyPanel.showRecord(focus, tablePanel.viewRowOf(modelRows[limit - 1]));
        }
    }

    /**
     * Point <b>the source view the user can actually see</b> at the selected record's dispatch.
     *
     * <p>Selecting a record is not a request to change tab. There are two source viewers now — the
     * Source tab and the Topology tab's embedded pane — and syncing the wrong one is invisible while
     * syncing by switching tabs would yank the user off the graph they were reading. So: whichever is on
     * screen wins; if the topology is showing without its source pane open there is nothing visible to
     * sync, and the Source tab is updated silently so it is already right when they get there.
     */
    private void syncSourceForRecord(LogRecord focus) {
        SourcePanel embedded = topologyPanel.openSourcePane();
        java.awt.Component front = sideTabs == null ? null : sideTabs.getSelectedComponent();
        SourceTarget target = chooseSourceTarget(front == topologyPanel, front == sourcePanel,
                embedded != null);
        // the toggle governs the embedded pane only — it lives on that toolbar and describes that pane
        if (target == SourceTarget.EMBEDDED && !topologyPanel.isSourceSyncOn()) return;
        SourcePanel panel = target == SourceTarget.EMBEDDED ? embedded : sourcePanel;
        if (panel != null) panel.showDispatchFor(focus);
    }

    /** Which source viewer a record selection should update. */
    enum SourceTarget { EMBEDDED, SOURCE_TAB }

    /**
     * The routing rule, kept as a pure function so it can be reasoned about and tested without a window.
     *
     * <p>Rules, in order: a <b>visible</b> viewer always wins, because syncing one the user cannot see is
     * the same as not syncing. When the topology is in front without its source pane open there is
     * nothing visible to update, so the Source tab is updated <b>silently</b> — it is then already right
     * when they switch. Never switch tabs: selecting a record is not a request to leave the graph.
     */
    static SourceTarget chooseSourceTarget(boolean topologyShowing, boolean sourceTabShowing,
                                           boolean embeddedPaneOpen) {
        if (topologyShowing && embeddedPaneOpen) return SourceTarget.EMBEDDED;
        if (sourceTabShowing) return SourceTarget.SOURCE_TAB;
        // neither viewer is in front: prefer the pane the user deliberately opened
        return embeddedPaneOpen ? SourceTarget.EMBEDDED : SourceTarget.SOURCE_TAB;
    }

    /**
     * Files the user picked in a chooser THIS SESSION — the chooser IS the grant (M29 D-F4). The
     * external verb may read from the configured exchange directory or from this set; nothing else.
     */
    private final java.util.Set<java.nio.file.Path> sessionFileGrants = new java.util.LinkedHashSet<>();

    java.util.Set<java.nio.file.Path> sessionFileGrants() {
        return sessionFileGrants;
    }

    /** Audit log ▸ Add series from CSV… (M29.2): declared columns/clock, loaded onto the current graph tab. */
    private void addExternalSeries() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("External series CSV");
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.nio.file.Path csv = fc.getSelectedFile().toPath().toAbsolutePath().normalize();
        sessionFileGrants.add(csv);   // the chooser IS the grant (D-F4)

        String[] header;
        try (var lines = java.nio.file.Files.lines(csv)) {
            header = lines.findFirst()
                    .map(h -> telamin.fluxtion.audit.analyser.analyser.graph.ExternalCsvLoader
                            .splitCsv(h).toArray(String[]::new))
                    .orElse(new String[0]);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, UiText.inert("Could not read " + csv.getFileName() + ": " + ex.getMessage()),
                    "External series", JOptionPane.ERROR_MESSAGE);
            return;
        }

        JTextField label = new JTextField(csv.getFileName().toString().replaceFirst("\\.csv$", ""), 14);
        JComboBox<String> timeCol = UiText.plainCells(new JComboBox<>(header));     // SF-2: a CSV's own header
        JComboBox<String> valueCol = UiText.plainCells(new JComboBox<>(header));
        if (header.length > 1) valueCol.setSelectedIndex(1);
        JComboBox<String> format = new JComboBox<>(new String[]{"epochMillis", "epochSeconds", "iso8601"});
        format.setEditable(true);   // or a DateTimeFormatter pattern
        JTextField zone = new JTextField("UTC", 10);
        JTextField offset = new JTextField("0", 6);

        JPanel form = new JPanel(new java.awt.GridLayout(0, 2, 6, 4));
        form.add(new JLabel("Legend label:"));      form.add(label);
        form.add(new JLabel("Time column:"));       form.add(timeCol);
        form.add(new JLabel("Value column:"));      form.add(valueCol);
        form.add(new JLabel("Time format:"));       form.add(format);
        form.add(new JLabel("Zone (IANA):"));       form.add(zone);
        form.add(new JLabel("Offset (ms):"));       form.add(offset);
        if (JOptionPane.showConfirmDialog(this, form, "Add series from CSV — the clock is declared, never guessed",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;

        long offsetMs;
        try {
            offsetMs = Long.parseLong(offset.getText().trim());
        } catch (NumberFormatException ex) {
            offsetMs = 0;
        }
        var spec = new telamin.fluxtion.audit.analyser.analyser.config.GraphSpec.ExternalSpec(
                csv.toString(), label.getText().trim(),
                String.valueOf(timeCol.getSelectedItem()), String.valueOf(format.getSelectedItem()),
                zone.getText().isBlank() ? null : zone.getText().trim(),
                String.valueOf(valueCol.getSelectedItem()), offsetMs);
        GraphPanel panel = graphTabs.graphForAction(null, false);
        if (panel == null) {
            JOptionPane.showMessageDialog(this, "Open a log first — graphs live on a loaded log.",
                    "External series", JOptionPane.WARNING_MESSAGE);
            return;
        }
        var merged = new java.util.ArrayList<>(panel.externalSpecs());
        merged.removeIf(s -> s.label().equals(spec.label()));   // replace-by-label, like everything else
        merged.add(spec);
        panel.setExternal(merged);
        if (sideTabs != null) sideTabs.setSelectedComponent(graphTabs);   // show the plot it landed on
    }

    private void chooseFile() {
        chooseLogFile();
    }

    /** The open-log chooser; whether a file was chosen (and its open asked for). */
    private boolean chooseLogFile() {
        JFileChooser fc = new JFileChooser();
        if (config.logFile != null && !S3Source.isS3(config.logFile)) {
            fc.setCurrentDirectory(new File(config.logFile).getParentFile());
        }
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return false;
        openFile(fc.getSelectedFile().toPath());
        return true;
    }

    private void chooseDesignFile(boolean diagnostics) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(diagnostics ? "Open producer diagnostics" : "Open design");
        chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(diagnostics ? "JSON result" : "Spring XML design", diagnostics ? "json" : "xml"));
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        clearSpotlightHere();
        var result = diagnostics ? actionControl.openDiagnostics(chooser.getSelectedFile().getPath()) : actionControl.openDesign(chooser.getSelectedFile().getPath());
        if (!result.ok()) status.setText(result.error());
    }

    private void chooseS3() {
        String prefill = S3Source.isS3(config.logFile) ? config.logFile : "s3://";
        String uri = JOptionPane.showInputDialog(this,
                "S3 URI (s3://bucket/key) — uses your aws CLI credentials:", prefill);
        if (uri != null && S3Source.isS3(uri.trim())) openS3(uri.trim());
    }

    /** A project offer the agent path declined to show as a dialog — reported as DATA instead. */
    private Path pendingProjectOffer;

    /**
     * A rolled-set offer the agent path declined to show as a dialog (M35.9, the fifth instance of
     * the load-path modal): the member files, most recent last. Reported in {@code context} as
     * {@code rolledSetOffer}; cleared with the log. Opening the set is {@code open {logs: [...]}}.
     */
    private java.util.List<String> pendingRolledSetOffer;

    /** Opens a local path or an s3:// URI for a PERSON — dialogs are shown. */
    public void openLocation(String location) {
        openLocation(location, OpenRequest.HUMAN);
    }

    /**
     * Opens a local path or an s3:// URI on behalf of whoever {@code request} says asked (M35.9).
     * The request travels with the load and is read once, in {@code onLoaded}: on the socket path
     * every dialog the load would show becomes data instead, because nobody is at the screen to
     * answer it, and {@code store} would already be live behind the dialog.
     */
    public void openLocation(String location, OpenRequest request) {
        if (S3Source.isS3(location)) openS3(location, request);
        else openFile(Path.of(location), request);
    }

    /** Loads an s3:// log via the aws CLI on the background executor, for a person. */
    public void openS3(String uri) {
        openS3(uri, OpenRequest.HUMAN);
    }

    public void openS3(String uri, OpenRequest request) {
        pendingRolledSetOffer = null;   // any offer belonged to the previous open
        requestOpenLog(uri, null, request);
    }

    private void loadS3(String uri, OpenRequest request, long opId) {
        status.setText("Loading " + uri + " …");
        setBusy(true);
        Background.run(
                () -> {
                    try {
                        Path tmp = S3Source.fetchToFile(uri, config.awsProfile, config.awsRegion);
                        return LogStores.open(tmp, config.memoryThresholdMb);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                },
                loaded -> onLoaded(loaded, uri, request, opId),
                err -> onLoadFailed(opId, uri, request, err));
    }

    /** One display line per installed reader + any plugin load notes (Settings ▸ Plugins). */
    private java.util.List<String> readerSummaries() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (var r : readerRegistry.readers()) {
            var caps = r.capabilities();
            out.add(r.formatId() + " — " + r.displayName() + "  (timeBase " + r.timeBase().epoch()
                    + "/" + r.timeBase().zone() + "/" + r.timeBase().source()
                    + (caps.follow() ? ", follow" : "") + (caps.byteAnchors() ? ", byteAnchors" : "")
                    + (caps.ordering() == telamin.fluxtion.audit.analyser.analyser.spi
                            .AuditLogReader.Ordering.TOTAL ? "" : ", PARTIAL ORDER") + ")");
        }
        out.addAll(readerRegistry.loadNotes());
        return out;
    }

    /** Log-source readers: the built-in YAML reader + explicitly-installed plugin jars (M31 D-P3). */
    private final telamin.fluxtion.audit.analyser.analyser.spi.ReaderRegistry readerRegistry =
            new telamin.fluxtion.audit.analyser.analyser.spi.ReaderRegistry();

    /** Loads a log file on the background executor and swaps in the new model on the EDT, for a person. */
    public void openFile(Path path) {
        openFile(path, OpenRequest.HUMAN);
    }

    public void openFile(Path path, OpenRequest request) {
        pendingRolledSetOffer = null;   // any offer belonged to the previous open
        // M30 D-R5: opening a member of a rolled set OFFERS the set — never assumes it
        try {
            var siblings = telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.discoverSiblings(path);
            if (siblings.size() > 1 && request.fromActionSocket()) {
                // M35.9: the fifth load-path modal, found by threading the request. An agent opening
                // one member of a set would have hung on "Open the whole set?" — recorded as data
                // instead; the set is one `open {logs: [...]}` away and context names the files.
                var set = telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.resolve(siblings);
                pendingRolledSetOffer = set.ordered().stream()
                        .map(s -> s.file().toString()).toList();
            } else if (siblings.size() > 1) {
                var set = telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.resolve(siblings);
                StringBuilder msg = new StringBuilder("This file looks like part of a rolled set ("
                        + siblings.size() + " files). Open the whole set, in content order?\n\n");
                for (var s : set.ordered()) {
                    msg.append("  ").append(s.file().getFileName());
                    if (!s.untimed()) msg.append("   ").append(TimeFormat.utc(s.firstTime()))
                            .append(" → ").append(TimeFormat.utc(s.lastTime() == null ? s.firstTime() : s.lastTime()));
                    else msg.append("   (no timed records — position by name)");
                    msg.append('\n');
                }
                int choice = JOptionPane.showConfirmDialog(this, UiText.inert(msg.toString()),
                        "Rolled log set found", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
                if (choice == JOptionPane.YES_OPTION) {
                    requestOpenRolledSet(set, request);
                    return;
                }
            }
        } catch (Exception ignored) {
            // discovery is best-effort — a failed probe must never block opening the file itself
        }
        requestOpenLog(path.toString(), null, request);
    }

    /**
     * M44.3: every open is a REQUEST the session processor decides on, and the load is the effect it asks
     * for. The processor stamps the operation with an id; a load that lands for a superseded request is
     * refused by the gate rather than believed (D-A3), and a load still in flight is reportable (D-A4).
     */
    private void requestOpenLog(String location, String format, OpenRequest request) {
        var driver = session();
        long opId = driver.nextOpId();
        pendingRequests.put(opId, request);
        driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.OpenLogRequested(
                opId, location, format, request.provenance(), request.fromActionSocket(), request.assistantOrigin()));
    }

    /**
     * The request awaiting its OpenLogEffect, by opId — as {@link #pendingRolledSets}: the effect carries
     * the processor's facts, the adapter its object. Rebuilding the request from the effect lost whatever
     * the processor has no reason to know, which is how a log restored at startup came to be reported as
     * opened by "you" (M46 A4). A refused or superseded request never reaches its effect, so
     * {@link #takeRequest} also drops every entry older than the one it serves.
     */
    private final java.util.Map<Long, OpenRequest> pendingRequests = new java.util.HashMap<>();

    /** Bounded by construction: at most the operations issued since the last effect, and cleared there. */
    private OpenRequest takeRequest(long opId, boolean fromSocket, String provenance,
            telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantActionOrigin origin) {
        OpenRequest asked = pendingRequests.remove(opId);
        pendingRequests.keySet().removeIf(id -> id < opId);   // older requests were refused or superseded
        return asked != null ? asked : new OpenRequest(fromSocket, provenance, OpenRequest.Launch.NONE, origin);
    }

    /** As {@link #requestOpenLog}, for a resolved rolled set (M30); the set rides beside the request. */
    private void requestOpenRolledSet(telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.RollSet set,
                                      OpenRequest request) {
        var driver = session();
        long opId = driver.nextOpId();
        pendingRolledSets.put(opId, set);
        pendingRequests.put(opId, request);
        var files = set.ordered();
        String location = files.get(files.size() - 1).file().getFileName() + " (+" + (files.size() - 1) + " rolled)";
        driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.OpenLogRequested(
                opId, location, "rolled-set", request.provenance(), request.fromActionSocket(), request.assistantOrigin()));
    }

    /** Rolled sets awaiting their OpenLogEffect, by opId — the effect carries facts, the adapter its object. */
    private final java.util.Map<Long, telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.RollSet>
            pendingRolledSets = new java.util.HashMap<>();

    /**
     * The adapter's half of {@code OpenLogEffect}: start the load the processor asked for. Returns
     * {@code Pending} when the work is in flight, or {@code LogOpenFailed} at once when it cannot start.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result startLoad(long opId, String location, String format, OpenRequest request) {
        var set = pendingRolledSets.remove(opId);
        if (set != null) {
            loadRolledSet(set, request, opId);
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Pending(opId, "opening " + location);
        }
        if (S3Source.isS3(location)) {
            loadS3(location, request, opId);
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Pending(opId, "opening " + location);
        }
        Path path = Path.of(location);
        try { bundleCopies.hold(path); }
        catch (java.io.IOException unavailable) {
            reportOutputOpenFailure(request);
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogOpenFailed(
                    opId, location, unavailable.getMessage());
        }
        if (format == null && !Files.isReadable(path)) {
            reportOutputOpenFailure(request);
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogOpenFailed(opId, location, "cannot read log '" + location + "'");
        }
        loadFile(path, format, request, opId);
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Pending(opId, "opening " + location);
    }

    /** A load did not land: tell the processor, then whoever asked. */
    private void reportOutputOpenFailure(OpenRequest request) {
        var output = request.outputOrigin();
        if (output != null && output.offer() != 0)
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputOpenObserved(
                    0, output.watch(), output.offer(), false, "OPEN_FAILED"));
    }

    /** A load did not land: tell the processor, then whoever asked. */
    private void onLoadFailed(long opId, String location, OpenRequest request, Throwable err) {
        sessionInteractive = !request.suppressDialogs();          // review B1: this operation's audience
        var driver = session();
        driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogOpenFailed(opId, location, rootMessage(err)));
        reportOutputOpenFailure(request);
        boolean superseded = !driver.processor().operationGate.accepted();
        if (driver.processor().operationGate.inFlightWhat() == null) setBusy(false);
        if (superseded) {
            supersedeRecoveryLog(opId);
            // review B3: the refusal applies to a failure too. The record keeps the stale result; the
            // person is not shown a superseded operation's failure as if it were the current one.
            return;
        }
        if (DemoAssets.log().toString().equals(location) || DemoAssets.journeyLog().toString().equals(location)) {
            pendingSampleWalk = false;
            pendingSampleTour = false;
            pendingSampleJourney = false;
        }
        completeRecoveryLog(opId, "log load failed: " + rootMessage(err));
        status.setText("Failed to load " + location + ": " + rootMessage(err));
        if (!request.suppressDialogs()) {
            JOptionPane.showMessageDialog(this, UiText.inert(rootMessage(err)), "Load failed", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * Open via the reader registry (M31): explicit {@code format} wins; otherwise canOpen decides.
     *
     * <p>This is the one asynchronous entrance for a local file, so the load-start bookkeeping lives HERE:
     * review R2-B1 found the explicit-{@code format} socket path calling this directly and never passing
     * through {@code openFile}, so no load was "in flight", the previous verdict survived, and a graph
     * opened during the load was judged against the previous log.
     */
    private void loadFile(Path path, String format, OpenRequest request, long opId) {
        final var readCopies = new telamin.fluxtion.audit.analyser.bundle.WorkingCopyScope();
        try { readCopies.hold(path); }
        catch (java.io.IOException unavailable) {
            readCopies.close();
            onLoadFailed(opId, path.toString(), request, unavailable);
            return;
        }
        final boolean liveRead = following();
        status.setText("Loading " + path + " …");
        setBusy(true);
        Background.run(
                () -> {
                    try {
                        var reader = readerRegistry.readerFor(path, format);
                        if (reader == null) {
                            throw new RuntimeException(format != null
                                    ? "no installed reader has format '" + format + "' — installed: "
                                            + readerRegistry.describeReaders()
                                    : "no installed reader recognises " + path.getFileName()
                                            + " — installed: " + readerRegistry.describeReaders());
                        }
                        // Native YAML stores hash the raw bytes in their index pass. An opaque plugin
                        // owns its I/O, so retain independent full verification around that reader.
                        boolean nativeRead = reader instanceof telamin.fluxtion.audit.analyser.analyser.spi.YamlAuditReader;
                        var before = nativeRead ? null : telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.identity("log", path.toString());
                        var observation = telamin.fluxtion.audit.analyser.analyser.core.FileObservation.capture(path);
                        LogStore s = readerRegistry.open(reader, path, config.memoryThresholdMb);
                        if (liveRead && s instanceof telamin.fluxtion.audit.analyser.analyser.parse.HeapLogStore heap)
                            s = heap.forFollow();
                        var identities = nativeRead ? readIdentities(s)
                                : telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.matchingRead(List.of(before),
                                    List.of(telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.identity("log", path.toString())));
                        if (nativeRead && request.launch() == OpenRequest.Launch.EXPLICIT_RESTORE)
                            identities = verifyRestoringRead(identities);
                        return new Object[]{s, reader.formatId(), identities, observation};
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                },
                out -> {
                    try {
                    @SuppressWarnings("unchecked") var readIdentity = (java.util.List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity>)out[2];
                    if (!acceptRecoveryRead(opId, (LogStore)out[0], readIdentity)) return;
                    onLoaded((LogStore) out[0], path.toString(), request, opId);
                    if (store == out[0]) {
                        loadedLogFormat = (String) out[1];
                        observedLogStore = store;
                        logObservations = List.of((Map<String,Object>)out[3]);
                        refreshProjectPanel();
                        @SuppressWarnings("unchecked") var identity = (java.util.List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity>)out[2];
                        loadedLogIdentity = identity;
                    }
                    } finally { readCopies.close(); }
                },
                err -> {
                    try { onLoadFailed(opId, path.toString(), request, err); }
                    finally { readCopies.close(); }
                });
    }

    private static List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity> readIdentities(LogStore store) {
        var identities = store.readIdentities();
        if (identities.stream().anyMatch(i -> i.sha256() == null)) return List.of();
        return identities.stream().map(i -> new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity(
                "log", i.path(), i.sha256(), null)).toList();
    }

    /** Recovery additionally verifies the entire set AFTER indexing, before any member is published. */
    private static List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity> verifyRestoringRead(
            List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity> indexed) {
        var current = indexed.stream().map(i -> telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.identity(
                i.role(), i.path())).toList();
        return telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.matchingRead(indexed, current);
    }

    /** Open a resolved rolled set as one logical log (M30). */
    private void loadRolledSet(telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.RollSet set,
                               OpenRequest request, long opId) {
        var files = set.ordered().stream()
                .map(telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.Sibling::file).toList();
        final var readCopies = new telamin.fluxtion.audit.analyser.bundle.WorkingCopyScope();
        try {
            for (Path file : files) { readCopies.hold(file); bundleCopies.hold(file); }
        } catch (java.io.IOException unavailable) {
            readCopies.close();
            onLoadFailed(opId, "rolled set", request, unavailable);
            return;
        }
        pendingRolledSetOffer = null;   // the set IS the answer to any offer that was pending
        status.setText("Loading rolled set (" + files.size() + " files) …");
        setBusy(true);
        Background.run(
                () -> {
                    try {
                        var observations = files.stream().map(telamin.fluxtion.audit.analyser.analyser.core.FileObservation::capture).toList();
                        // review F2: the set's cross-file findings travel with the store (crossFileOrder)
                        var s = telamin.fluxtion.audit.analyser.analyser.parse.RolledLogStore.open(
                                files, config.memoryThresholdMb, set.report());
                        var identities = readIdentities(s);
                        if (request.launch() == OpenRequest.Launch.EXPLICIT_RESTORE)
                            identities = verifyRestoringRead(identities);
                        return new Object[]{s, identities, observations};
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                },
                out -> {
                    try {
                    @SuppressWarnings("unchecked") var readIdentity = (java.util.List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity>)out[1];
                    if (!acceptRecoveryRead(opId, (LogStore)out[0], readIdentity)) return;
                    onLoaded((LogStore) out[0],
                        files.get(files.size() - 1).getFileName() + " (+" + (files.size() - 1) + " rolled)",
                        request, opId);
                    if (store == out[0]) {
                        @SuppressWarnings("unchecked") var identity = (java.util.List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity>)out[1];
                        loadedLogIdentity = identity;
                        observedLogStore = store;
                        logObservations = (List<Map<String,Object>>)out[2];
                        refreshProjectPanel();
                    }
                    } finally { readCopies.close(); }
                },
                err -> {
                    try { onLoadFailed(opId, "rolled set", request, err); }
                    finally { readCopies.close(); }
                });
    }

    // ---- M35.1 · lifecycle -----------------------------------------------------------------------

    /**
     * Close the log and everything DERIVED from it (M35.1). The owner's rule, settled in the brief:
     * <b>derived state clears, profile state survives and degrades loudly.</b>
     *
     * <p>Derived and cleared here: the store, table, filter, search, slider, event checklist,
     * summary, detail pane, flags and findings (per-file — they are model row indices), the
     * topology's execution shading and step cursor, follow, and the time-order report.
     *
     * <p>Profile state deliberately UNTOUCHED: named graph specs, named focuses, source roots,
     * saved reports, project settings. A report that can no longer resolve says so on its own —
     * {@code ReportResolver} with a null index already yields "written against X; no log is loaded"
     * and marks every anchor unresolved. That is announce-never-forbid (D-I3a), and it is why this
     * method does not go near {@code config}.
     *
     * <p>A graph the user OPENED is not touched either: it is a separate artefact they chose, and
     * {@link #closeGraph} is its counterpart. Only its shading goes. A graph the SOURCE supplied
     * (M34.1) is different — it arrived with this log and describes this log, so it goes with it
     * (review M34 F1); so does the ordering caveat, which described this source (F3).
     */
    private void closeLog() {
        setFollowing(false);
        followPath = null;
        if (store != null) store.close();
        store = null;
        tableModel = null;
        logDisplayLocation = null;
        logLocalPath = null;
        loadedLogFormat = null;
        loadedLogIdentity = List.of();
        loggedNodeSample = java.util.Set.of();   // the sample described THAT log too
        loggedSampleScanned = 0;
        loggedSampleWithheld = 0;
        observedLevel = null;
        declinedSourceGraph = null;    // review N1: that offer came with the log that just closed
        flaggedRows.clear();
        findings.clear();
        flaggedOnly = false;
        for (JCheckBoxMenuItem other : flaggedOnlyToggles) other.setSelected(false);
        if (flaggedOnlyButton != null) flaggedOnlyButton.setSelected(false);

        filter = new FilterState();          // a fresh, unbound filter — listeners on the old one die with it
        tablePanel.setRowFilter(null);
        tablePanel.setModel(new LogTableModel(new telamin.fluxtion.audit.analyser.analyser.parse
                .HeapLogStore("")));         // an empty model, not a stale one
        detailPanel.clear();
        summaryPanel.clear();
        eventFilterPanel.clear();
        graphTabs.unbind();
        topologyPanel.clearExecution();
        topologyPanel.setOrderMeaningful(true);   // M34 review F3: "ARRIVAL ORDER" described THAT source
        topologyPanel.clearSourceGraph();         // M34 review F1: a reader's graph is log-derived state
        // review F2: the verdict was about THIS log, and with it gone the graph makes no claim. The LogCleared fact below
        // (or the LogClosed result, inside an effect) changes the snapshot, and the listener clears the note (M44.4c).
        // M44.4a: the close is a fact. Inside a CloseLogEffect it is queued behind the LogClosed result and
        // arrives as a recorded no-op; from Audit log ▸ Close log it is how the processor learns the log went.
        if (session != null) session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogCleared(
                sessionLogGeneration, ActionExecutor.assistantOrigin()));
        pendingProjectOffer = null;        // review F3: an offer made for a log that is no longer open
        pendingRolledSetOffer = null;      // M35.9: likewise
        if (reportsPanel != null) reportsPanel.refresh();   // re-render: anchors now say why they fail

        recordsViewGeneration = -1;      // nothing to measure: the LogCleared above clears the counts, and the label,
        searchField.setEnabled(false);   // the title, the Search box and the checklist render that (renderRecordsView)
        timeSlider.setRange(null, null);
        timeSlider.setHistogram(new int[0]);
        syncingWindow = true;
        windowCombo.setSelectedIndex(0);
        syncingWindow = false;
        windowCombo.setEnabled(false);
        if (followMenuItem != null) followMenuItem.setEnabled(false);
        if (followButton != null) followButton.setEnabled(false);

        status.setText("No log open" + (topologyPanel.hasGraph()
                ? " · graph " + topologyPanel.graphLabel() + " still loaded" : ""));
        updateLifecycleMenu();
        refreshProjectPanel();                                        // M37
    }

    /** Close the loaded topology, leaving the log alone (M35.1). */
    private void closeGraph() {
        topologyPanel.clearGraph();                   // GraphCleared → snapshot → the listener clears the note
        status.setText(store == null ? "No log open" : "Graph closed · " + store.size() + " records");
        updateLifecycleMenu();
        refreshProjectPanel();                                        // M37
    }

    /** Both — back to a fresh start (M35.1). Profile state still survives; this is not "new project". */
    private void resetAll() {
        closeLog();
        closeGraph();
        status.setText("Close log and topology — no log, no topology");
    }

    /** Close items are enabled only when there is something to close. */
    private void updateLifecycleMenu() {
        // M44.4a: this no longer tells the processor what is open. It inferred that from the frame's fields on ten
        // call sites; the graph now reports each change as a fact at the one place it happens (TopologyPanel's
        // graph-changed hook, closeLog), and a log's arrival is the LogOpened result.
        syncRecordsCard();          // M36: the start page shows exactly when there is no log
        refreshCloseItems();
    }

    /**
     * What there is to close — which includes a log that is still ARRIVING (M44.3b, review F1). A close
     * supersedes a pending open, but on a fresh analyser the first slow load has no store yet, so an item
     * enabled only by {@code store != null} left a person no way to ask for it: the policy worked from the
     * socket and was unreachable from the menu. Enablement only — this submits nothing to the session, so
     * {@link #setBusy} can call it from inside an effect's dispatch.
     */
    private void refreshCloseItems() {
        boolean logToClose = store != null || loadInFlight;
        if (closeLogItem != null) closeLogItem.setEnabled(logToClose);
        if (closeGraphItem != null) closeGraphItem.setEnabled(topologyPanel.hasGraph());
        if (resetItem != null) resetItem.setEnabled(logToClose || topologyPanel.hasGraph());
    }

    /**
     * @param request who asked and what they declared (M35.9) — read here and nowhere else. Every
     *                load-time side effect below takes its answer from this one immutable value, so
     *                no step can find it spent and no concurrent load can cross it.
     */
    private void onLoaded(LogStore loaded, String location, OpenRequest request, long opId) {
        // The reader finishes on another task. Restore the request's causal identity while reporting the log,
        // its source-supplied graph and the reset view, then report completion only after the frame has applied all
        // of them. The session node decides whether this still belongs to its turn.
        var previous = ActionExecutor.assistantOrigin();
        ActionExecutor.bindAssistantOrigin(request.assistantOrigin());
        try {
            var output = request.outputOrigin();
            if (output != null && output.offer() != 0 && (!session().processor().projectOutputs.permitsCompletion(
                    output.watch(), output.offer(), output.projectGeneration()) || !outputStillMatches(output.file()))) {
                loaded.close();
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogOpenFailed(opId,
                        location, "the project output offer was superseded or its file changed"));
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputOpenObserved(
                        0, output.watch(), output.offer(), false, "SUPERSEDED"));
                return;
            }
            applyLoaded(loaded, location, request, opId);
            if (output != null) {
                boolean applied = store == loaded;
                if (output.offer() != 0) session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputOpenObserved(
                        0, output.watch(), output.offer(), applied, applied ? null : "SUPERSEDED"));
                else if (applied && outputStillMatches(output.file()) && !loaded.readIdentities().isEmpty()
                        && loaded.readIdentities().stream().allMatch(i -> i.sha256() != null && i.problem() == null))
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.HostedProjectOutputOpened(
                            output.watch(), output.projectGeneration(), output.generation(), output.ticket(), output.file()));
            }
            if (request.assistantOrigin() != null && store == loaded) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantOpenApplied(
                        opId, request.assistantOrigin()));
            }
        } catch (RuntimeException failure) {
            reportOutputOpenFailure(request);
            if (request.assistantOrigin() != null) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantOpenApplyFailed(
                        opId, request.assistantOrigin()));
            }
            throw failure;
        } finally {
            ActionExecutor.bindAssistantOrigin(previous);
        }
    }

    private void applyLoaded(LogStore loaded, String location, OpenRequest request, long opId) {
        // M44.3: the arrival is a RESULT of an operation the processor asked for. Report it first: the
        // gate refuses a result for a superseded request (D-A3) and this load is then discarded rather
        // than shown over the one that replaced it. LogArrival judges an open graph inside this submit
        // (M44.3a) — its close effect runs before any of this log's state is applied below.
        var driver = session();
        // review B1: the effects this arrival raises run INSIDE the submit below, so its audience must be
        // in force before it — from this operation's own immutable request, not from whichever entrance
        // (a person re-opening a graph from Recent, say) ran while the load was in flight.
        sessionInteractive = !request.suppressDialogs();
        // Round 4, Q9: the arrival's sample is drawn by the same method as every other (O-c) — this was the fourth
        // loop, and nothing noticed when it drifted, because the observation that follows overwrote it
        LoggedSample arrival = sampleLoggedIds(loaded);
        String level = telamin.fluxtion.audit.analyser.analyser.topology.AuditLevel.of(arrival.levels()).mostVerbose();
        // §E / M38.3 D-C4: WHERE the log came from is resolved BEFORE the session is told it is open (M44.5), so the
        // session's copy is the only one. A declared value (the opener, or UP-MNG-03's server) always wins; a project's
        // environments are consulted only when nobody declared, and the source says which answered.
        String provenance = request.provenance();
        String provenanceSource = provenance == null ? null : "declared by the opener";
        if (provenance == null && project.hasProject()) {
            Path root = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile());
            Path local = loaded.localFile() == null ? null : Path.of(loaded.localFile());
            var match = telamin.fluxtion.audit.analyser.analyser.config.Environment
                    .match(config.environments, config.defaultEnvironment, root, local).orElse(null);
            if (match != null) {
                provenance = match.environment().provenance();
                provenanceSource = match.reason();
            }
        }
        // Follow continues into this log only if it can be followed — the session decides (OpenLog)
        boolean followable = !S3Source.isS3(location) && loaded.supportsFollow();
        driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogOpened(opId, location, provenance,
                arrival.ids(), arrival.scanned(), arrival.total(), level == null ? null : level.toString(),
                provenanceSource, followable, arrival.withheld(), System.currentTimeMillis()));
        if (driver.processor().operationGate.accepted()) sessionLogGeneration = driver.snapshot().logGeneration();
        if (!driver.processor().operationGate.accepted()) {
            supersedeRecoveryLog(opId);
            loaded.close();
            if (driver.processor().operationGate.inFlightWhat() == null) setBusy(false);
            status.setText("Discarded " + location + " — a later open superseded it while it was loading");
            return;
        }
        Path designProject = designFiles().project();
        if (designProject != null && driver.processor().designSession.path() != null) {
            try {
                if (S3Source.isS3(location) || !Path.of(location).toRealPath().startsWith(designProject.toRealPath())) {
                    designs().clear("log outside current project");
                    projectDesignChanged();
                }
            } catch (java.io.IOException | java.nio.file.InvalidPathException e) {
                designs().clear("log location has no relationship to current project");
                projectDesignChanged();
            }
        }
        if (store != null && store != loaded) store.close();   // release the previous file's channel
        this.store = loaded;
        this.logDisplayLocation = location;
        loadedLogFormat = null;
        loadedLogIdentity = List.of();
        this.logLocalPath = loaded.localFile();                 // real local file (temp file for S3)
        // M35.9: every load-time side effect reads the request, not a field. The field version failed
        // four times — the last when maybeOfferProject consumed the socket flag 59 lines before the
        // time-order gate read it, so a modal the socket path "suppressed" fired on every agent open.
        final boolean loadFromSocket = request.suppressDialogs();
        currentRequest = request;      // review F1: a follow rotation reloads with the SAME audience
        // review R2-B2: the effects this arrival raises (a mismatched graph closed, a warning) are
        // rendered for THIS request's audience — a socket caller cannot dismiss a dialog. The flag
        // used to be set only by project transitions, so a fresh window's first socket load inherited
        // "interactive" and blocked on a modal nobody could see.
        sessionInteractive = !loadFromSocket;

        // M35.2 FIRST, and deliberately before maybeOfferProject(): that offer is a MODAL dialog, and
        // everything after it waits for a human — which on the agent path is nobody. `store` is
        // already assigned above, so a stale graph would otherwise be live and answerable (coverage,
        // shading, step-through) while the app sat behind a dialog nobody could see.
        // M34.2 — the ordering claim reaches the VIEW, not just `context`. Until now M34.1 plumbed
        // the flag and nothing consumed it, so the topology went on painting ordinal badges over a
        // source that never decided an order: the spike's §3 finding, still live.
        topologyPanel.setOrderMeaningful(loaded.index().totalOrder());
        // M34 review F1: a graph the PREVIOUS log's reader supplied is that log's residue, not intent —
        // judging it against this log (repairLoadedGraph) would keep it whenever the two systems are
        // similar enough, and then THIS log's own source graph could never take the slot. Only an
        // OPENED graph is judged and kept.
        if (topologyPanel.clearSourceGraph()) {
            status.setText(status.getText() + "  ·  the previous log's source-supplied graph closed with it");
        }
        refreshLoggedNodeSample();     // the observation fields, for the menu funnel's later refreshes
        publishPairing();                                     // the arrival's verdict, judged in the LogOpened submit above
        offerSourceGraph(loaded);      // M34.1 — after the re-pair, so a stale graph is gone first
        maybeOfferProject(loadFromSocket);   // M20.3 — the log may sit inside a project
        flaggedRows.clear();       // flags are per-file (model row indices)
        findings.clear();
        flaggedOnly = false;
        for (JCheckBoxMenuItem other : flaggedOnlyToggles) other.setSelected(false);
        if (flaggedOnlyButton != null) flaggedOnlyButton.setSelected(false);
        tableModel = new LogTableModel(loaded);
        tablePanel.setModel(tableModel);
        tablePanel.setVisibleColumns(new java.util.HashSet<>(config.hiddenColumns));
        detailPanel.clear();

        // one shared filter drives the table, the event checklist, the time slider and the summary
        final LogIndex index = loaded.index();
        filter = new FilterState();
        filter.setTextSource(loaded::rawText);   // search covers eventToString, thread AND nodeLogs
        searchField.setEnabled(true);    // its text is the snapshot's (renderRecordsView), "" for a fresh view
        timeSlider.setRange(loaded.minLogTime(), loaded.maxLogTime());
        timeSlider.setHistogram(buildHistogram(loaded, 160));
        timeSlider.bind(filter);
        boolean hasTime = loaded.minLogTime() != null && loaded.maxLogTime() != null;
        syncingWindow = true;
        windowCombo.setSelectedIndex(0);   // "All"
        syncingWindow = false;
        windowCombo.setEnabled(hasTime);
        syncWindowScroll();
        eventFilterPanel.bind(index, filter);
        summaryPanel.bind(loaded, filter);
        // Snapshot BEFORE binding: bind() must not fire an edit (fixed in GraphTabs), but the graphs to
        // restore are the profile's, and nothing in the bind/restore sequence may be allowed to rewrite
        // config.savedGraphs in between — belt to GraphTabs' braces.
        List<telamin.fluxtion.audit.analyser.analyser.config.GraphSpec> savedGraphs = List.copyOf(config.savedGraphs);
        graphTabs.bind(loaded, filter);
        restoreGraphDefinitions(savedGraphs);    // reopen unambiguous definitions, or state why withheld
        tablePanel.setRowFilter(new RowFilter<LogTableModel, Integer>() {
            @Override
            public boolean include(Entry<? extends LogTableModel, ? extends Integer> entry) {
                int row = entry.getIdentifier();
                if (flaggedOnly && !flaggedRows.contains(row)) return false;
                return filter.test(index, row);
            }
        });
        filter.addListener(this::onFilterChanged);
        // the view of this log is in place: the session decides to measure it (a fresh log under the same unconstrained
        // filter moves no filter key, so this fact, not ViewFilterChanged, is what asks for its first counts)
        recordsViewGeneration = sessionLogGeneration;
        onFilterChanged();
        if (session != null) session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                .RecordsViewInstalled(sessionLogGeneration));

        // source navigation: configure roots, then infer the EventProcessor in the background
        sourceService.configure(effectiveSourceRoots(), config.selectedEventProcessor,
                config.mavenRepos, config.searchMavenRepos);
        Background.run(() -> { sourceService.warmMavenIndex(); return null; }, r -> { }, err -> { });
        sourcePanel.setProcessors(candidateProcessors(), config.selectedEventProcessor);
        topologyPanel.setEmbeddedProcessors(candidateProcessors(), config.selectedEventProcessor);
        inferAndPopulateSource();
        refreshProjectPanel();                                        // M37: the log, its provenance, the pairing

        config.logFile = location;
        config.addRecent(location);
        rebuildRecentMenu();
        saveConfigQuietly();
        setBusy(false);
        // M44.5: the status line, its tooltip, the Reports tab and the time-order report are NOT composed here. They are
        // rendered from the snapshot (renderLogEvidence) once logEvidence's scan of THIS log lands; this load only
        // records its audience, so the report is a dialog for a person and never for a socket caller (review F5).
        timeOrderDialogGeneration = loadFromSocket ? -1 : sessionLogGeneration;
        // The store of this generation is installed and the load is complete: the scan the processor asked for at
        // LogOpened runs now, in this task. A load that throws before here never gets a line saying it loaded.
        installedEvidenceGeneration = sessionLogGeneration;
        performRequestedScan();

        // follow/tail: track this file if it's local & followable; drop follow if it isn't
        followPath = followable ? location : null;   // Follow itself continued, or stopped, in the LogOpened above
        if (followMenuItem != null) {
            followMenuItem.setEnabled(followable);
            followMenuItem.setToolTipText(followable
                    ? "Poll the open local file for newly-appended records and auto-scroll"
                    : "This source cannot follow (rolled sets and non-file containers do not tail)");
        }
        if (followButton != null) followButton.setEnabled(followable);
        updateLifecycleMenu();
        completeRecoveryLog(opId, null);
        if (pendingSampleWalk && (DemoAssets.log().toString().equals(location)
                || DemoAssets.journeyLog().toString().equals(location))) {
            boolean playTour = pendingSampleTour;
            pendingSampleWalk = false;
            pendingSampleTour = false;
            SwingUtilities.invokeLater(() -> finishSampleWalk(playTour));
        }
    }

    /**
     * M34.1 — a source that declares its own graph offers it. It YIELDS to anything a person or agent
     * opened (GraphSource's precedence, which is M35.3's asymmetry: intent beats convenience), so a
     * chosen graph is never silently displaced by one that merely arrived with the log.
     */
    private void offerSourceGraph(LogStore loaded) {
        if (loaded.sourceGraphNote() != null) {
            // review M34 F2: the reader TRIED and failed. Recorded by the store since slice 3, read by
            // nobody until now — so an unreachable registry looked exactly like a source with no graph.
            status.setText(status.getText() + "  ·  ⚠ " + loaded.sourceGraphNote());
        }
        loaded.sourceGraph().ifPresent(g -> {
            if (topologyPanel.loadFromSource(g)) {
                status.setText(status.getText() + "  ·  graph supplied by the source ("
                        + g.nodes().size() + " nodes, " + g.provenance().name().toLowerCase(
                                java.util.Locale.ROOT) + ")");
                judgeOpenedGraph();
                updateLifecycleMenu();
            } else {
                // review N1: the offer was DECLINED because an opened graph holds the slot. The
                // precedence is right, but saying nothing means the app knows something the user
                // does not — that a second, possibly better-matched graph came with this log and
                // was passed over. D-A2 asks which graph is shown; this says which was not.
                declinedSourceGraph = g.nodes().size() + " nodes, "
                        + g.provenance().name().toLowerCase(java.util.Locale.ROOT);
                status.setText(status.getText() + "  ·  the source also offered a graph ("
                        + declinedSourceGraph + ") — yours was kept");
            }
        });
    }

    /**
     * The request that opened the log in force (review F1). Set when a load LANDS and read only by
     * the follow timer, so it re-introduces none of R1's race: nothing consumes it mid-load.
     */
    private OpenRequest currentRequest = OpenRequest.HUMAN;

    /** A source graph this log offered that an OPENED graph outranked, or null (review N1). */
    private String declinedSourceGraph;

    /** How many records to sample when deciding whether a loaded graph still applies (M35.2). */
    private static final int PAIRING_SAMPLE = 500;

    /**
     * M35.2 — a graph loaded for the PREVIOUS log must not silently survive into this one.
     *
     * <p>Sampled rather than exhaustive: a full scan is what {@code coverage} is for, and this runs on
     * every open. The first {@value #PAIRING_SAMPLE} records name the recurring nodes of any real
     * run, and the verdict carries its counts so a caller can see what was actually compared.
     */
    /**
     * M35.4 — the .graphml files under the source roots, ranked against the open log. On demand
     * only: a walk of a monorepo is not something to do on every {@code context} call, and a
     * ranking nobody asked for is a recommendation nobody can see the cost of.
     */
    private telamin.fluxtion.audit.analyser.analyser.topology.GraphmlDiscovery.Result discoverGraphs0() {
        // M68.1 re-review R2: tell discovery what the ids were drawn from, so its candidates' pairings carry
        // the same scope as the frame's and the session's — one verdict, one scope, every surface (and, round 3
        // O-c, one sampling method)
        LoggedSample sample = sampleLoggedIds(store);
        return telamin.fluxtion.audit.analyser.analyser.topology.GraphmlDiscovery.scan(
                config.sourceRoots, sample.ids(), store == null ? -1 : sample.scanned(),
                store == null ? -1 : sample.total());
    }

    /**
     * The human half of M35.4 — list the candidates and let the user pick. A dialog, deliberately:
     * the whole point of the slice is that nothing is chosen automatically, and a menu item that
     * silently loaded the best match would be the convenience that reintroduces the defect.
     */
    private void chooseDiscoveredGraph() {
        var result = discoverGraphs0();
        if (result.candidates().isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    UiText.inert(config.sourceRoots.isEmpty()
                            ? "No source roots are configured — add one in Settings, or use "
                                    + "Sources \u25b8 Open GraphML\u2026"
                            : "No .graphml found under the configured source roots."
                                    + (result.notes().isEmpty() ? ""
                                            : "\n\n" + String.join("\n", result.notes()))),
                    "Find GraphML", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        Object[] options = UiText.inert(result.candidates().stream()      // SF-2: paths on disk, as a combo's cells
                .map(telamin.fluxtion.audit.analyser.analyser.topology.GraphmlDiscovery.Candidate::describe)
                .toArray(String[]::new));
        Object picked = JOptionPane.showInputDialog(this,
                UiText.inert((store == null ? "No log is open, so these are unranked.\n\n"
                        : "Ranked against the open log \u2014 best fit first.\n\n")
                        + String.join("\n", result.copyGroups().stream().map(g -> g.describe()).toList())
                        + "\nPick a topology to open:"),
                "Find GraphML in source roots", JOptionPane.QUESTION_MESSAGE, null,
                options, options[0]);
        if (picked == null) return;                       // offered, declined — nothing loaded
        for (var c : result.candidates()) {
            if (UiText.inert(c.describe()).equals(picked)) {
                topologyPanel.load(c.file());
                judgeOpenedGraph();
                updateLifecycleMenu();
                if (sideTabs != null) sideTabs.setSelectedComponent(topologyPanel);
                return;
            }
        }
    }

    /** The loaded graph judged against a log — one comparison, used by both open directions. */
    /**
     * Round 3, O-c: the ONE place the pairing sample is drawn. The frame's pairing, discovery's candidates and the
     * session's observation each used to run their own first-{@value #PAIRING_SAMPLE}-records loop, so nothing
     * stopped them drifting apart; they now all call this, and a sampled parity test holds them to one verdict.
     */
    /** UPS-1: {@code withheld} sampled records had their node logs withheld; the ids are what was read (finding 3). */
    private record LoggedSample(java.util.Set<String> ids, int scanned, int total, java.util.List<String> levels,
                                int withheld) { }

    private static LoggedSample sampleLoggedIds(LogStore log) {
        java.util.Set<String> logged = new java.util.LinkedHashSet<>();
        java.util.List<String> levels = new java.util.ArrayList<>();
        if (log == null) return new LoggedSample(logged, 0, 0, levels, 0);
        int total = log.size();
        int scan = Math.min(total, PAIRING_SAMPLE);
        int withheld = 0;
        for (int row = 0; row < scan; row++) {
            var record = log.record(row);
            levels.add(record.level());
            if (record.brokenAtLine() > 0) withheld++;
            for (var nodeLog : record.nodeLogs()) logged.add(nodeLog.instanceId());
        }
        return new LoggedSample(logged, scan, total, levels, withheld);
    }

    /**
     * M35.3 — a graph the user OPENED is judged but never closed. The asymmetry with
     * {@link #repairLoadedGraph} is the point: when a log arrives, a mismatched graph is RESIDUE
     * from the previous investigation and closing it is the safe default; when a graph arrives, it
     * is INTENT — someone asked for this processor — so a mismatch is announced and left alone.
     * Announce-never-forbid applies where there is intent to respect.
     *
     * @return the verdict, or null when there is nothing to compare
     */
    private telamin.fluxtion.audit.analyser.analyser.topology.GraphPairing judgeOpenedGraph() {
        if (store == null || !topologyPanel.hasGraph()) {
            publishPairing();
            return null;
        }
        // M44.4b: the SESSION's verdict. GraphOpened was posted by the panel's hook when the graph loaded; every caller
        // is a menu or socket entrance, outside any operation, so it has already run and the snapshot is current. The
        // frame used to compute the same pairing again here, from the same sample — the duplicate D-E2 forbids.
        var pairing = session().snapshot().publishedPairing();
        publishPairing();
        if (pairing == null) return null;
        // INTEG-R10: this method no longer writes the status bar. The graph line used to be set here while the log line
        // was set from the snapshot, so after `open {log, graphml}` whichever ran last stayed. The statusLine node now
        // decides which line is in force, and renderLogEvidence composes it (graphStatusLine) — one writer.
        return pairing;
    }

    /**
     * M35.6 — push the verdict onto the Topology panel, where it stays. Called wherever
     * the session snapshot changes (M44.4c), so the panel and {@code context} can never disagree.
     */
    static final String NO_LOG_PAIRING_NOTE = "no log open — this graph is not compared with any run: nothing here is "
            + "shown as matched or executed";

    private void publishPairing() {
        // M44.4c: rendered from the snapshot, whole. The pairing, its qualifications, the log size and the filter they
        // are read against all come from ONE completed operation, so the note cannot mix a verdict with another
        // moment's staleness.
        var snap = sessionSnapshot();
        var published = snap.publishedPairing();
        if (topologyPanel.hasGraph() && store == null && !loadInFlight) {
            // edit-loop spec §I1: a graph opened with no log is the design-first tour's first step. Silence
            // there read as "nothing wrong"; say plainly that nothing was compared, matched or executed.
            topologyPanel.setPairingNote(NO_LOG_PAIRING_NOTE);
        } else if (!topologyPanel.hasGraph() || published == null) {
            topologyPanel.setPairingNote(null);
        } else {
            var held = snap.qualifications();
            topologyPanel.setPairingNote(held == null ? published.note()
                    : held.panelNote(published, snap.total(), snap.filterKey()));
        }
        refreshProjectPanel();                                        // M37 D-L4: the verdict is a row
    }

    /**
     * The persistent pairing note, in the three states the verdict can actually be in (M68.1, D-E1/D-E2).
     * "fits this log" used to cover all of them, including a graph kept against a log with no node output
     * and a graph kept on a partial match — neither of which the comparison showed to fit.
     */

    // File observations only: no automatic selection or session transition follows a copy comparison.
    private telamin.fluxtion.audit.analyser.analyser.topology.ProcessorTopology comparedGraph;
    private Map<String, Object> copyComparison = Map.of();

    private Map<String, Object> graphCopyComparison() {
        return comparedGraph == topologyPanel.fullTopology() ? copyComparison
                : Map.of("state", "unavailable", "note", "no file-copy comparison for this graph");
    }

    private void compareGraphCopies(Path file) {
        var loaded = topologyPanel.fullTopology();
        comparedGraph = loaded;
        java.util.List<String> roots = new java.util.ArrayList<>(config.sourceRoots);
        String parent = file.toAbsolutePath().normalize().getParent().toString();
        if (!roots.contains(parent)) roots.add(parent);
        var searchRoots = List.copyOf(roots);
        copyComparison = Map.of("state", "pending", "roots", searchRoots);
        topologyPanel.setCopyComparisonNote("Checking graph copies in configured roots and opened directory…");
        Background.run(() -> telamin.fluxtion.audit.analyser.analyser.topology.GraphmlDiscovery
                .compareOpened(file, loaded, searchRoots), result -> {
            // A late filesystem observation must not qualify a different graph, even at the same path.
            if (topologyPanel.fullTopology() != loaded) return;
            var groups = result.copyGroups().stream().filter(g -> g.copies().stream().anyMatch(c ->
                    c.file().toAbsolutePath().normalize().equals(file.toAbsolutePath().normalize()))).toList();
            copyComparison = Map.of("state", "complete", "roots", searchRoots,
                    "groups", groups.stream().map(g -> g.toMap()).toList(),
                    "truncated", result.truncated(), "warnings", result.notes());
            String note = groups.isEmpty() ? "No other graph copy found in scanned roots"
                    : String.join("; ", groups.stream().map(g -> "Graph copies " + g.agreement()
                        + " (" + g.copies().size() + ") — see context or Find GraphML for file details").toList());
            if (result.truncated() || !result.notes().isEmpty()) note += " — scan incomplete; see discovery warnings";
            topologyPanel.setCopyComparisonNote(note);
        }, error -> {
            if (topologyPanel.fullTopology() != loaded) return;
            copyComparison = Map.of("state", "unavailable", "note", "graph-copy scan failed: " + error.getMessage());
            topologyPanel.setCopyComparisonNote("Graph-copy comparison unavailable");
        });
    }

    /**
     * M44.4c: the session's decided state. The frame keeps no verdict of its own — not the pairing (M44.4b), not the
     * comparisons that qualify it, not which pair they are bound to — and reads this instead. Before the driver exists,
     * nothing has been decided, which is what {@link telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot#EMPTY} says.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot sessionSnapshot() {
        var driver = session;
        return driver == null ? telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot.EMPTY : driver.snapshot();
    }

    /** Round 4, Q5b: the identity of the filter in force, so a filtered comparison knows when it stopped being current. */
    private String filterKeyNow() {
        return filter == null ? null : telamin.fluxtion.audit.analyser.analyser.report.FilterSnapshot.of(filter).toString();
    }

    /**
     * M44.4b: a Follow append is reported to the session as it lands — one fact per poll that added records. The
     * session re-scopes its own verdict, and the snapshot listener publishes it. This replaces two round-3/4 workarounds:
     * the frame re-judging its OWN copy of the pairing on every append, and the session being refreshed lazily from
     * the socket thread with invokeAndWait. The audit cost that forced the second (O-i) is met by retaining re-scopes in
     * a ring of their own (SessionAuditSink), not by keeping the session uninformed.
     */
    /**
     * M68.5: Follow's verdict about the file, reported to the session only when it CHANGES — an unchanged verdict on
     * every idle poll is the non-change that cost transition records twice already in M44.4.
     */
    private void reportIdentityToSession(telamin.fluxtion.audit.analyser.analyser.parse.FollowIdentity identity) {
        if (session == null || identity == null) return;
        var snap = sessionSnapshot();
        // APPEND and UNCHANGED alternate on every append-then-idle pair of polls, and mean the same thing to the
        // session: the same file, every byte already read verified. Reporting them apart would post two facts per
        // append. So the session hears one state for both, and a fact only when THAT changes.
        boolean verified = identity.verdict() == telamin.fluxtion.audit.analyser.analyser.parse.FollowIdentity.Verdict.APPEND
                || identity.verdict() == telamin.fluxtion.audit.analyser.analyser.parse.FollowIdentity.Verdict.UNCHANGED;
        String verdict = verified ? "VERIFIED" : identity.verdict().name();
        String reason = verified ? "the same file; every byte already read is verified unchanged" : identity.reason();
        if (verdict.equals(snap.logIdentity()) && reason.equals(snap.logIdentityReason())) return;
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogIdentityObserved(sessionLogGeneration, verdict, reason));
        if (identity.verdict() == telamin.fluxtion.audit.analyser.analyser.parse.FollowIdentity.Verdict.UNVERIFIED) {
            status.setText("⚠ " + displayName(followPath) + ": " + identity.reason());
        }
    }

    /**
     * M68.5: observe the open log's file now (any thread), and report a CHANGE to the session and the status line on the
     * EDT. Returns what was observed, so the caller can refuse or label what it was about to serve.
     */
    private telamin.fluxtion.audit.analyser.analyser.parse.ReadThroughIdentity observeReadIdentity() {
        var s = store;
        if (s == null || following()) return null;
        var identity = s.readThroughIdentity();
        if (identity != null) {
            long generation = sessionLogGeneration;
            javax.swing.SwingUtilities.invokeLater(() -> {
                var snap = sessionSnapshot();
                if (session == null || generation != snap.logGeneration()) return;       // a newer log since
                String verdict = identity.verdict().name();
                if (verdict.equals(snap.logIdentity()) && identity.reason().equals(snap.logIdentityReason())) return;
                session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogIdentityObserved(generation, verdict, identity.reason()));
                status.setText("⚠ " + displayName(logDisplayLocation) + ": " + identity.reason());
            });
        }
        return identity;
    }

    /** The generation whose store a completed load installed — the precondition for performing its scan. */
    private long installedEvidenceGeneration = -1;
    /** The generation of the scan the processor asked for and the adapter has not yet performed, or -1. */
    private long requestedScanGeneration = -1;

    /**
     * M44.5: the effect's precondition, and nothing more. A scan is performed only against the store of the generation
     * it names. Under Follow that store is installed, so the scan runs on the next EDT turn, after the poll; for a
     * just-opened generation the store is installed at the END of onLoaded, which performs it there. Whether the
     * evidence was stale was logEvidence's decision — this only waits until the effect can be carried out.
     */
    private void scanWhenInstalled(long generation) {
        requestedScanGeneration = generation;
        if (installedEvidenceGeneration == generation) javax.swing.SwingUtilities.invokeLater(this::performRequestedScan);
    }

    private void performRequestedScan() {
        long generation = requestedScanGeneration;
        if (generation < 0 || generation != installedEvidenceGeneration) return;
        requestedScanGeneration = -1;
        scanLogEvidence(generation);
    }

    /**
     * M44.5: PERFORM the scan the processor asked for, and report the results as facts. It decides nothing: whether the
     * evidence was stale was logEvidence's decision, and a result for a generation that is no longer open is refused
     * there. Here it is only skipped when the log it was asked about is already gone.
     */
    private void scanLogEvidence(long generation) {
        var s = store;
        if (session == null || s == null || sessionSnapshot().logGeneration() != generation) return;
        var findings = telamin.fluxtion.audit.analyser.analyser.parse.ProducerDiagnostics.of(s.index(), s::rawText,
                s.sourceDiagnostics(), s.completenessDiagnostics(), s.completenessIsNote(), s.pendingFrameText(),
                s.emptyLogClaim());
        var order = telamin.fluxtion.audit.analyser.analyser.parse.TimeOrderValidator.validate(s);   // with its cross-file part
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProducerFindingsObserved(generation, findings));
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.TimeOrderObserved(generation, order));
    }

    private void reportAppendToSession() {
        if (session == null || store == null) return;
        refreshLoggedNodeSample();
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogAppended(sessionLogGeneration, loggedNodeSample,
                loggedSampleScanned, store.size(), observedAuditLevel(), loggedSampleWithheld));
    }

    /**
     * M44.4b/c: the snapshot changed, so render it. The driver calls this only when something differs, on the EDT,
     * outside any operation. There is nothing to decide here — which comparisons still describe the pairing is the
     * session's {@code pairingQualifier}, bound by log generation and graph revision.
     */
    private void onSessionSnapshot(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        publishPairing();
        // M68.5, the review's "table not suspended": the table states the session's file-identity verdict, from here
        tablePanel.setIdentityNote(LogTablePanel.identityBannerText(next.logIdentity(), next.logIdentityReason()));
        // M68.7 (owner, Q4): the charts and the detail pane state the same verdict, from the same snapshot
        graphTabs.setIdentityNote(GraphTabs.identityBannerText(next.logIdentity(), next.logIdentityReason()));
        detailPanel.setIdentityNote(DetailPanel.identityBannerText(next.logIdentity(), next.logIdentityReason()));
        renderFollow(next);                      // M44.5: Follow's controls and its poll timer
        renderWalkStrip(next.walkPlayback());    // M69: the walk's strip, as walkPlayback decided it
        if (walksPanel != null) walksPanel.render(next.walkPlayback());
        renderLogEvidence(next);                 // M44.5: the log's line, tooltip, Reports tab and time-order report
        renderRecordsView(next);                 // what the Records view shows and hides, as recordsView measured it
        renderAssistant(next);                   // OA-1: the assistant, as assistantLoop decided it
        projectOutputsPanel.render(next.projectOutputs());
        profileBanner.render(next.profileOnDisk());   // #177: the changed-on-disk banner, from the snapshot
        releaseUnusedBundleCopies(next);
        renderBundleProvenance(next);            // #76: whether this session is received evidence, and which bundle
    }

    /**
     * The provenance last rendered — the edge, so the title and the Project panel are touched only when it
     * changes. The title cannot be set from {@code applyProjectSettings}: that runs while the profile is being
     * applied, and {@code openBundle} does not settle until the {@code ProfileApplied} fact comes back, so the
     * title set there would be a frame too early and would never be corrected.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.BundleProvenance bundleRendered =
            telamin.fluxtion.audit.analyser.analyser.session.BundleProvenance.NONE;

    /** Whether the start page's bundle progress blurb has been cleared for the bundle in force. */
    private boolean bundleFeedbackCleared;

    private void renderBundleProvenance(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        // "Verified <id>. The audit log is loading." is PROGRESS. Once the log is open the Project panel
        // carries identity, working copy and limits for the whole session, so the blurb is a stale
        // duplicate left sitting under "What would you like to work on" (reported in use, 2026-09-30).
        if (!next.bundle().fromBundle()) {
            bundleFeedbackCleared = false;
        } else if (next.logOpen() && !bundleFeedbackCleared) {
            bundleFeedbackCleared = true;
            if (startPanel != null) startPanel.showOperationFeedback(null);
        }
        if (next.bundle().equals(bundleRendered)) return;
        bundleRendered = next.bundle();
        setTitleForProject();
        refreshProjectPanel();
    }

    /** M44.5: Follow is the session's state (OpenLog). Read off the EDT too, which the volatile snapshot allows. */
    private boolean following() {
        return sessionSnapshot().following();
    }

    /** Whether the poll timer was last rendered running — its edge, so a test's hand-stopped timer is left alone. */
    private boolean followTimerRendered;

    /**
     * M44.5: render Follow from the snapshot. The toggles show the session's state, and the timer polls while Follow is
     * on and no operation is in flight — so a rotation's or a live re-read's reopen pauses it and its landing resumes
     * it, which three hand-placed stop/restart calls used to do.
     */
    private void renderFollow(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        renderFollowControls(next.following());
        boolean run = next.following() && !next.pending();
        if (run == followTimerRendered) return;
        followTimerRendered = run;
        if (followTimer == null) followTimer = new Timer(FOLLOW_POLL_MS, e -> pollFollow());
        if (run) followTimer.restart(); else followTimer.stop();
    }

    private void renderFollowControls(boolean on) {
        if (followButton != null && followButton.isSelected() != on) followButton.setSelected(on);
        if (followMenuItem != null && followMenuItem.isSelected() != on) followMenuItem.setSelected(on);
    }

    /** The log line last rendered, and for which generation — a line is set only when what it says changed. */
    private String renderedLogLine;
    private long renderedLogGeneration = -1;
    /** The snapshot the log's evidence was last rendered from — compared, never read as state. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot renderedEvidence;
    /** The generation whose time-order report a PERSON asked to see at load (review F5: never a socket caller). */
    private long timeOrderDialogGeneration = -1;

    /**
     * M44.5: the ONE composer of the log's status line, its tooltip and the Reports tab's findings, rendered from the
     * snapshot. Before M44.5 the load and every Follow tick composed their own lines, and they drifted: the Follow line
     * dropped provenance and the time-order warning (W2), and records appended under Follow were never validated (W1).
     *
     * <p>It renders only once logEvidence's scan of the open log has landed, and sets the line only when what the line
     * says has changed — so an idle tick, or any snapshot about something else, never overwrites an explanation someone
     * is still reading (R12-2).
     */
    private void renderLogEvidence(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        var s = store;
        if (s == null) {
            renderedLogLine = null;
            renderedEvidence = null;
            status.setToolTipText(null);
            return;
        }
        var findings = next.producerFindings();
        var order = next.timeOrder();
        // INTEG-R10: WHICH line is in force is the statusLine node's decision. WAITING — the scan of this generation has
        // not landed, so the findings held would be the previous revision's — states nothing yet.
        var decided = next.statusLine().subject();
        if (decided != telamin.fluxtion.audit.analyser.analyser.session.StatusLineState.Subject.LOG
                && decided != telamin.fluxtion.audit.analyser.analyser.session.StatusLineState.Subject.LOG_AND_GRAPH) return;
        if (findings == null || order == null || next.logGeneration() != sessionLogGeneration) return;
        // the graph line states the CURRENT verdict: while an open is in flight the one held is about the previous pair
        if (decided == telamin.fluxtion.audit.analyser.analyser.session.StatusLineState.Subject.LOG_AND_GRAPH
                && next.publishedPairing() == null) return;
        // The line states the revision the SESSION knows. A Follow poll grows the store before it reports the append,
        // and any snapshot published in between (its identity check, say) would otherwise pair the store's new rows
        // with the session's previous evidence; the report that follows renders the line.
        if (next.total() != s.size()) return;
        if (next.logGeneration() != renderedLogGeneration) {
            renderedLogGeneration = next.logGeneration();
            renderedLogLine = null;
        }
        String name = displayName(logDisplayLocation);
        String line = decided == telamin.fluxtion.audit.analyser.analyser.session.StatusLineState.Subject.LOG_AND_GRAPH
                // review M34 F5: "you opened it deliberately" is false for a graph the SOURCE supplied — nobody opened
                // it. It is kept because it arrived with this log and is the source's own claim.
                ? graphStatusLine(next.total(), topologyPanel.graphLabel(), next.publishedPairing(),
                        topologyPanel.graphSource() == telamin.fluxtion.audit.analyser.analyser.topology.GraphSource.OPENED,
                        orderWarning(order), producerWarning(findings))
                : statusLine(next.following(), next.total(), rangeOf(s),
                        next.provenance() != null ? next.provenance() + "  (" + name + ")" : name,
                        s.streamEnd().isKnownComplete(), orderWarning(order), producerWarning(findings), trailingPendingNote());
        if (next.followReadFailure() != null) line += "  ·  ⚠ Follow read failed: " + next.followReadFailure();
        // M68.5: a log reopened because its file was replaced says so on its line; the reason is the session's (OpenLog)
        if ("REOPENED".equals(next.logIdentity())) line += "  ·  ⚠ " + next.logIdentityReason();
        if (!line.equals(renderedLogLine)) {
            renderedLogLine = line;
            status.setText(line);
        }
        // the full sentence, where there is room for it — the status bar has none
        status.setToolTipText(findings.isClean() ? null : UiText.tooltip(String.join("\n\n", findings.messages())));
        boolean findingsMoved = renderedEvidence == null || renderedEvidence.producerFindings() != findings;
        renderedEvidence = next;
        if (findingsMoved && reportsPanel != null) reportsPanel.refresh();   // D-MA0c: the tab states THIS log's findings
        if (timeOrderDialogGeneration == next.logGeneration()) {
            timeOrderDialogGeneration = -1;
            // D-R3: the report is shown, never buried — once, at load, with the evidence lines, and only to a person
            // who asked for this log. Queued, so the modal never runs inside the snapshot's publication.
            if (!order.isClean()) {
                java.util.List<String> lines = order.summarise();
                modals.later(() -> JOptionPane.showMessageDialog(this, UiText.inert(String.join("\n", lines)),
                        "Time-order report", JOptionPane.WARNING_MESSAGE));
            }
        }
    }


    /**
     * Turn follow/tail mode on or off. M44.5: Follow is the session's state — this reports the toggle, and the snapshot
     * listener renders the toggles and the timer. A refused toggle re-renders the controls from the state in force.
     */
    private void setFollowing(boolean on) {
        if (on && (store == null || !store.supportsFollow() || followPath == null)) {
            status.setText("Follow is available for heap-loaded local files (below the memory threshold).");
            on = false;
        }
        boolean entering = on && !following();
        if (session != null) {
            session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FollowToggled(sessionLogGeneration, on));
        }
        renderFollowControls(following());
        if (entering && store.trailingRecordsIncluded() > 0) {
            // A live read has different framing from a snapshot. Reopen through the session gate, so old async work
            // and record-bound views cannot leak into the new live index. Follow continues into the reopened log.
            openFile(Path.of(followPath), OpenRequest.reload(currentRequest, currentRequest.provenance()));
        }
    }

    private String trailingPendingNote() {
        int pending = store == null ? 0 : store.trailingRecordsPending();
        if (pending > 0) return " · " + pending + " trailing record" + (pending == 1 ? "" : "s") + " pending";
        int included = store == null ? 0 : store.trailingRecordsIncluded();
        return included > 0 ? " · EOF record included (no closing separator; completeness unknown)" : "";
    }

    /** One tail poll: append any newly-completed records, or reload if the file was rotated/truncated. */
    private void pollFollow() {
        if (!following() || store == null || followPath == null) return;
        int before = store.size();
        int added;
        try {
            var observed = telamin.fluxtion.audit.analyser.analyser.core.FileObservation.capture(Path.of(followPath));
            added = store.appendFrom(Path.of(followPath));
            if (added > 0) { observedLogStore = store; logObservations = List.of(observed); }
            reportIdentityToSession(store.followIdentity());   // M68.5: before anything the poll adds is published
        } catch (java.io.IOException ex) {
            reportIdentityToSession(store.followIdentity());   // a failed poll also retires the session's earlier verification
            // Second re-review O2: the store has already retired its verdict and recorded the damage, and every
            // surface must hear of it. M44.5: the session is told what the read found, and logEvidence decides whether
            // that is news — a repeated identical failure is not (third re-review O-B), so it costs no rescan.
            reportContentToSession(rootMessage(ex));
            return;
        }
        if (added < 0) {                 // shrank / rotated → reload; the open in flight pauses the timer (renderFollow)
            var identity = store.followIdentity();
            if (identity != null && identity.verdict()
                    == telamin.fluxtion.audit.analyser.analyser.parse.FollowIdentity.Verdict.REPLACEMENT) {
                // M68.5 (D-E6): announced BEFORE anything further is served. The reopen is a new log generation, so
                // every verdict about the old content retires with it; the reopened log carries this reason.
                status.setText("⚠ " + displayName(followPath) + " was replaced on disk — " + identity.reason()
                        + " — reopening it as a new log; nothing shown from the old content is current");
            }
            // review F1: carry WHO ASKED, not just what was declared — a rotation's audience is
            // whoever was there for the open that started it
            // M38.3: re-declare what the OPENER declared, not what the project supplied — the environment is
            // matched again on reload, so its provenance keeps its "project environment" source
            openFile(Path.of(followPath), OpenRequest.reload(currentRequest, currentRequest.provenance()));
            return;
        }
        // Round five A-2: a marker arriving on its own adds NO rows, and the tick used to return here —
        // so `context.streamEnd` said "missing_records" to an agent while the person watching the file
        // was shown nothing at all. The completeness state is re-read on every tick and the human
        // surfaces are refreshed when it moves, whether or not any record came with it.
        // M44.5: MA's refresh rule (the stream end or the rows moved, a repeated failure skipped) and M68.3's (the
        // pending frame grew) are logEvidence's now, applied to what this tick reports. R12-2: an idle tick reports an
        // unchanged content, so nothing is re-rendered and an explanation someone is reading stays on the bar.
        if (added == 0) {
            reportContentToSession(null);
            return;
        }
        if (tableModel != null) tableModel.rowsAppended(before);
        // Round 3, N1: an append is a new log revision. The sample (while under PAIRING_SAMPLE records), the
        // session's own pairing and the published pairing all move with it, and every qualification is re-read
        // at the new size — which is what marks a whole-log verdict about the old revision as stale.
        reportAppendToSession();                   // M44.4b: the session re-scopes; its snapshot republishes
        Long mx = store.maxLogTime();
        if (mx != null) timeSlider.extendAbsMax(mx);
        timeSlider.setHistogram(buildHistogram(store, 160));
        onFilterChanged();
        graphTabs.onRecordsAppended();   // M65 D-F1: open charts re-extract; the echo above no longer moves them (D-F8)
        tablePanel.scrollToLast();
        reportContentToSession(null);              // W1: appended records are validated and scanned like a load's
    }

    /**
     * M44.5: tell the session what this Follow tick found about the log's CONTENT. It decides nothing: whether that
     * moved, and so whether the findings and the time order are stale, is logEvidence's decision.
     */
    private void reportContentToSession(String readFailure) {
        if (session == null || store == null) return;
        String pending = store.pendingFrameText();
        var end = store.streamEnd();
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogContentObserved(sessionLogGeneration, store.size(),
                pending == null ? 0 : pending.length(), streamEndKey(end), store.sourceDiagnostics().size(), readFailure));
    }

    /**
     * What a stream end REPORTS, as the content signature compares it. Round six S-2: comparing only the state missed a
     * verdict that gained a failing run while staying UNKNOWN, so the runs are part of it. Round five A-2: a marker adds
     * no record, so the state is too. Kept pure so it is testable headless.
     */
    static String streamEndKey(telamin.fluxtion.audit.analyser.analyser.parse.StreamEnd end) {
        return end.state() + ":" + end.runs();
    }

    /** A log's time range as the status line states it, or the words for a log that carries no timestamps. */
    private static String rangeOf(LogStore s) {
        return s.minLogTime() == null ? "no timestamps"
                : TimeFormat.utc(s.minLogTime()) + " → " + TimeFormat.utc(s.maxLogTime()) + " UTC";
    }

    /** The time-order warning as the status line states it — empty for an ordered log. */
    static String orderWarning(telamin.fluxtion.audit.analyser.analyser.parse.TimeOrderReport order) {
        return order == null || order.isClean() ? ""
                : "  ·  ⚠ time-order violations (" + order.violations().size() + ") — ask 'context' or see the load report";
    }

    /** The producer warning as the status line states it. */
    static String producerWarning(telamin.fluxtion.audit.analyser.analyser.parse.ProducerDiagnostics findings) {
        // Round five A-5: a COMPLETENESS_NOTE states a limit — "each file says it is whole, and that says
        // nothing about the set" — and must not wear a warning glyph. It still reaches the tooltip and
        // `context`; it simply is not a fault.
        if (findings == null) return "";
        return findings.firstWarning()
                // M68.3: a framing finding is a SUSPICION, and the label on the bar says so like the message does
                .map(f -> "  ·  ⚠ " + (f.kind() == telamin.fluxtion.audit.analyser.analyser.parse.ProducerDiagnostics.Kind.UNSEPARATED
                                ? "suspected missing record separators"
                                // UPS-1: says what happened, in words, rather than the enum's name
                                : f.kind() == telamin.fluxtion.audit.analyser.analyser.parse.ProducerDiagnostics.Kind.BROKEN_VALUE
                                ? "a value broke its record"
                                : f.kind().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' '))
                        + " — ask 'context', or hover")
                .orElse("");
    }

    /** Record-density buckets across the log-time range, for the slider histogram. */
    private static int[] buildHistogram(LogStore store, int buckets) {
        Long min = store.minLogTime(), max = store.maxLogTime();
        if (min == null || max == null || max <= min) return new int[0];
        int[] h = new int[buckets];
        double span = max - min;
        for (int i = 0; i < store.size(); i++) {
            Long lt = store.index().logTime(i);
            if (lt == null) continue;
            int b = (int) ((lt - min) / span * (buckets - 1));
            if (b >= 0 && b < buckets) h[b]++;
        }
        return h;
    }

    /** Reflect the slider's current window span/position onto the pan scrollbar. */
    private void syncWindowScroll() {
        syncingWindow = true;
        try {
            int extent = Math.max(1, Math.min(1000, (int) Math.round(1000 * timeSlider.windowSpanFraction())));
            int value = (int) Math.round(timeSlider.windowStartFraction() * (1000 - extent));
            windowScroll.setValues(value, extent, 0, 1000);
            windowScroll.setEnabled(timeSlider.isWindowed());
            windowScroll.setBlockIncrement(Math.max(1, extent));
            windowScroll.setUnitIncrement(Math.max(1, extent / 4));
        } finally {
            syncingWindow = false;
        }
    }

    /** A selectable outer-window length for the time slider. */
    private record WindowSpan(String label, long millis) {
        static final WindowSpan[] ALL_OPTIONS = {
                new WindowSpan("All", -1),
                new WindowSpan("1 week", 7L * 24 * 3_600_000),
                new WindowSpan("1 day", 24L * 3_600_000),
                new WindowSpan("6 hours", 6L * 3_600_000),
                new WindowSpan("1 hour", 3_600_000L),
                new WindowSpan("30 min", 30L * 60_000),
                new WindowSpan("15 min", 15L * 60_000),
                new WindowSpan("5 min", 5L * 60_000),
                new WindowSpan("1 min", 60_000L),
        };

        @Override public String toString() { return label; }
    }

    /**
     * What `context` says about the file's completeness — {@code spec-audit-stream-end.md} D-E3.
     *
     * <p><b>{@code recordsRead} is always the FILE's count.</b> Re-review found the diagnostic sentence
     * reporting one run's numbers as the whole file's, and this map had the same defect, unfixed, on the
     * surface that matters more: a person reads the sentence and may notice it is odd, while an agent
     * reads this and calculates with it. For a two-run file whose first run declared 3 over 2 records,
     * this said {@code recordsRead: 2} about a file holding 4.
     *
     * <p>So a verdict about one run of several puts ITS numbers inside {@code run}, where they are
     * labelled, and the top level keeps only what is true of the file. A single-run file has no
     * {@code run} key, because the file is the run and a nested duplicate would be noise.
     */
    /**
     * What `context` says about completeness — rendered by the one thing that renders it.
     *
     * <p>This used to build the map here and leave the sentence to be built somewhere else, which is how
     * the two surfaces disagreed five times across three review rounds. Both now come from
     * {@link telamin.fluxtion.audit.analyser.analyser.parse.StreamEndReport}, so a number cannot appear
     * in one and not the other, or appear in both under different scopes.
     */
    static Map<String, Object> streamEndFacts(
            telamin.fluxtion.audit.analyser.analyser.parse.StreamEnd end, int logRecords) {
        return telamin.fluxtion.audit.analyser.analyser.parse.StreamEndReport.facts(end, logRecords);
    }

    /**
     * The status-bar line, assembled where a test can read it.
     *
     * <p><b>Why this is not inline any more.</b> The "complete" note (D-E3) was computed into a local
     * variable and never concatenated into the text, so the one human surface {@code context}'s own
     * comment named did not exist. The fix was one word long; re-review then pointed out under rule 8
     * that nothing would catch it coming back, because rule 4 keeps Swing out of the headless suite.
     * Extracting the ASSEMBLY rather than the decision is what closes it: a test that only checked
     * "should the note appear?" would still pass with the note dropped on the floor again, which is
     * precisely the defect that happened. This method touches no Swing, so it costs the suite nothing.
     */
    static String statusLine(boolean following, int records, String range, String location, boolean knownComplete,
                             String orderWarning, String producerWarning, String pendingNote) {
        // D-E3: a positive claim is worth showing; silence is not, because every existing file is silent.
        String wholeNote = knownComplete ? "  ·  complete" : "";
        // M44.5 (W2): one composer, so the Follow line carries what the load line does — the provenance in the
        // location, the time-order warning — instead of a second assembly that silently dropped both
        String head = following
                ? "Following " + location + " · " + records + " records · " + range
                : records + " records · " + range + " · " + location;
        return head + wholeNote + orderWarning + producerWarning + pendingNote;
    }

    /**
     * INTEG-R10: the graph line, composed in one place from the snapshot (renderLogEvidence is its only caller). UPS-1:
     * it carries the log's warnings — a graph line that dropped them read clean while the findings stayed in
     * {@code context} and the tooltip.
     */
    static String graphStatusLine(int records, String graphName,
                                  telamin.fluxtion.audit.analyser.analyser.topology.GraphPairing pairing, boolean opened,
                                  String orderWarning, String producerWarning) {
        String verdict = pairing.applies()
                ? " · " + pairing.reason()
                : "  ·  ⚠ " + pairing.reason() + (opened
                        ? " — kept, you opened it deliberately"
                        : " — kept, the source supplied it with this log");
        return records + " records · graph " + graphName + verdict + orderWarning
                + producerWarning;   // the graph line keeps the log's warnings
    }

    private static String displayName(String location) {
        int slash = Math.max(location.lastIndexOf('/'), location.lastIndexOf('\\'));
        return slash >= 0 ? location.substring(slash + 1) : location;
    }

    /** Candidate EventProcessors: configured FQNs + those discovered in the strategy package. */
    private List<String> candidateProcessors() {
        Set<String> set = new LinkedHashSet<>(config.eventProcessorFqns);
        if (config.selectedEventProcessor != null && !config.selectedEventProcessor.isBlank()) {
            set.add(config.selectedEventProcessor);
        }
        set.addAll(SourceService.discover(sourceService.resolver(), STRATEGY_PKG));
        return new ArrayList<>(set);
    }

    /** Scans a sample of records for node instanceIds and picks the best-covering processor. */
    private void inferAndPopulateSource() {
        final LogStore s = store;
        if (s == null) return;
        Background.run(
                () -> {
                    Set<String> ids = new LinkedHashSet<>();
                    int k = Math.min(s.size(), INFER_SCAN_LIMIT);
                    for (int i = 0; i < k; i++) {
                        for (NodeLog nl : s.record(i).nodeLogs()) ids.add(nl.instanceId());
                    }
                    List<String> candidates = candidateProcessors();
                    String inferred = SourceService.infer(sourceService.resolver(), candidates, ids,
                            config.selectedEventProcessor);
                    return new String[]{inferred, String.join("\n", candidates)};
                },
                result -> {
                    String inferred = result[0];
                    List<String> candidates = result[1].isEmpty() ? List.of() : List.of(result[1].split("\n"));
                    sourceService.select(inferred);
                    config.selectedEventProcessor = inferred;
                    if (inferred != null && !config.eventProcessorFqns.contains(inferred)) {
                        config.eventProcessorFqns.add(inferred);
                    }
                    sourcePanel.setProcessors(candidates, inferred);
                    topologyPanel.setEmbeddedProcessors(candidates, inferred);
                    sourcePanel.showSelectedProcessor();
                    topologyPanel.revalidateEmbeddedSource();
                    saveConfigQuietly();
                    refreshProjectPanel();                            // M37: "selected" just changed
                },
                err -> { /* source inference is best-effort */ });
    }

    /**
     * Whether no config file existed when this frame was constructed. Captured THEN, because
     * {@code --rest} saves the config in the constructor (it persists the transport setting) and would
     * otherwise make the first run look like a second one by the time the splash timer asks — the
     * first bench run found exactly that: the note below never printed.
     */
    private boolean firstRunAtStart;

    /**
     * First run. <b>No dialog, for anybody</b> — but a process that asked for {@code --rest} is told
     * where its socket is.
     *
     * <p>Two changes met here, from opposite directions, and both were fixing the same thing. M19.7
     * suppressed the modal for {@code --rest} because a PROCESS cannot answer a Settings dialog, so an
     * agent on a fresh machine never finished starting — M35.7's species one step earlier, in the
     * startup path. M36 removed the modal outright: it announced "No configuration was found", which
     * reports the ordinary condition of a first launch as a fault; it demanded source roots and an API
     * key from someone who had not yet seen a single record; and it was a modal on exactly the surface
     * D-S1 says must have nothing to dismiss, because {@link StartPanel} — the start page — IS the
     * first run now.
     *
     * <p>So the modal is gone for the human too, and what M19.7 added stays: under {@code --rest} the
     * endpoint file is named on stdout, which is the one thing an agent actually needed from this
     * method. Keeping only the narrower fix would have left the human case still gated; keeping only
     * the wider one would have dropped the note the loop bench asserts. Settings is on the Project menu
     * and one click from the start page's footer, for when there is a reason to want it.
     */
    public void showFirstRunSettingsIfNeeded() {
        if (!firstRunAtStart) return;
        if (Boolean.getBoolean(telamin.fluxtion.audit.analyser.Main.REST_PROPERTY)) {
            // M19.7 (review N2): nobody is at the screen — say where the socket is instead
            System.out.println("[analyser] first run, started with --rest: no configuration yet and no "
                    + "Settings dialog (nobody is at the screen). The REST endpoint is published in "
                    + telamin.fluxtion.audit.analyser.analyser.net.RestEndpointFile.wellKnown().path()
                    + "; source roots and processors can be set over it (source_root, open {processor}).");
        }
        // and no dialog for a human either — the start page is the first run (M36 D-S1)
    }

    /**
     * A graph was created/edited/closed (any path — the UI or the {@code graph} verb both mutate the
     * same panels). Persist now, to the right tier: sync → global write (project tier shielded by the
     * session's snapshot) → debounced project write. B-M20-3.
     */
    /**
     * Owner decision 2026-10-18: whether a chart called {@code name} exists now, open or saved — read on the event thread
     * (the tabs and the saved list live there). From another thread it waits briefly, and an answer it cannot get reads
     * as "exists", so the call is asked rather than pre-allowed. A stale "free" cannot replace anything either: the server
     * runs a call admitted that way as a create ({@code McpTools.hostedConstrained}).
     */
    boolean chartExistsNow(String name) {
        if (SwingUtilities.isEventDispatchThread()) return graphTabs.hasDefinition(name);
        var task = new java.util.concurrent.FutureTask<>(() -> graphTabs.hasDefinition(name));
        SwingUtilities.invokeLater(task);
        try {
            return task.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            return true;
        }
    }

    private void onGraphsEdited() {
        saveConfigQuietly();                       // syncs the open tabs first (see saveConfigQuietly)
        if (project != null) project.requestSave();
        refreshProjectPanel();
    }

    /**
     * Offer to anchor a freshly opened bundle to a source tree. Non-modal and on a later event: this runs
     * while the session is performing an effect, and a modal dialog here would hold the event thread for as
     * long as the person took to read it.
     */
    private void offerToAnchorSource(String bundleSource) {
        SwingUtilities.invokeLater(() -> {
            int answer = JOptionPane.showConfirmDialog(this,
                    "This evidence bundle carries no source code — a bundle never does, because capture\n"
                            + "removes every source path. Its graph names the classes, so pointing the analyser\n"
                            + "at your own copy makes the code behind these records readable.\n\n"
                            + "The tree you choose is remembered for this bundle and restored next time.\n\n"
                            + "Set a source root now?",
                    "No source root for this bundle", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
            if (answer == JOptionPane.YES_OPTION) {
                ConfigPanel.show(this, config, this::onConfigChanged, this::readerSummaries, "Source roots",
                        settingsStartDir());
            } else {
                status.setText("No source root set for this bundle — Project panel ▸ Bundle has no source tree.");
            }
        });
    }

    /**
     * Where a Settings folder chooser should open. For an evidence bundle that is the folder holding the
     * {@code .fexp} — NOT the project root, which for a bundle is a disposable working copy under
     * {@code ~/.fluxtion-analyser/bundles} and is the last place anyone wants to browse from.
     */
    private Path settingsStartDir() {
        var bundle = sessionSnapshot().bundle();
        if (bundle.fromBundle() && bundle.source() != null) {
            Path holding = Path.of(bundle.source()).getParent();
            if (holding != null && Files.isDirectory(holding)) return holding;
        }
        if (project.hasProject() && project.activeFile() != null) {
            Path analyser = project.activeFile().getParent();
            Path root = analyser == null ? null : analyser.getParent();
            if (root != null && Files.isDirectory(root)) return root;
        }
        return null;
    }

    /** The exchange directory a project declares, or null. */
    private Path projectBundleDir() {
        var exchange = telamin.fluxtion.audit.analyser.analyser.config.ExchangeDir.of(config);
        if (exchange.dir() == null || exchange.dir().isBlank()) return null;
        Path dir = Path.of(exchange.dir());
        return Files.isDirectory(dir) ? dir : null;
    }

    /**
     * Every {@code .fexp} in the exchange directory and one level below — and <b>never inside a capture's
     * working folder</b>. A capture writes into a {@code .capture-…} folder beside the bundles, creates and
     * deletes {@code .settings} inside it as it goes, and removes the whole folder when it finishes; nothing
     * in there is evidence anyone can open. Walking it was also a race the event thread could not survive:
     * {@code Files.walk} throws {@link java.io.UncheckedIOException} — not {@code IOException}, so the catch
     * below never saw it — the moment an entry it has already listed is gone, and a {@code context} call
     * issued while a capture was in flight died on the event thread (CI 2026-09-30, mutation shard 0, and
     * about one run in three locally). Not entering the folder removes both the cost and the race; the
     * tolerant catch is the belt for anything else that vanishes under a live directory.
     */
    private static List<Path> bundlesUnder(Path dir) {
        return bundlesUnder(dir, null); // human discovery retains the person's chosen directory
    }

    private static boolean bundlePathWithin(Path path, Path root) {
        try { return root == null || path.toRealPath().startsWith(root); }
        catch (java.io.IOException | SecurityException missing) { return false; }
    }

    private static List<Path> bundlesUnder(Path dir, Path root) {
        List<Path> found = new java.util.ArrayList<>();
        try (var top = Files.list(dir)) {
            for (Path p : top.sorted().toList()) {
                if (p.getFileName().toString().startsWith(".capture-")) continue;
                if (!bundlePathWithin(p, root)) continue;
                if (p.getFileName().toString().endsWith(".fexp") && Files.isRegularFile(p)) {
                    found.add(p);
                } else if (Files.isDirectory(p)) {
                    try (var inner = Files.list(p)) {
                        inner.filter(f -> f.getFileName().toString().endsWith(".fexp"))
                                .filter(f -> bundlePathWithin(f, root))
                                .filter(Files::isRegularFile).sorted().forEach(found::add);
                    }
                }
            }
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            return found;                 // what was found so far, never an exception on the event thread
        }
        return found;
    }

    /** List only the open project's effective exchange directory, never the machine fallback. */
    private void bundlesInProject(Map<String, Object> bundles) {
        if (!project.hasProject()) return;
        var exchange = telamin.fluxtion.audit.analyser.analyser.config.ExchangeDir.of(config);
        if (!exchange.fromProject()) return;
        Path root;
        try { root = telamin.fluxtion.audit.analyser.analyser.config.ExchangeDir.projectRoot(config).toRealPath(); }
        catch (java.io.IOException | SecurityException unavailable) { return; }
        Path dir = projectBundleDir();
        if (dir == null) return;
        bundles.put("inProjectDir", dir.toString());
        bundles.put("inProjectDirTier", "project");
        List<Map<String, Object>> found = new java.util.ArrayList<>();
        for (Path f : bundlesUnder(dir, root)) {
            Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("path", f.toString());
            one.put("name", dir.relativize(f).toString());
            try { one.put("bytes", Files.size(f)); }
            catch (java.io.IOException ignored) { /* a concurrent removal omits its size */ }
            found.add(one);
        }
        bundles.put("inProject", found);
        bundles.put("inProjectNote", "Every .fexp in this project's exchange directory and one level below, "
                + "excluding capture working folders. Open one with open {bundle}; its identity and notes "
                + "then appear in project.bundle.");
    }

    /** Re-render the start page's two recent lists from config — the one place that does it. */
    private void refreshStartRecents() {
        if (startPanel == null) return;
        startPanel.setRecentProjects(config.recentProjects);
        startPanel.setRecentBundles(config.recentBundles);
    }

    /**
     * Remove one source root, from the Project panel's own row. The panel is where a root you did not
     * expect is actually SEEN; before this the only remedy was Settings, where you had to find it again
     * by eye among a dozen (asked for in use, 2026-09-30).
     *
     * @return whether it was there to remove
     */
    boolean removeSourceRoot(String path) {
        if (path == null || !config.sourceRoots.remove(path)) return false;
        onConfigChanged();          // the funnel: persists, re-reads source, and reports the new roots
        sayToStatus("Removed source root " + path);
        return true;
    }

    /**
     * Show one processor's source, leaving the ACTIVE processor alone.
     *
     * <p>The Project panel's Open used to reach "the Source tab", which shows whichever processor is
     * selected — so six rows had one button six times over (found in use, 2026-09-30). It goes through
     * the java spotlight, which is the app's existing way of putting a named class on screen.
     */
    private void openProcessorSource(String fqn) {
        if (fqn == null || fqn.isBlank()) return;
        if (sourceService.sourceForFqn(fqn).isEmpty()) {
            sayToStatus("No source for " + fqn + " under the configured roots — add one in Settings ▸ Source roots");
            return;
        }
        prepareJavaSpotlightHere(Map.of("target", "source:java:" + fqn), () -> { })
                .thenAccept(result -> SwingUtilities.invokeLater(() -> {
                    if (!result.ok()) sayToStatus(result.error());
                }));
    }

    /**
     * Drop a processor from the project's declared list. The ACTIVE one is never silently dropped:
     * removing it would leave the project pointing at a class it no longer declares.
     */
    private void removeProcessor(String fqn) {
        if (fqn == null || fqn.isBlank()) return;
        if (fqn.equals(config.selectedEventProcessor)) {
            sayToStatus("Set another processor active before removing " + fqn + " — it is the active one");
            return;
        }
        if (!config.eventProcessorFqns.remove(fqn)) {
            sayToStatus(fqn + " is not one of this project's declared processors");
            return;
        }
        onConfigChanged();          // the funnel: persists and re-reads
        refreshProjectPanel();
        sayToStatus("Removed event processor " + fqn);
    }

    private void onConfigChanged() {
        onConfigChanged(false);
    }

    /** @param fromTransition true when this is a transition's rendering half, not a person's edit. */
    private void onConfigChanged(boolean fromTransition) {
        // REPORT, do not decide. bundleAnchor decides whether these roots are a bundle's answer; the
        // frame's part is to say what it sees, and to stay silent during a transition's rendering half
        // because the settings in hand then are the ones being swapped away, not a person's choice.
        if (!fromTransition && session != null) {
            session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                    .SourceRootsObserved(List.copyOf(config.sourceRoots)));
            // M74 review finding 4: report what the machine now says about Claude Code; localAgentSession decides
            // whether a running session still has the consent and posture it was started under
            if (localAgentAdapter != null) {
                session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentConsentChanged(
                        localAgentConsent()));
            }
            postStartAvailability();                 // M74 P2 (OD-74.23): what can answer on the start page, now
            // M74 UX: and the assistant profile in force, which follows the switches a Settings save may have changed
            session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantProfileObserved(
                    telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.inForce(config)));
        }
        sourceService.configure(effectiveSourceRoots(), config.selectedEventProcessor,
                config.mavenRepos, config.searchMavenRepos);
        Background.run(() -> { sourceService.warmMavenIndex(); return null; }, r -> { }, err -> { });
        sourcePanel.setProcessors(candidateProcessors(), config.selectedEventProcessor);
        topologyPanel.setEmbeddedProcessors(candidateProcessors(), config.selectedEventProcessor);
        sourcePanel.showSelectedProcessor();
        topologyPanel.revalidateEmbeddedSource();
        searchField.setHistory(config.searchHistory);   // reflect cleared/updated history
        if (reportsPanel != null) reportsPanel.refresh();   // reports are project-tier state too
        if (walksPanel != null) walksPanel.refresh();       // M69: and walks, stored like them
        rebuildRecentMenu();
        reportRestSwitch();   // review B5: a change to the REST toggle is a fact; actionListener decides
        saveConfigQuietly();
        // M20.2 auto-persist. Deliberately here and nowhere else: this funnel is what `source_root` and
        // `open {processor}` already go through, so scripted edits persist without a second code path.
        // Hanging this off dialog-close would silently lose every verb-driven change.
        if (project != null && !startingUp) project.requestSave();
        refreshProjectPanel();                                        // M37: roots and processors may have changed
        rebuildAnalysesMenu();                                        // M38.4: the profile may have gained one
    }

    // ---- settings export / import (M15) ---------------------------------------------------------

    private void exportSettings() {
        syncOpenGraphsIntoConfig();   // so exported graphs match what's on screen, not the last save
        new ExportSettingsDialog(this, config).setVisible(true);
    }

    private void importSettings() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Import settings");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(
                "Shared settings (*.fluxtion-settings)", "fluxtion-settings"));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.io.File file = fc.getSelectedFile();

        String text;
        try {
            text = java.nio.file.Files.readString(file.toPath());
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, UiText.inert("Could not read the file: " + rootMessage(ex)),
                    "Import settings", JOptionPane.WARNING_MESSAGE);
            return;
        }

        var share = new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare();
        telamin.fluxtion.audit.analyser.analyser.config.SettingsShare.ImportPlan plan;
        try {
            syncOpenGraphsIntoConfig();   // diff/merge graphs against what's actually open
            // resolve any bundle-relative source roots — against the project root when the file is a
            // canonical .analyser/ profile, its own directory otherwise (M19.2, M35.10)
            plan = share.preview(text, config, telamin.fluxtion.audit.analyser.analyser.config
                    .ProjectProfile.baseDirFor(file.toPath()));
        } catch (telamin.fluxtion.audit.analyser.analyser.config.SettingsShare.IncompatibleVersionException ex) {
            JOptionPane.showMessageDialog(this, UiText.inert(ex.getMessage()), "Import settings", JOptionPane.WARNING_MESSAGE);
            return;
        } catch (RuntimeException ex) {
            JOptionPane.showMessageDialog(this, UiText.inert("That doesn't look like a settings file: " + rootMessage(ex)),
                    "Import settings", JOptionPane.WARNING_MESSAGE);
            return;
        }

        if (plan.present().isEmpty()) {
            JOptionPane.showMessageDialog(this, UiText.inert(("The file contains no shareable settings. "
                            + ImportSettingsDialog.machineOnlyText(plan)).trim()),
                    "Import settings", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        // M20.2: make the two intents explicit rather than letting one verb mean both. Merge is the
        // share-a-setup flow and stays additive; open-as-project REPLACES the project-scoped settings
        // and makes this file the active project. Conflating them is what made switching projects pile
        // one setup on top of the last.
        String[] options = {"Merge (share)", "Open as project (replace)", "Cancel"};
        int intent = JOptionPane.showOptionDialog(this,
                "Merge adds these settings to what you have now.\n\n"
                + "Open as project replaces your source roots, Maven repos, event processors, graphs\n"
                + "and hidden columns with this file's, and makes it the active project.",
                "Import settings", JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE,
                null, options, options[0]);
        if (intent == 1) {
            requestProject(file.toPath(), telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.EXPLICIT_SWITCH, "import-dialog");
            return;
        }
        if (intent != 0) return;   // cancelled, or the dialog was closed

        var selected = ImportSettingsDialog.show(this, plan, file.getName());
        if (selected == null || selected.isEmpty()) return;   // cancelled or nothing chosen

        try {
            share.apply(plan, selected, config);
        } catch (IllegalArgumentException ambiguous) {
            JOptionPane.showMessageDialog(this, UiText.inert(ambiguous.getMessage()), "Import settings", JOptionPane.WARNING_MESSAGE);
            return;
        }
        applyImportedConfig();
        status.setText("Imported settings from " + file.getName());
    }

    /**
     * Capture the open graph tabs into {@code config.savedGraphs} (so a merge sees current state).
     *
     * <p>38ecc7f3: this MERGES. It used to clear the list and refill it from the open tabs, which made the
     * profile's saved-chart list a mirror of what was open — so closing a tab silently deleted the chart's
     * definition, notes and all. A chart that is no longer a tab is now kept and marked closed; only an
     * explicit Delete removes it (see {@code GraphTabs.deleteCurrent}). Order follows the existing profile
     * so charts do not shuffle on every save, with newly created ones appended.
     */
    private void syncOpenGraphsIntoConfig() {
        if (store == null || graphTabs.definitionRefusal() != null) return; // withheld definitions are not empty user edits
        // f6e8d7e0: the rule itself lives in SavedGraphMerge, where a test can reach it. Written inline here
        // it was unreachable — MainFrame is not headless-constructible — and reverting it to its old
        // destructive form left the entire suite green.
        var merged = telamin.fluxtion.audit.analyser.analyser.config.SavedGraphMerge.merge(
                config.savedGraphs, graphTabs.specs());
        config.savedGraphs.clear();
        config.savedGraphs.addAll(merged);
    }

    /** Refresh every affected surface after an import merged into {@code config}. */
    private void applyImportedConfig() {
        // Incoming definitions must reach the views before a save can snapshot the old tabs over them.
        if (store != null) restoreGraphDefinitions(List.copyOf(config.savedGraphs));
        tablePanel.setVisibleColumns(new java.util.HashSet<>(config.hiddenColumns));
        reportWalkChanges();   // review PR57 R6: an import replaces walks by name, and the session must be told
        onConfigChanged();
    }

    private void onFilterChanged() {
        // round 4, Q5b: a changed filter makes a filtered comparison stale. M44.4c: the session is told, and the snapshot
        // listener repaints if that changes what the note says. Only a CHANGE is a fact: this method also runs on every
        // Follow append, and posting an unchanged key there wrote two transition records per append (set 3, caught by
        // the O-i frame test). Compared against the session's own key, so the frame keeps no copy of it.
        String key = filterKeyNow();
        if (session != null && !java.util.Objects.equals(key, sessionSnapshot().filterKey())) {
            session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ViewFilterChanged(
                    key, ActionExecutor.assistantOrigin()));
        }
        tablePanel.reFilter();
        // "showing N of M" is NOT composed here (rule 9): recordsView measures the view when the key moves and the
        // snapshot listener renders it (renderRecordsView). M35.1's lesson stands there: no log, no count.
        // a report's evidence is LIVE (D-I3): the view banner, the filter offer and the table rows
        // must move with the filter, not wait for a reselect
        if (reportsPanel != null) reportsPanel.rerender();
    }

    /**
     * PERFORM recordsView's measurement: count the installed view of the generation it names and report the counts as
     * the effect's answer. It decides nothing — when the view is stale was the node's decision — and answers null counts
     * when it has no installed view of that generation (a load still in progress, or a log since closed).
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result measureRecordsView(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.MeasureRecordsViewEffect e) {
        var s = store;
        var f = filter;
        var counts = s == null || f == null || recordsViewGeneration != e.generation() ? null
                : telamin.fluxtion.audit.analyser.analyser.filter.RecordsViewCounts.measure(
                        s.index(), f, flaggedOnly, flaggedRows::contains, searchRef(f.text()));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RecordsViewMeasured(
                e.opId(), e.generation(), counts);
    }

    /** The search text's FactRefs reference: the same one while the text is unchanged, so a re-measure moves nothing. */
    private long searchRef(String text) {
        if (text == null || text.isEmpty()) return 0;
        if (text.equals(factRefs.get(searchRefHeld))) return searchRefHeld;
        searchRefHeld = factRefs.put(text);
        return searchRefHeld;
    }

    /** See {@link #searchRef}. */
    private long searchRefHeld;

    /**
     * Render what the Records view shows and hides, as recordsView measured it — the one home of every surface that
     * states it: the Time range header's "showing N of M", the Records title, the hidden line, the empty table, the
     * Event types toggle and checklist, Record detail's empty hint, and the Search box (B2: a text filter an assistant
     * set through the action socket or MCP is shown to the person in the box, not only applied).
     */
    private void renderRecordsView(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        var rv = next.logOpen() ? next.recordsView() : null;
        // the search text, by the reference the fact carries (an assistant may have set it: spec §4.1); null when the
        // reference no longer resolves, in which case the box is left as it is rather than cleared
        String text = rv == null ? "" : rv.searching() ? factRefs.get(rv.textRef()) : "";
        showingLabel.setText(RecordsViewWords.showing(rv));
        if (tableArea != null) {
            String title = RecordsViewWords.title(rv);
            tableArea.setBorder(UiTheme.section(UiText.inert(title)));   // our words and numbers, made inert all the same
            String hidden = RecordsViewWords.hiddenSentence(rv, text);
            tableArea.getAccessibleContext().setAccessibleName(title);
            tableArea.getAccessibleContext().setAccessibleDescription(hidden.isEmpty() ? null : hidden);
        }
        hiddenLine.render(rv, text);
        tablePanel.renderRecordsView(rv, text);
        eventFilterPanel.render(rv);
        renderEventTypesToggle(rv);
        detailPanel.setFilterHidesEverything(rv != null && rv.allHidden());
        // The box is written only when the snapshot's text MOVES, never merely because it differs: a person typing
        // ahead of the debounce has a box that differs from the filter in force, and an unrelated snapshot (a Follow
        // append) must not overwrite what they are typing.
        if (text != null && !text.equals(searchRendered)) {
            searchRendered = text;
            if (!searchField.getText().trim().equals(text)) searchField.setText(text);
        }
        if (tableArea != null) { tableArea.revalidate(); tableArea.repaint(); }
    }

    /**
     * {@code context.hidden}: what each active filter hides, from the snapshot's records-view counts — null before the
     * open log's view is measured. A record can fail more than one filter, so the per-filter counts can add up to more
     * than {@code count}. The search text is already {@code context.filter.text}; it is not repeated here.
     */
    private static Map<String, Object> contextHidden(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot snap) {
        var rv = snap.logOpen() ? snap.recordsView() : null;
        if (rv == null) return null;
        Map<String, Object> hidden = new java.util.LinkedHashMap<>();
        hidden.put("count", rv.total() - rv.shown());
        List<Map<String, Object>> by = new ArrayList<>();
        if (rv.typesFiltered() && rv.hiddenByTypes() > 0) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("filter", "eventTypes");
            m.put("hides", rv.hiddenByTypes());
            m.put("excludedTypes", rv.types().stream().filter(t -> !t.selected())
                    .map(telamin.fluxtion.audit.analyser.analyser.filter.RecordsViewCounts.TypeCount::type).toList());
            by.add(m);
        }
        if (rv.searching() && rv.hiddenByText() > 0) by.add(new java.util.LinkedHashMap<>(Map.of("filter", "text", "hides", rv.hiddenByText())));
        if (rv.timeBounded() && rv.hiddenByTime() > 0) by.add(new java.util.LinkedHashMap<>(Map.of("filter", "timeRange", "hides", rv.hiddenByTime())));
        if (rv.flaggedOnly() && rv.hiddenByFlags() > 0) by.add(new java.util.LinkedHashMap<>(Map.of("filter", "flaggedOnly", "hides", rv.hiddenByFlags())));
        hidden.put("byFilter", by);
        return hidden;
    }

    /** The Event types toggle: ▾/▸ for whether the list shows, and the selection badge whether it shows or not (B1). */
    private void renderEventTypesToggle(telamin.fluxtion.audit.analyser.analyser.filter.RecordsViewCounts rv) {
        boolean shown = eventFilterPanel.isVisible();
        eventTypesToggle.setText(RecordsViewWords.typesToggle(shown));
        String badge = RecordsViewWords.typesBadge(rv);
        eventTypesToggle.setIcon(badge == null ? null : new RecordsFilterBar.Badge(badge, eventTypesToggle.getFont()));
        String name = RecordsViewWords.typesToggleName(rv, shown);
        eventTypesToggle.getAccessibleContext().setAccessibleName(name);
        eventTypesToggle.setToolTipText(UiText.tooltip(name + " — show or hide the event-type checklist that filters these records"));
    }

    /** An undo from the hidden line or the empty table: lift that one filter. The counts that follow are the session's. */
    private void undoRecordsFilter(RecordsViewWords.Kind kind) {
        if (filter == null) return;
        switch (kind) {
            case TYPES -> filter.setDimensions(null);
            case TEXT -> filter.setText("");
            case TIME -> filter.setTimeRange(null, null);
            case FLAGGED -> setFlaggedOnly(false);
        }
    }

    /**
     * Offer the project a freshly-opened log sits in.
     *
     * <p>Asked once per log per session and never for a project that is already open — the policy lives
     * in {@link telamin.fluxtion.audit.analyser.analyser.config.ProjectAutoDetect} so it can be tested
     * without a dialog. Deliberately a question rather than an action: loading a project replaces your
     * source roots and graphs, which is not something to do to someone because they opened a file.
     */
    private void maybeOfferProject(boolean fromSocket) {
        // the flag belongs to THIS open and is captured once by the caller, so a human chooser after
        // an agent open cannot inherit "do not ask" — and no second consumer can find it spent.

        Path log = logLocalPath == null ? null : Path.of(logLocalPath);
        Path offer = projectDetect.offerFor(log, project.activeFile());
        pendingProjectOffer = offer;
        if (offer == null) {
            return;
        }
        if (fromSocket) {
            // M35.7 — never block a socket-driven open on a human. The offer becomes DATA: it rides
            // the open echo and sits in `context`, so the agent (and the human reading over its
            // shoulder) know a project is available without the app freezing behind a dialog.
            status.setText(status.getText() + "  ·  project available: "
                    + telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(offer));
            return;
        }
        Path root = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(offer);
        String name = root == null ? offer.toString() : root.getFileName().toString();
        int answer = JOptionPane.showConfirmDialog(this,
                UiText.inert("This log sits inside the project \"" + name + "\", which has analyser settings.\n\n"
                + "Load them? Your source roots, Maven repos, event processors, graphs and hidden\n"
                + "columns will be replaced by that project\u2019s."),
                "Load this project?", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        pendingProjectOffer = null;          // review F3: asked and answered either way — no longer an offer
        if (answer != JOptionPane.YES_OPTION) {
            projectDetect.decline(log);      // asked and answered; do not ask again for this log
            return;
        }
        // M35.5's exception, and the only one: here the project is being adopted BECAUSE this log was
        // opened. Ending the session would close the log that just arrived. The exception is now CARRIED
        // as a transition kind rather than passed as an unnamed false — see TransitionKind.
        requestProject(offer, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.ADOPT_FOR_OPEN_LOG, "log-offer");
    }

    // ---- projects (M20.2) --------------------------------------------------------------------

    private JMenuItem openProjectItem() {
        JMenuItem item = new JMenuItem("Open project…");
        item.setToolTipText("Switch source roots, event processors, Maven repos, graphs and columns to "
                            + "another project. Replaces them — it does not merge.");
        item.addActionListener(e -> chooseAndOpenProject());
        return item;
    }

    private JMenuItem newProjectItem() {
        JMenuItem item = new JMenuItem("New project…");
        item.setToolTipText("Create a project profile and optionally adopt discovered source roots, skills and GraphML");
        item.addActionListener(e -> chooseAndCreateProject());
        return item;
    }

    private JMenuItem newProjectFromTemplateItem() {
        JMenuItem item = new JMenuItem("New project from template…");
        item.setToolTipText("Choose an onboarding starter from the live playground catalogue, download it safely and open its project profile");
        item.addActionListener(e -> chooseTemplateProject());
        return item;
    }

    /**
     * Project ▸ New project from template… — Option 2: the person's intent, as ONE fact; {@code starterProject} decides
     * every step from here (catalogue, picker, defaults, form, download, skills, discovery, the combined review, the open,
     * the design, the GraphML watch), the same chain a proposal's starter item takes (OneDispatchModelTest pins it).
     */
    private void chooseTemplateProject() {
        status.setText("Loading the playground template catalogue…");
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterMenuRequested(
                ++starterMenuRequest));
    }

    /** Pick a project directory rather than the profile file — the file name is always the same. */
    private void chooseAndOpenProject() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Open project");
        fc.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        // A profile lives in <project>/.analyser/, and the chooser hides dotted directories by
        // default -- so the file dialog could not reach the very file it was asking for, and a project
        // could only be opened by picking its ROOT and hoping (reported in use, 2026-09-30).
        fc.setFileHidingEnabled(false);
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(
                "Project settings (*.fluxtion-settings)", "fluxtion-settings"));
        fc.setCurrentDirectory(settingsStartDir() == null ? null : settingsStartDir().toFile());
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File chosen = fc.getSelectedFile();
        Path file = chosen.isDirectory()
                ? telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(chosen.toPath())
                : chosen.toPath();
        requestProject(file, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.EXPLICIT_SWITCH, "menu");
    }

    private void chooseAndCreateProject() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("New project — choose the project directory");
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        createProjectAt(fc.getSelectedFile().toPath());
    }

    /**
     * <i>Project ▸ New project…</i> (and a template without a profile) — M73 §4. The frame OBSERVES and the session
     * DECIDES: an existing project is the node's refusal, rendered as the "Open it instead?" question
     * ({@code OfferOpenExistingEffect}) before any offer is shown; otherwise the offer dialog, then one
     * {@code OpenProjectRequested(CREATE)} carrying the facts and the selection, performed by the one create effect.
     * A person is never gated by the assistant switch nor by the assistant-only path refusals.
     */
    private void createProjectAt(Path selectedRoot) {
        Path root = CreateProjectObservation.realDir(selectedRoot);
        Path file = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(root);
        var facts = CreateProjectObservation.facts(root, null, config);
        if (facts.profileExists() || !facts.directory()) {
            // the node refuses, before any offer is shown: for an existing project its refusal for a person is the
            // open-instead question; for a folder that does not exist, a warning in the person's own words (review m2)
            requestProject(file, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.CREATE, "new-project", true,
                    new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CreateRequest(facts, null));
            return;
        }
        NewProjectDiscovery.Offer offer = NewProjectDiscovery.discover(root);
        NewProjectDiscovery.Selection selection = NewProjectOfferDialog.show(this, offer);
        if (selection == null) return;       // the offer is a question; Cancel creates and adopts nothing
        // Observed AGAIN, at submit: a profile (or a dangling profile link) that appeared while the dialog was open
        // is refused rather than written through. The offer judged is the one the person saw.
        var request = new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CreateRequest(
                CreateProjectObservation.facts(root, offer, config),
                CreateProjectObservation.fromMenu(offer, selection, root));
        if (!requestProject(file, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.CREATE, "new-project", true, request)
                || sessionCreated == null) {
            return;
        }
        Object guide = sessionCreated.get("referenceGuide");
        if (guide instanceof String g && (g.startsWith("FAILED") || g.equals("EXISTS"))) {
            JOptionPane.showMessageDialog(this, UiText.inert(g.equals("EXISTS")
                            ? telamin.fluxtion.audit.analyser.analyser.config.ReferenceSet.FILE_NAME + " already exists — left untouched."
                            : g.substring("FAILED: ".length())),
                    "New project", JOptionPane.WARNING_MESSAGE);
        }
        // the graph radio, unchanged (spec §4): a UI open after the transition, never persisted
        if (selection.graph() != null) {
            topologyPanel.load(selection.graph());
            judgeOpenedGraph();
            updateLifecycleMenu();
            if (sideTabs != null) sideTabs.setSelectedComponent(topologyPanel);
            status.setText(status.getText() + " and opened " + selection.graph().getFileName());
        }
    }

    private void saveProjectAs() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Save project as — choose the new project directory");
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        try {
            Path forked = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile
                    .pathFor(fc.getSelectedFile().toPath());
            project.saveAs(forked);
            // A fork adopts the new profile as active, which is a switch — and M35.5 applies to it for
            // exactly the reason it applies to any other: the settings the log was being read through
            // are now a different file's.
            requestProject(forked, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.FORK, "save-as");
        } catch (java.io.IOException ex) {
            JOptionPane.showMessageDialog(this, UiText.inert("Could not write the project: " + ex.getMessage()),
                    "Save project as", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void closeProject() {
        requestProject(project.activeFile(), telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.CLOSE, "menu");
    }

    // ---- M44 slice 1: session transitions are DECIDED by a Fluxtion processor -------------------

    /**
     * The session transition processor and its driver. Created lazily because it must not exist before
     * the fields its adapter performs against ({@code project}, {@code store}, {@code topologyPanel}).
     */
    /** Volatile since M44.4b: the socket thread reads the snapshot through it. */
    private volatile telamin.fluxtion.audit.analyser.analyser.session.SessionDriver session;

    /**
     * Whether the request in flight came from a person. It is <b>rendering</b>, not policy: the
     * processor decides that a warning is warranted and what it says, and this decides whether that
     * lands in a dialog or is handed back to a socket caller who cannot answer one (M35.7).
     *
     * <p><b>It belongs to the OPERATION whose effects are executing, never to the session</b> (review
     * R3-B1: a human log arrival left it true, and the next socket {@code close} showed a modal). It is a
     * mutable field with declarations at selected entrances, not a type-enforced operation context (R4-F2),
     * so the list is stated exactly: a project transition declares from its {@code interactive} argument; a
     * log arrival from its {@link OpenRequest}; the socket verbs {@code close}, {@code openGraphml} and
     * {@code selectProcessor} declare {@code false} on entry ({@code openLogs} and {@code discoverGraphs} raise
     * no warning and declare nothing); the resource-menu close/reset listeners, Sources ▸ Open GraphML, a file drop and
     * the Recent-GraphML helper declare {@code true} — at the entrance, never inside the shared
     * {@code closeLog}/{@code closeGraph}, which session effects and socket verbs also call.
     */
    private boolean sessionInteractive = true;

    /** What the transition in flight actually closed, with paths — the socket echo reads it. */
    private final Map<String, Object> sessionClosed = new java.util.LinkedHashMap<>();

    /** The warning text of the transition in flight, or null. Non-null means it did not proceed. */
    private String sessionProblem;

    /**
     * What the create in flight actually wrote and adopted (M73), recorded by the effect performer — the echo reads
     * it, as it reads {@link #sessionClosed}. Null when no create was performed.
     */
    private Map<String, Object> sessionCreated;

    private telamin.fluxtion.audit.analyser.analyser.session.SessionDriver session() {
        if (session == null) {
            session = new telamin.fluxtion.audit.analyser.analyser.session.SessionDriver(
                    this::performSessionEffect);
            // The processor starts knowing nothing. A graph can already be on screen (the start page's demo, a
            // command-line graph), so it is told — as a fact, like every other graph change. A LOG cannot be: every
            // load lands through the LogOpened result, which builds the driver first.
            session.onSnapshot(this::onSessionSnapshot);
            if (topologyPanel.hasGraph()) session.post(graphFact());
            postStartupFacts();
        }
        return session;
    }

    /**
     * <b>The one entrance to a project transition.</b> Every surface — menu, recent list, template,
     * import dialog, log-offer adoption, socket — arrives here and states its
     * {@link telamin.fluxtion.audit.analyser.analyser.session.TransitionKind}. Nothing infers intent
     * from which surface asked, because two surfaces in the same state need opposite answers.
     *
     * @return true when the transition proceeded
     */
    private boolean requestProject(Path file,
                                   telamin.fluxtion.audit.analyser.analyser.session.TransitionKind kind,
                                   String source, boolean interactive) {
        return requestProject(file, kind, source, interactive, null);
    }

    /** As above, with what a {@code CREATE} observed and chose (M73) — null for every other kind. */
    private boolean requestProject(Path file,
                                   telamin.fluxtion.audit.analyser.analyser.session.TransitionKind kind,
                                   String source, boolean interactive,
                                   telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CreateRequest create) {
        return requestProject(file, kind, source, interactive, create, 0);
    }

    private boolean requestProject(Path file,
                                   telamin.fluxtion.audit.analyser.analyser.session.TransitionKind kind,
                                   String source, boolean interactive,
                                   telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CreateRequest create,
                                   long starterRequest) {
        // F1 (#198 review): leaving the open project is admitted HERE, before anything is requested — so before the
        // processor closes the log and graph or a bundle is unpacked. ProjectSession decides (Leave); a held leave
        // keeps the project, its log, its graph and its edits, and the person is asked what to do with the edits.
        if (project != null && project.hasProject() && file != null && (kind == telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.CLOSE
                || !file.toAbsolutePath().normalize().equals(project.activeFile().toAbsolutePath().normalize()))) {
            var left = project.leave();
            if (!left.mayLeave()) {
                sessionProblem = left.reason();
                offerHeldLeave(left.reason(), interactive
                        ? () -> requestProject(file, kind, source, true, create, starterRequest) : null);
                return false;
            }
        }
        if (recovery != null) recovery.capture();
        sessionInteractive = interactive;
        sessionClosed.clear();
        sessionProblem = null;
        sessionCreated = null;
        var driver = session();
        long opId = driver.nextOpId();
        driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                .OpenProjectRequested(opId, file.toString(), kind, source, ActionExecutor.assistantOrigin(),
                        new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectAudience(
                                interactive ? telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.OperationOrigin.PERSON
                                        : telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.OperationOrigin.MACHINE,
                                offersAllowed()), create, starterRequest));
        syncBusyWithGate();
        projectDesignChanged();
        if (sessionProblem == null && recovery != null) recovery.activate(project.activeFile(), project.activeNonce(), null);
        return sessionProblem == null && (starterRequest == 0 || driver.processor().starterProject.ownsProjectOpen(opId, starterRequest));
    }

    /**
     * The adapter's "loading" projection follows the GATE, not the worker (finish-first review pass 2, B2):
     * a project request that reached the gate — whether its load then succeeded or failed — supersedes a
     * pending open, so nothing is outstanding and the busy indicator, the pending pairing and a graph opened
     * next must not wait for the discarded reader to return. A load the gate still expects keeps its state.
     */
    private void syncBusyWithGate() {
        if (loadInFlight && session != null && session.processor().operationGate.inFlightWhat() == null) {
            setBusy(false);
        }
    }

    /**
     * M44.3b — tell the session processor that someone ASKED for a close, before performing it. A close
     * that covers the log supersedes a pending open (owner's policy, 2026-09-17: the last deliberate
     * request wins), so its load is refused when it lands instead of arriving after the person asked for
     * nothing to be open. The close itself is still performed by the caller, exactly as before.
     *
     * <p>Called from the REQUEST entrances only — the menu items and the socket's {@code open {close}}.
     * {@code closeLog()}/{@code closeGraph()} are also the adapter's half of the processor's own close
     * EFFECTS, mid-dispatch, where a second submit would be re-entrant; hence this is not inside them, and
     * hence a call from inside a dispatch is a loud protocol violation rather than a silent no-op.
     *
     * @return what the close superseded (e.g. {@code "opening /path"}), or null when nothing was pending
     */
    private String requestClose(telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CloseRequested.Target target) {
        var driver = session;
        if (driver == null) return null;                // the session was never built: nothing can be pending
        if (driver.isDispatching()) {
            // Two different things used to share one silent `return null` here (second reader, A2): "nothing was
            // pending" and "your request was never submitted". No caller runs inside a dispatch today; one that
            // did would have had its close performed WITHOUT the supersede it asked for, and no way to tell.
            throw new telamin.fluxtion.audit.analyser.analyser.session.SessionDriver.ProtocolViolation(
                    "requestClose(" + target + ") was called from inside a session dispatch. It belongs to the REQUEST "
                            + "entrances (a menu item, the socket's open {close}); an effect closes with closeLog()/"
                            + "closeGraph() directly and must not ask again.");
        }
        String pending = driver.processor().operationGate.inFlightWhat();
        driver.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CloseRequested(
                driver.nextOpId(), target, ActionExecutor.assistantOrigin()));
        syncBusyWithGate();          // the busy projection follows the gate, as for a project transition (B2)
        return driver.processor().operationGate.inFlightWhat() == null ? pending : null;
    }

    private long captureRequests;

    /**
     * Evidence bundle capture, the REQUEST entrance (convergence): observe what the session cannot see for itself (the
     * file's read-through identity, its freshness, whether it is one plain file), report it with the request, and render
     * the node's answer. It decides nothing: every refusal is the evidenceCapture node's.
     */
    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult requestCapture(String path, String notes, Long from,
                                                                                    Long to, String origin) {
        return requestCapture(path, notes, from, to, null, origin);
    }

    /** As above, with the run's replay records to carry (replay spec §4.1): the pairing is OBSERVED here, decided there. */
    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult requestCapture(String path, String notes, Long from,
                                                                                    Long to, String replay, String origin) {
        if (session == null) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("the session is not running");
        var identity = observeReadIdentity();
        String observed = identity == null ? null : identity.verdict().name().toLowerCase(java.util.Locale.ROOT);
        Map<String, Object> freshness = store == null ? Map.of() : logFreshness();
        Object state = freshness.get("state");
        Object members = freshness.get("members");
        var info = store == null ? null : currentLogFileInfo();
        boolean onePlainFile = info != null && info.localPath() != null
                && java.nio.file.Files.isRegularFile(Path.of(info.localPath()))
                && members instanceof java.util.List<?> list && list.size() == 1
                && !(list.get(0) instanceof Map<?, ?> m && m.get("loaded") instanceof Map<?, ?> loaded
                     && Boolean.TRUE.equals(loaded.get("directory")));
        int windowRecords = -1;
        if (from != null || to != null) {
            var range = store == null ? null : telamin.fluxtion.audit.analyser.bundle.BundleExcerpt.range(store, from, to);
            windowRecords = range == null ? 0 : range.size();
        }
        telamin.fluxtion.audit.analyser.bundle.ReplayPairing.Observed pairing = null;
        if (replay != null) {
            pairing = store == null
                    ? new telamin.fluxtion.audit.analyser.bundle.ReplayPairing.Observed(0, 0, "no log is open to pair it with")
                    : telamin.fluxtion.audit.analyser.bundle.ReplayPairing.observe(Path.of(replay), store.index(), store.size());
        }
        long request = ++captureRequests;
        session.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundleCaptureRequested(request, path, notes, from, to,
                observed, state == null ? null : state.toString(), onePlainFile, windowRecords, origin, replay,
                pairing == null ? 0 : pairing.records(), pairing == null ? 0 : pairing.serviceCalls(),
                pairing == null ? null : pairing.problem(), pairing == null ? null : pairing.sha256()));
        var capture = sessionSnapshot().capture();
        if (capture.answer().request() == request && !capture.answer().accepted()) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("capture refused: " + capture.answer().reason());
        }
        Map<String, Object> echo = new java.util.LinkedHashMap<>();
        echo.put("phase", capture.phase());
        echo.put("path", path);
        echo.put("note", "the bundle is written off the event thread; context.capture says when it is written, its identity, "
                + "and anything left out, redacted or excerpted");
        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("report", "bundle", echo);
    }

    /**
     * Perform {@link telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CaptureBundleEffect}: settle the project's pending write by FLUSHING it
     * (the skill waited for a debounce; here the coalesced write is simply made now), take everything the file work needs
     * from the live session on this thread, and run the file work off it. The outcome is reported as a fact carrying the
     * decision's ticket and generation; the node decides whether it stands.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result startCapture(telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CaptureBundleEffect e) throws Exception {
        long ticket = e.ticket(), generation = e.generation();
        // EB.F11: the SESSION's settings, serialised here exactly as a save would write them, never read back from the
        // file. A project write is debounced and can fail (a read-only profile keeps the edit in memory; the machine
        // config's save is best-effort), and reading the file after either handed the bundle a stale profile. The open
        // charts are synced in first, as the pre-save hook does.
        syncOpenGraphsIntoConfig();
        String settingsName;
        String settingsText;
        if (project.hasProject()) {
            settingsName = "project.fluxtion-settings";
            settingsText = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.write(config,
                    new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare(), project.activeFile());
        } else {
            settingsName = "own.fluxtion-settings";
            settingsText = new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare().export(config,
                    telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.PROJECT_SCOPED);
        }
        // #178: the flags travel too, each anchored by its record's digest, so a finding section arrives with its text
        settingsText = telamin.fluxtion.audit.analyser.bundle.BundleFlags.append(settingsText,
                telamin.fluxtion.audit.analyser.bundle.BundleFlags.of(findings, flaggedRows,
                        row -> row >= 0 && row < store.size() ? store.rawText(row) : null));
        byte[] settingsBytes = settingsText.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var info = currentLogFileInfo();
        Path log = Path.of(info.localPath());
        Path graph = topologyPanel.loadedGraphFile();
        telamin.fluxtion.audit.analyser.bundle.BundleExcerpt.Taken taken = null;
        if (e.from() != null || e.to() != null) {
            var range = telamin.fluxtion.audit.analyser.bundle.BundleExcerpt.range(store, e.from(), e.to());
            if (range == null) {
                // not a refusal (the node refused an empty window at the request, from what was observed): the store
                // cannot change within one dispatch, so this reports a broken invariant as the failure it is
                session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundleWriteFailed(ticket, generation,
                        "internal: the window selected no records, though the request observed some; nothing was written"));
                return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CaptureStarted(e.opId(), ticket);
            }
            taken = telamin.fluxtion.audit.analyser.bundle.BundleExcerpt.take(store, range);
        } else if (e.readSoFar()) {
            // EB.F6: the file has more than was read; the bundle holds exactly what this store read, as an excerpt of it
            var range = telamin.fluxtion.audit.analyser.bundle.BundleExcerpt.all(store);
            if (range == null) {
                // the node refused a growing log with nothing read; the store cannot change within one dispatch
                session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundleWriteFailed(ticket, generation,
                        "internal: nothing had been read, though the session had records; nothing was written"));
                return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CaptureStarted(e.opId(), ticket);
            }
            taken = telamin.fluxtion.audit.analyser.bundle.BundleExcerpt.take(store, range);
        }
        String expected = loadedLogIdentity.size() == 1 ? loadedLogIdentity.get(0).sha256() : null;
        var job = new telamin.fluxtion.audit.analyser.bundle.BundleWriter.Job(Path.of(e.path()), log, graph,
                settingsName, settingsBytes, e.notes(), taken, java.time.Instant.now(),
                telamin.fluxtion.audit.analyser.analyser.core.ReleaseNotes.version(), config.memoryThresholdMb, expected,
                e.readSoFar(), e.replay() == null ? null : Path.of(e.replay()), e.replayRecords(), e.serviceCalls(),
                e.replaySha256(),
                // a CLASS NAME, not a path: it leaks nothing and without it a recipient has no processor
                config.selectedEventProcessor);
        telamin.fluxtion.audit.analyser.analyser.core.Background.run(() -> {
                    try {
                        return telamin.fluxtion.audit.analyser.bundle.BundleWriter.write(job);
                    } catch (java.io.IOException x) {
                        throw new java.io.UncheckedIOException(x);
                    }
                },
                w -> { if (session != null) session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundleWritten(ticket, generation,
                        e.path(), w.identity(), w.lines())); },
                err -> {
                    Throwable t = err instanceof java.io.UncheckedIOException u ? u.getCause() : err;
                    if (session != null) session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundleWriteFailed(ticket, generation,
                            t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
                });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CaptureStarted(e.opId(), ticket);
    }

    /** M73: the {@code created} echo — what was written and adopted, from the adoption's report, never the request. */
    static Map<String, Object> createdEcho(String settings,
                                                   telamin.fluxtion.audit.analyser.analyser.config.ProjectAdoption.Report adopted,
                                                   String referenceGuide) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("settings", settings);
        Map<String, Object> a = new java.util.LinkedHashMap<>();
        Path root = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(Path.of(settings));
        a.put("sourceRoots", CreateProjectObservation.relativeRoots(root, adopted.sourceRoots()));
        List<Map<String, Object>> skills = new java.util.ArrayList<>();
        for (var k : adopted.skills()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("path", k.path());
            m.put("resolved", k.resolved());
            m.put("description", k.description());
            skills.add(m);
        }
        a.put("skills", skills);
        List<Map<String, Object>> not = new java.util.ArrayList<>();
        for (var k : adopted.skillsNotAdopted()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("path", k.path());
            m.put("why", k.why());
            not.add(m);
        }
        a.put("skillsNotAdopted", not);
        out.put("adopted", a);
        out.put("referenceGuide", referenceGuide);
        return out;
    }

    /** The interactive form — a person asked, so a failure is a dialog. */
    private boolean requestProject(Path file,
                                   telamin.fluxtion.audit.analyser.analyser.session.TransitionKind kind,
                                   String source) {
        return requestProject(file, kind, source, true);
    }

    /**
     * Translate and perform — and <b>decide nothing</b>. Every branch does what it is told, including
     * when it looks wrong; an adapter that asked "should I really close this?" would put the rule back
     * where M44 took it from.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result performSessionEffect(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects effect) throws Exception {
        long opId = effect.opId();
        return switch (effect) {
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ObserveProjectOutputsEffect e -> observeProjectOutputs(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.WatchProjectOutputsEffect e -> watchProjectOutputs(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.StopProjectOutputsWatchEffect e -> {
                if (projectOutputsTimerWatch == e.watch() && projectOutputsTimer != null) projectOutputsTimer.stop();
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputsEffectStarted(e.opId(), e.watch(), "stop");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PublishProjectOutputChangedEffect e ->
                    new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputChanged(e.watch(), e.projectGeneration(), e.change(), e.file());
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferProjectOutputEffect e ->
                    new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputsEffectStarted(e.opId(), e.watch(), "offer");
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenProjectOutputEffect e -> openProjectOutput(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.DiscoverDesignEffect e -> {
                var files = designFiles();
                Background.run(() -> telamin.fluxtion.audit.analyser.analyser.design.DesignDiscovery.scan(files),
                        found -> { if (isDisplayable()) session.post(new telamin.fluxtion.audit.analyser.analyser.design.DesignEvents.DiscoveryCompleted(found, e.generation())); },
                        error -> { if (isDisplayable()) session.post(new telamin.fluxtion.audit.analyser.analyser.design.DesignEvents.DiscoveryCompleted(
                                telamin.fluxtion.audit.analyser.analyser.design.DesignDiscovery.unavailable(), e.generation())); });
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StatusShown(opId, "discoverDesign");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PresentDesignRefreshEffect e -> {
                refreshDesignView(e.previousRevision());
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StatusShown(opId, "presentDesignRefresh");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PresentDesignDiscoveryEffect e -> {
                SwingUtilities.invokeLater(() -> {
                    var state = session.processor().designSession;
                    if (!isDisplayable() || state.discoveryGeneration() != e.generation()) return;
                    if (e.file() == null) {
                        if (state.path() == null) { sourcePanel.clearDesign(); sourcePanel.designNote(state.discoveryNote()); }
                        else sourcePanel.designNote(designViewNote(sourcePanel.fileView()));
                    } else {
                        var files = designFiles(); long readGeneration = state.generation();
                        var snapshot = new telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.Snapshot(state.path(), state.document(), readGeneration);
                        Background.run(() -> telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.prepare(files, snapshot,
                                workspace -> workspace.source(Map.of("file", e.file()))), prepared -> {
                            // Presentation of a discovered file is a glance: it never starts/supersedes an explicit read.
                            // Any later read or root/project generation retires this preparation before display.
                            if (!isDisplayable() || state.discoveryGeneration() != e.generation() || state.generation() != readGeneration) return;
                            if (prepared.value() != null) sourcePanel.showFile(prepared.value(),
                                    state.discoveryNote(), false);
                            else sourcePanel.designNote("Definition unavailable: " + prepared.error());
                        }, error -> { if (state.discoveryGeneration() == e.generation()) sourcePanel.designNote("Definition unavailable"); });
                    }
                });
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StatusShown(opId, "presentDesignDiscovery");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PrepareBundleEffect e -> {
                var driver = session;
                Background.run(() -> {
                    try { return prepareBundle(opId, e.bundlePath()); }
                    catch (java.io.IOException ex) { throw new java.io.UncheckedIOException(ex); }
                }, prepared -> {
                    var result = prepared.result();
                    bundleCopies.add(prepared.unpacked().lease());
                    driver.post(result);
                    releaseUnusedBundleCopies(driver.snapshot());
                    syncBusyWithGate();
                    // The processor has finished its accepted apply effect by now. Mirror the resulting
                    // project in the recovery journal, as synchronous requestProject does after submit.
                    if (result.bundlePlan() != null && driver.processor().operationGate.accepted()
                            && project.activeFile() != null
                            && project.activeFile().toString().equals(result.bundlePlan().profilePath())) {
                        projectDesignChanged();       // and no recovery.activate: see loadExperiment
                    }
                }, error -> {
                    driver.post(
                        new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded(
                                opId, e.bundlePath(), false, null, 0,
                                "Evidence bundle could not be opened: " + rootMessage(error)));
                    syncBusyWithGate();
                });
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Pending(
                        opId, "verifying " + e.bundlePath());
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.LoadProfileEffect e -> {
                // Slice-1 honesty: ProjectSession.open reads the profile AND swaps the settings, so
                // "loaded" here means both. Splitting them is a later slice; what is already true and
                // was not before is that the log and graph close only on a load that SUCCEEDED, and
                // that the close is proven by LogClosed rather than assumed from the request.
                bundleCopies.hold(Path.of(e.profilePath()));
                var r = project.open(Path.of(e.profilePath()), e.expectedDigest());
                reportProfileSetAside();   // #177: the previous project's unsaved edits, if the switch had to set them aside
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded(
                        opId, e.profilePath(), r.loaded(),
                        r.loaded() ? project.activeName() : null, 0, r.message(), null, r.contentDigest());
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CreateProfileEffect e -> {
                // M73: ONE write of the node-approved selection (D-73.6). A failure throws: ProjectSession has put the
                // settings back, and the session hears EffectFailed and warns (G2).
                var created = project.createNew(Path.of(e.profilePath()), CreateProjectObservation.plan(e.approved()));
                reportProfileSetAside();
                // Only now that the profile exists: the reference guide, if approved. Its failure is REPORTED and
                // neither fails nor rolls back the create [R r2-2].
                String guide = e.approved() != null && e.approved().referenceGuide()
                        ? NewProjectDiscovery.writeReferenceGuide(Path.of(e.approved().root()), e.approved().projectKind())
                        : "NOT_REQUESTED";
                sessionCreated = createdEcho(e.profilePath(), created.adopted(), guide);
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileLoaded(
                        opId, e.profilePath(), true, project.activeName(), 0,
                        "adopted " + created.adopted().sourceRoots().size() + " source root(s), "
                                + created.adopted().skills().size() + " skill pointer(s)"
                                + ("WROTE".equals(guide) ? ", wrote " + telamin.fluxtion.audit.analyser.analyser.config.ReferenceSet.FILE_NAME : ""));
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferOpenExistingEffect e -> {
                // The node refused the create; for a person its refusal is this question. Modal UI runs outside the
                // driver's cycle, and Yes is a NEW request submitted from there — never a re-entrant submit.
                sessionProblem = "that directory already has a project";
                SwingUtilities.invokeLater(() -> {
                    int keep = JOptionPane.showConfirmDialog(this,
                            "That directory already has a project.\nOpen it instead?",
                            "Project exists", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
                    if (keep == JOptionPane.YES_OPTION) {
                        requestProject(Path.of(e.profilePath()),
                                telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.EXPLICIT_SWITCH, "new-project-exists");
                    }
                });
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StatusShown(opId, "offerOpenExisting");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ApplyProfileEffect e -> {
                handoff.clear();       // M48.7: a project transition is a session boundary; what was placed was the last one's
                // By the time this effect runs, ProjectSession has ALREADY swapped the settings —
                // applyProjectSettings is "the rendering half". So the profile IS in force, and reporting a
                // failure here told the session the OLD project was still active when it was not: every later
                // fact was then about the wrong project (found by review, 2026-09-29). The render is reported
                // as the separate thing it is.
                renderAfterTheRealWorkIsDone("applyProfile");
                // M74 P2b (§6; review N-b): a walk binding dropped on load is REPORTED as a fact of the config now in
                // force; sessionBoundary decides to say it
                java.util.List<String> dropped = new java.util.ArrayList<>();
                for (String n : config.walkBindingNotes) {
                    dropped.add(telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(n));
                }
                config.walkBindingNotes.clear();
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileApplied(
                        opId, e.profilePath(), e.name(), dropped);
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferProjectReopenEffect e -> {
                var observed = new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectReopenReady(
                        e.opId(), e.profilePath(), project.activeLabel(), reopenCandidates(), showingSomething());
                SwingUtilities.invokeLater(() -> session.post(observed));
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Pending(opId, "preparing reopen offer");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowProjectReopenEffect e -> {
                // Modal UI must run outside the driver's cycle. The node owns the deferred permission;
                // a later request cannot lend its audience to this one (#99).
                var chooser = reopenChooser;
                SwingUtilities.invokeLater(() -> {
                    boolean permitted = session.processor().projectReopenOffer.mayPresent(e.opId(), e.profilePath());
                    if (!permitted) {
                        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectReopenPresented(opId, false));
                        return;
                    }
                    java.util.function.BooleanSupplier stillCurrent =
                            () -> session.processor().projectReopenOffer.mayPresent(e.opId(), e.profilePath());
                    var chosen = chooser != null ? chooser.apply(e.label(), e.candidates())
                            : ProjectReopenDialog.choose(this, e.label(), e.candidates(), stillCurrent);
                    boolean current = stillCurrent.getAsBoolean();
                    session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectReopenPresented(opId, current));
                    if (current) applyReopenChoice(chosen);
                });
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Pending(opId, "reopen offer scheduled");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RememberBundleAnchorEffect e -> {
                // PERFORM only. bundleAnchor decided that these roots are this bundle's answer; the frame
                // writes it and reports whether there was a bundle to write against.
                boolean remembered = config.rememberBundleSourceRoots(e.bundleSource(), e.roots());
                if (remembered) {
                    saveConfigQuietly();
                } else {
                    status.setText("Could not remember the source root for this bundle: it is not in the recent list.");
                }
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StatusShown(
                        e.opId(), "rememberBundleAnchor");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RestoreBundleAnchorEffect e -> {
                // Which of the remembered roots still EXIST is a question about the filesystem, so it is
                // answered here rather than in the node.
                boolean any = false;
                var remembered = List.copyOf(config.bundleSourceRoots(e.bundleSource()));
                for (String anchored : telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.keepAllowed(
                        remembered, telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.home(), null)) {
                    if (Files.isDirectory(Path.of(anchored)) && !config.sourceRoots.contains(anchored)) {
                        config.sourceRoots.add(anchored);
                        any = true;
                    }
                }
                if (any) {
                    onConfigChanged(true);   // a transition's render: do not re-report these as a choice
                } else if (config.sourceRoots.isEmpty()) {
                    offerToAnchorSource(e.bundleSource());
                }
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundleRootsRestored(
                        e.opId(), e.bundleSource(), remembered, List.copyOf(config.sourceRoots));
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferProjectProfileReloadEffect e -> {
                // #177: the person's choice is asked outside the driver's cycle, and only while the node still offers it
                SwingUtilities.invokeLater(() -> {
                    if (session == null || !session.processor().profileOnDisk.mayOffer(e.profileKey())) return;
                    presentProfileOffer(e.profileKey(), e.reason());
                });
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StatusShown(opId, "offerProjectProfileReload");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ReloadProjectProfileEffect e -> {
                // #177: PERFORM only — read the profile again and render it; the log and graph are untouched
                if (!isActiveProfile(e.profileKey())) {
                    yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileReloaded(opId,
                            e.profileKey(), false, "not reloaded: that project is no longer the one open", e.origin());
                }
                boolean discarded = project.isDirty();
                lastProfileReplaced = null;
                lastReplacedBasis = null;
                var before = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.snapshot(config);
                String[] basisBefore = settingsBasis();
                var r = project.reload();
                if (r.loaded()) {
                    renderAfterTheRealWorkIsDone("reloadProfile");
                    lastProfileReplaced = new Object[]{before,
                            telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.snapshot(config)};
                    String[] basisAfter = settingsBasis();
                    lastReplacedBasis = new String[]{e.profileKey(), basisBefore[0], basisAfter[0], basisBefore[1], basisAfter[1],
                            Long.toString(System.currentTimeMillis())};
                    profileObservation = telamin.fluxtion.audit.analyser.analyser.core.FileObservation.capture(project.activeFile());
                }
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileReloaded(opId,
                        e.profileKey(), r.loaded(), r.loaded()
                                ? "Project settings reloaded from disk" + (discarded
                                        ? " — this window's unsaved edits were discarded" : "")
                                : "Project settings not reloaded: "
                                        + telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(r.message()),
                        e.origin());
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.DescribeSettingsReplacementEffect e -> {
                // PERFORM only: say what the reload replaced, as digests. Which views are stale is the session's call.
                String[] b = lastReplacedBasis != null && lastReplacedBasis[0].equals(e.profileKey())
                        ? lastReplacedBasis : new String[]{null, null, null, null, null, "0"};
                lastReplacedBasis = null;
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectSettingsReplaced(opId, e.ticket(), e.profileKey(),
                        b[1], b[2], b[3], b[4], Long.parseLong(b[5]));
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.KeepProjectProfileEffect e -> {
                // #177: PERFORM only — the person chose to write this window's version over the file
                if (!isActiveProfile(e.profileKey())) {
                    yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileKept(opId,
                            e.profileKey(), false, "not written: that project is no longer the one open");
                }
                syncOpenGraphsIntoConfig();
                project.keepMine();
                String err = project.takeError();
                boolean ok = project.conflict() == null && !project.isDirty();
                profileObservation = telamin.fluxtion.audit.analyser.analyser.core.FileObservation.capture(project.activeFile());
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileKept(opId,
                        e.profileKey(), ok, ok ? "This window's project settings were written over the file on disk"
                                : "Project settings not written: " + (err == null ? "the write failed"
                                        : telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(err)));
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RestoreBundleFlagsEffect e -> {
                // #178: PERFORM only. bundleFlags decided this log is the bundle's; which flags still sit on their
                // records is a question about the records, answered here by digest, and reported as a fact. The log's
                // arrival is still being applied when the session hears it opened (its view, and its flags, are reset
                // after), so the records are read once that has finished — the reopen offer's shape.
                SwingUtilities.invokeLater(() -> {
                    if (session == null) return;
                    var carried = telamin.fluxtion.audit.analyser.bundle.BundleFlags.read(project.activeFile());
                    boolean same = store != null && sessionLogGeneration == e.generation();
                    var rebind = !same
                            ? new telamin.fluxtion.audit.analyser.bundle.BundleFlags.Rebind(java.util.List.of(),
                                    java.util.List.of("the bundle's log is no longer the one open, so no flag was put back"))
                            : telamin.fluxtion.audit.analyser.bundle.BundleFlags.rebind(carried, store.size(), store::rawText);
                    if (!rebind.restored().isEmpty()) {
                        for (var f : rebind.restored()) {
                            findings.put(f.recordIndex(), f);
                            flaggedRows.add(f.recordIndex());
                        }
                        tablePanel.repaintRows(); topologyPanel.refreshFinding(); graphTabs.refreshFlagRug(); reportFlagsToSession();
                        if (reportsPanel != null) reportsPanel.refresh();
                    }
                    session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundleFlagsRestored(e.opId(),
                            e.generation(), e.bundleIdentity(), carried.size(), rebind.restored().size(),
                            rebind.withheld().stream().map(telamin.fluxtion.audit.analyser.analyser.session.FactWords::withoutPaths).toList()));
                });
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Pending(opId, "restoring bundle flags");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenBundleEvidenceEffect e -> {
                var plan = e.plan();
                // #73: a recipient could not find out what they had been sent. Recorded here, where the
                // adapter performs the effect, beside the way a project open records its own recent.
                config.addRecentBundle(plan.source(), plan.identity(), plan.notes());
                // #75: put back the source tree this machine already chose for this bundle, if it is still there
                // The bundle names the processor its log came from -- the sender's CLAIM, unpaired against
                // the log (see context.project.bundle.processorClaimed, which says so). Adopted only when
                // the recipient has none, so the Source tab is not empty for want of a class name the
                // sender already knew, and never over a choice the recipient has made.
                if (plan.processor() != null && !plan.processor().isBlank()
                        && (config.selectedEventProcessor == null || config.selectedEventProcessor.isBlank())) {
                    config.selectedEventProcessor = plan.processor();
                    if (!config.eventProcessorFqns.contains(plan.processor())) {
                        config.eventProcessorFqns.add(plan.processor());
                    }
                }
                // the anchor is bundleAnchor's: it requests RestoreBundleAnchorEffect when the bundle settles
                saveConfigQuietly();
                if (plan.graphPath() != null) topologyPanel.load(Path.of(plan.graphPath()));
                startPanel.showOperationFeedback("Verified " + plan.identity() + ". The audit log is loading.\n"
                        + "Working copy: " + plan.workingCopy() + "\n" + plan.limits());
                var pending = startLoad(opId, plan.logPath(), null, OpenRequest.HUMAN);
                SwingUtilities.invokeLater(() -> {
                    if (session == null || session.processor().operationGate.expectedOpId() != opId) return;
                    var notice = new JOptionPane(UiText.inert("Verified bundle " + plan.identity() + "\n"
                            + "Working copy: " + plan.workingCopy()
                            + "\nThe project is open; the audit log is loading.\n\n" + plan.limits()),
                            JOptionPane.INFORMATION_MESSAGE);
                    var dialog = notice.createDialog(this, "Experiment verified");
                    dialog.setModal(false);
                    dialog.setVisible(true);
                });
                yield pending;
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RestoreSettingsEffect e -> {
                var left = project.close();       // THE REAL HALF: after this there is no project, whatever follows
                if (!left.mayLeave()) {
                    // F1: the entrance admitted this close, and the edits could still not be written since: the project
                    // stays open with them, and the person is asked (no retry — the log and graph are already closed)
                    offerHeldLeave(left.reason(), null);
                    yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.EffectFailed(
                            opId, "restoreSettings", left.reason());
                }
                reportProfileSetAside();
                handoff.clear();       // M48.7: leaving a project ends the session the handoff belonged to
                // The mirror of ApplyProfileEffect, and it needs the same treatment for the same reason:
                // the project is already gone, so reporting a failure here left the session naming a project
                // that no longer exists — and, once openBundle stopped guessing from effect names, left a
                // closed bundle still claiming the window (review, 2026-09-29).
                renderAfterTheRealWorkIsDone("restoreSettings");
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.SettingsRestored(opId);
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CloseLogEffect e -> {
                sessionClosed.put("log", logDisplayLocation);
                closeLog();
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogClosed(opId);
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CloseGraphEffect e -> {
                Path graphFile = topologyPanel.loadedGraphFile();
                String current = graphFile == null ? null : graphFile.toString();
                if (e.graphPath() != null && current != null && !e.graphPath().equals(current)) {
                    // M44.3a: the decision judged a graph that is no longer the open one — close nothing
                    yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.EffectFailed(
                            opId, "closeGraph", "the graph judged (" + e.graphPath()
                                    + ") is no longer the open one (" + current + "); nothing closed");
                }
                if (graphFile != null) sessionClosed.put("graph", graphFile.toString());
                closeGraph();
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.GraphClosed(opId);
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenLogEffect e -> {
                // M44.3: the request's audience is this operation's (R3-B1); the load starts here and
                // answers when it lands — Pending now, LogOpened/LogOpenFailed later, same opId.
                sessionInteractive = !e.fromSocket();
                yield startLoad(opId, e.location(), e.format(),
                        takeRequest(opId, e.fromSocket(), e.provenance(), e.assistantOrigin()));
            }
            // evidence bundle capture — the evidenceCapture node decided; the frame performs and reports
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.SetFollowEffect e -> {
                setFollowing(e.on());
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FollowSet(opId, e.ticket(), e.on());
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CaptureBundleEffect e -> startCapture(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.DeleteBundleEffect e -> {
                telamin.fluxtion.audit.analyser.bundle.BundleWriter.delete(Path.of(e.path()));
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BundleDeleted(opId, e.ticket(), !java.nio.file.Files.exists(Path.of(e.path())), null);
            }
            // M69: walk playback — the node decided; the presenter performs and answers
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ApplyWalkViewEffect e -> {
                long displaced = walkViewChangeTicket;
                walkViewChangeTicket = e.ticket();
                try { yield walkPresenter.applyView(e); }
                finally { walkViewChangeTicket = displaced; }
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.LightWalkTargetsEffect e -> {
                long displaced = walkViewChangeTicket;
                walkViewChangeTicket = e.ticket();
                try { yield walkPresenter.light(e); }
                finally { walkViewChangeTicket = displaced; }
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ResolveWalkTargetsEffect e -> walkPresenter.resolveAgain(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.EndWalkEffect e -> walkPresenter.end(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.MeasureRecordsViewEffect e -> measureRecordsView(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ScanLogEvidenceEffect e -> {
                // M44.5: the processor decided the log's evidence is stale. The scan never runs inside the dispatch, and
                // only against the store of the generation it names: see scanWhenInstalled.
                scanWhenInstalled(e.generation());
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ScanScheduled(opId, e.generation());
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PrepareAssistantContextEffect e -> assistantAdapter.perform(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RequestAssistantCompletionEffect e -> assistantAdapter.perform(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RunAssistantActionEffect e -> assistantAdapter.perform(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CancelAssistantTransportEffect e -> assistantAdapter.perform(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowAssistantHostEffect e -> assistantAdapter.perform(e);
            // M74 UX: the assistant profile — assistantProfile decided; the frame brings the panel forward and writes settings
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ApplyAssistantProfileEffect e -> applyAssistantProfile(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmFullProfileEffect e -> confirmFullProfile(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ChooseAssistantModeEffect e -> chooseAssistantMode(e);
            // M77: Set up AI — aiSetup decided; the frame shows the window, runs the two read-only checks, writes two keys
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowAiSetupEffect e -> showAiSetup(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ObserveAiClientsEffect e -> observeAiClients(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ProbeClaudeEffect e -> probeClaude(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ProbeClaudeAuthEffect e -> probeClaudeAuth(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PersistSetupDismissedEffect e -> persistSetupDismissed(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PersistSetupClientEffect e -> persistSetupClient(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenClientSetupEffect e -> openClientSetup(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RunSuggestedActionEffect e -> runSuggestedAction(e);
            // M77-3: the external client path — actionListener / aiSetup decided; the frame performs and reports facts
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmExternalAccessEffect e -> confirmExternalAccess(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.SetExternalAccessEffect e -> setExternalAccess(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RequestExternalAccessEffect e -> requestExternalAccessFor(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CheckMcpRegistrationEffect e -> checkMcpRegistration(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ProbeBridgeEffect e -> probeBridge(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmRegisterEffect e -> confirmRegister(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RegisterMcpEffect e -> registerMcp(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CopyToClipboardEffect e -> copyForSetup(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.WatchExternalClientEffect e -> watchExternalClient(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.UnwatchExternalClientEffect e -> unwatchExternalClient(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.AiSetupTimerEffect e -> startSetupTimer(e);
            // M74: the local agent's effects have ONE performer, the adapter (OneDispatchModelTest pins it)
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.StartLocalAgentEffect e -> performLocalAgent(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.StartActivityClockEffect e -> performLocalAgent(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PollLocalAgentStatusEffect e -> performLocalAgent(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.SendLocalAgentTurnEffect e -> performLocalAgent(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.StopLocalAgentEffect e -> performLocalAgent(e);
            // M74 P3 (§5.7): the CLI's answer and the request's clock are the adapter's; the dialog is the frame's
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.AnswerPermissionEffect e -> performLocalAgent(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.StartPermissionClockEffect e -> performLocalAgent(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowPermissionDialogEffect e -> showPermissionDialog(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ClosePermissionDialogEffect e -> closePermissionDialog(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmLocalAgentFolderEffect e -> confirmLocalAgentFolder(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferLocalAgentRestartEffect e -> offerLocalAgentRestart(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PlacePendingDraftEffect e -> placePendingDraft(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PlaceRecoveryDraftEffect e -> placeRecoveryDraft(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RecomposeLocalAgentDraftsEffect e -> recomposeLocalAgentDrafts(e);
            // M74 P2: the Ask catalogue's drafts and the start page — the nodes decided; the frame performs and reports
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PrimeLocalAgentDraftEffect e -> primeLocalAgentDraft(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PrimeAssistantDraftEffect e -> primeAssistantDraft(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PlayDemoJourneyEffect e -> playDemoJourney(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RunStartPageFlowEffect e -> runStartPageFlow(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ContinueStartPagePromptEffect e -> continueStartPrompt(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowStartPageFallbackEffect e -> showStartPageFallback(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ComposeStartPageDraftEffect e -> composeStartPageDraft(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.TrustLocalAgentFolderEffect e -> trustLocalAgentFolder(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ServeHostedBridgeEffect e -> serveHostedBridge(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ReleaseHostedBridgeEffect e -> releaseHostedBridge(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfigureActionListenerEffect e -> configureActionListener(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.AnswerHostedCallEffect e -> hostedAdmission.answer(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.AnswerHostedReportApplyEffect e -> {
                reportApplyAnswer = e.opId();
                reportApplyRefusal = e.refusal();
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentEffectStarted(
                        e.opId(), 0, "answerHostedReportApply");
            }
            // M74 P2b: onboarding, the switch offer and an example's download — the nodes decided; the frame performs
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PreviewProposalEffect e -> previewProposal(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ApplyProposalItemEffect e -> applyProposalItem(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CheckProposalOutcomeEffect e -> checkProposal(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferLocalAgentSwitchEffect e -> offerLocalAgentSwitch(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmExampleDownloadEffect e -> confirmExample(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.FetchExampleEffect e -> fetchExample(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.UnpackExampleEffect e -> unpackExample(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.StartExampleClockEffect e -> startExampleClock(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.DiscardExampleBytesEffect e -> {
                exampleBytes.remove(e.bytesRef());
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleEffectStarted(e.opId(), e.request(), "discard");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferExampleProjectEffect e -> {
                String rootText = factRefs.get(e.rootRef());
                Path root = rootText == null ? null : Path.of(rootText);
                if (root != null) SwingUtilities.invokeLater(() -> exampleProjectOffer.accept(root));   // M73's offer
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleEffectStarted(e.opId(), e.request(), "offer");
            }
            // Option 2: a project from a starter template — starterProject decided; the frame reads, writes, asks, opens
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ReadStarterCatalogueEffect e -> {
                readStarterCatalogue(e.request(), null);
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "catalogue:" + e.purpose());
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ChooseStarterEffect e -> chooseStarter(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ReadStarterDefaultsEffect e -> readStarterDefaults(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfigureStarterEffect e -> configureStarter(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ObserveStarterDirectoryEffect e -> observeStarterDirectory(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.DownloadStarterEffect e -> downloadStarter(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.VendorSkillsEffect e -> vendorSkills(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RunDiscoveryEffect e -> runStarterDiscovery(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ReviewStarterProjectEffect e -> reviewStarterProject(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenStarterProjectEffect e -> openStarterProject(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenStarterDesignEffect e -> openStarterDesign(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CancelStarterWorkEffect e -> {
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterCancelled(opId, e.request());
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ArmStarterDraftEffect e -> armStarterDraft(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowStarterCommandsEffect e -> showStarterCommands(e);
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowStatusEffect e -> {
                status.setText(e.text());
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StatusShown(
                        opId, "showStatus");
            }
            case telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowWarningEffect e -> {
                sessionProblem = e.text();
                startPanel.showOperationFeedback(e.text());
                if (sessionInteractive) {
                    JOptionPane.showMessageDialog(this, UiText.inert(e.text()), "Project", JOptionPane.WARNING_MESSAGE);
                } else {
                    status.setText(e.text());      // review R2-B2: the warning still lands, where a socket caller can read it
                }
                yield new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StatusShown(
                        opId, "showWarning");
            }
        };
    }

    /**
     * The distinct instanceIds the open log writes, sampled once when it loads.
     *
     * <p>Cached deliberately: {@link #updateLifecycleMenu()} is the observation funnel and has ten
     * call sites, and rescanning {@value #PAIRING_SAMPLE} records on each of them would put a log
     * walk behind every menu refresh. It changes only when the log does.
     */
    private java.util.Set<String> loggedNodeSample = java.util.Set.of();
    private int loggedSampleScanned;
    private int loggedSampleWithheld;

    /**
     * The most verbose level any record in the sample was written at — a LOWER BOUND on the capture
     * threshold and nothing more, which is exactly why {@code CoverageClaim} qualifies rather than
     * refuses on it. Sampled with the ids, so it costs no extra pass.
     */
    private String observedAuditLevel() {
        return observedLevel;
    }

    private String observedLevel;

    private void refreshLoggedNodeSample() {
        LoggedSample sample = sampleLoggedIds(store);          // round 3, O-c: the same sample as the frame's
        loggedNodeSample = sample.ids();
        loggedSampleScanned = sample.scanned();
        loggedSampleWithheld = sample.withheld();
        observedLevel = telamin.fluxtion.audit.analyser.analyser.topology.AuditLevel.of(sample.levels()).mostVerbose();
    }

    /**
     * M44.4a (spec §13, D-S13.2): the graph on screen changed — opened, supplied by a reader, or cleared. Reported as
     * a fact through {@code post}, so a change made by an effect mid-operation is queued and recorded rather than
     * dropped, which is what the observation funnel did with {@code isDispatching()}.
     */
    private void reportGraphToSession() {
        if (session == null) {
            session();                               // creation states the graph now on screen
            return;
        }
        session.post(graphFact());
    }

    private Object graphFact() {
        if (!topologyPanel.hasGraph()) return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.GraphCleared(
                ActionExecutor.assistantOrigin());
        Path graphFile = topologyPanel.loadedGraphFile();
        java.util.List<String> types = new java.util.ArrayList<>();
        var full = topologyPanel.fullTopology();
        if (full != null) {
            for (var n : full.nodes()) types.add(n.simpleName());
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.GraphOpened(graphFile == null ? null : graphFile.toString(),
                topologyPanel.graphSource().name(),
                telamin.fluxtion.audit.analyser.analyser.topology.GraphPairing.declaredNodeIds(full), types,
                ActionExecutor.assistantOrigin());
    }

    /** The processor's generation of the log that is open here, stated on every fact about it (M44.4a). */
    private long sessionLogGeneration = -1;

    /**
     * The rendering half of a transition whose REAL half has already happened — {@code ProjectSession} has
     * swapped or closed the settings before either effect arm runs. A throw here does not undo that, so the
     * fact reported to the session is the truth ("applied", "restored") and the render failure is reported
     * as the separate thing it is.
     *
     * <p>It deliberately does NOT set {@code sessionProblem}: that is what {@code requestProject} returns, and
     * a render failure would then read as "the project did not open", which silently dropped a new project's
     * discovery selection and skipped the recovery journal for a project that was in force (review,
     * 2026-09-29). And it re-throws {@link SessionDriver.ProtocolViolation}, which the driver documents as a
     * fault that must reach the caller rather than be converted into an ordinary result.
     */
    /**
     * A test's hold on the rendering half, run at its start. A no-op in the product, the same shape as
     * {@code BundleWriter.beforeCopy}. It exists because a render failure is the one thing a frame test
     * cannot otherwise provoke, and it is the failure that let two reviews find a false evidence claim.
     */
    static volatile Runnable beforeProjectRender = () -> { };

    /**
     * A test's hold on the READING half of a borrow, run just before the bundle is verified and
     * unpacked. A no-op in the product. It exists because "this does not run on the event thread"
     * (#83) is otherwise assertable only by timing, and a timing assertion for a thread rule is a
     * flake waiting to happen.
     */
    static volatile Runnable beforeBundleRead = () -> { };

    private void renderAfterTheRealWorkIsDone(String what) {
        try {
            applyProjectSettings(true);
            reportWalkChanges();      // review PR57 R6: a project's walks are that project's
        } catch (telamin.fluxtion.audit.analyser.analyser.session.SessionDriver.ProtocolViolation violation) {
            throw violation;
        } catch (RuntimeException ex) {
            lastRenderFailure = what + ": " + ex;
            status.setText("The change is in force, but the window did not finish updating: " + ex);
        }
    }

    /** The last render failure, for the status line and for a test; never a transition verdict. */
    private String lastRenderFailure;

    /** The rendering half: make the UI reflect settings that have already been swapped. */
    private void applyProjectSettings() {
        applyProjectSettings(false);
    }

    /** @param fromTransition true when a project transition is rendering, not a person editing settings. */
    private void applyProjectSettings(boolean fromTransition) {
        beforeProjectRender.run();
        restoreGraphDefinitions(List.copyOf(config.savedGraphs));
        onConfigChanged(fromTransition);   // source service, processors, menus, and the global save
        tablePanel.setVisibleColumns(new java.util.HashSet<>(config.hiddenColumns));
        updateProjectMenuState();
        setTitleForProject();
        updateLifecycleMenu();
        refreshProjectPanel();                                        // M37: the project, and everything it owns
    }

    /**
     * R12-3: a report's chart link called selectGraph and ignored its result. Since a closed chart keeps
     * its definition, a link to one brought the Graph tab forward and did nothing. Open it from the
     * profile when it is saved, and say why when it cannot be opened at all.
     */
    private void revealGraphByName(String gname) {
        if (graphTabs.selectGraph(gname)) return;
        for (var g : config.savedGraphs) {
            if (g.name().equals(gname)) {
                if (!graphTabs.openSaved(g)) {
                    String withheld = graphTabs.definitionRefusal();
                    sayToStatus("\"" + gname + "\" cannot open yet: "
                            + (withheld != null ? withheld : "no log is loaded."));
                }
                return;
            }
        }
        sayToStatus("No chart called \"" + gname + "\" is open, and the project has no saved definition for it.");
    }

    /**
     * Put an explanation on the status bar. R12-2: it is not overwritten by an idle Follow tick, because an idle tick
     * changes nothing the log line says (renderLogEvidence) — no hold timer is needed for that.
     */
    void sayToStatus(String message) {
        status.setText(message);
    }

    /**
     * Owner decision 2026-09-24: the way out of an ambiguous profile, in the app.
     *
     * <p>Asks for a choice per contested definition and applies them together through
     * {@link telamin.fluxtion.audit.analyser.analyser.config.DuplicateChartRepair}, which refuses a partial
     * or colliding repair. Replaceable so a test can answer it: the real one is a modal, and the branch
     * that must change nothing — cancel — is the one a modal makes untestable.
     */
    java.util.function.Function<List<telamin.fluxtion.audit.analyser.analyser.config.GraphSpec>,
            java.util.Map<Integer, telamin.fluxtion.audit.analyser.analyser.config.DuplicateChartRepair.Choice>>
            repairChooser = this::askHowToRepairDuplicates;

    /** Run the repair: ask, apply, persist, rebind. Cancel leaves every definition exactly as it was. */
    private void repairDuplicateCharts() {
        var saved = List.copyOf(config.savedGraphs);
        Path tierWhenAsked = project == null ? null : project.activeFile();
        var choices = repairChooser.apply(saved);
        if (choices == null) return;                                // cancelled: nothing is touched
        if (choices.isEmpty()) {                                    // OK with every row left on "Choose…"
            status.setText("Nothing was chosen, so no chart names were changed.");
            return;
        }
        // R13-1: the chooser is a MODAL, so a nested event loop ran while it was up and the action socket
        // may have switched project underneath it. Applying a repair computed from the old list would write
        // it over a different tier's charts and destroy them. Same shape as the stale tab index across the
        // delete dialog: what was read before the question is not what is there after it.
        Path tierNow = project == null ? null : project.activeFile();
        if (!java.util.Objects.equals(tierWhenAsked, tierNow) || !saved.equals(config.savedGraphs)) {
            JOptionPane.showMessageDialog(this,
                    "The chart list changed while this dialog was open, so nothing was changed.\n\n"
                            + "Open Repair names… again to see the charts as they are now.",
                    "Charts not repaired", JOptionPane.WARNING_MESSAGE);
            return;
        }
        List<telamin.fluxtion.audit.analyser.analyser.config.GraphSpec> repaired;
        try {
            // R13-2b: names held by open tabs with no saved definition are taken too — a rename onto one
            // would destroy unsaved work, which the carry-forward below cannot detect because the name is
            // already in the repaired list by then.
            var savedNames = saved.stream()
                    .map(telamin.fluxtion.audit.analyser.analyser.config.GraphSpec::name)
                    .collect(java.util.stream.Collectors.toSet());
            var liveUnsaved = graphTabs.specs().stream()
                    .map(telamin.fluxtion.audit.analyser.analyser.config.GraphSpec::name)
                    .filter(n -> !savedNames.contains(n))
                    .collect(java.util.stream.Collectors.toSet());
            repaired = telamin.fluxtion.audit.analyser.analyser.config.DuplicateChartRepair
                    .apply(saved, choices, liveUnsaved);
        } catch (IllegalArgumentException refused) {
            JOptionPane.showMessageDialog(this, UiText.inert(refused.getMessage()), "Charts not repaired",
                    JOptionPane.WARNING_MESSAGE);
            return;                                                 // still ambiguous, still all preserved
        }
        // R13-2: a chart made DURING the refusal was never persisted (the save path returns early while
        // definitions are withheld), and the rebuild below clears every tab. Carry those tabs into the
        // repaired list so the person's work is kept and saved, rather than vanishing as a side effect of
        // fixing something else. Their names cannot collide: nextFreeDefaultName reserves saved names too.
        var repairedNames = repaired.stream()
                .map(telamin.fluxtion.audit.analyser.analyser.config.GraphSpec::name)
                .collect(java.util.stream.Collectors.toSet());
        var carried = new java.util.ArrayList<>(repaired);
        for (var live : graphTabs.specs()) {
            if (!repairedNames.contains(live.name())) carried.add(live.withOpen(true));
        }

        config.savedGraphs.clear();
        config.savedGraphs.addAll(carried);
        graphTabs.clearRefusal();
        restoreGraphDefinitions(List.copyOf(config.savedGraphs));
        saveConfigQuietly();
        if (project != null) project.requestSave();
        refreshProjectPanel();
        int kept = carried.size() - repaired.size();
        // sayToStatus, not status.setText: R12-2 landed on main between this branch and here, and an idle
        // follow tick would otherwise wipe the one confirmation that the repair actually happened.
        sayToStatus("Chart names repaired; definitions loaded."
                + (kept > 0 ? " " + kept + " unsaved chart" + (kept == 1 ? "" : "s") + " kept." : ""));
    }

    /** The modal half. Returns null when the person cancels. */
    private java.util.Map<Integer, telamin.fluxtion.audit.analyser.analyser.config.DuplicateChartRepair.Choice>
            askHowToRepairDuplicates(List<telamin.fluxtion.audit.analyser.analyser.config.GraphSpec> saved) {
        var duplicates = telamin.fluxtion.audit.analyser.analyser.config.DuplicateChartRepair.find(saved);
        if (duplicates.isEmpty()) return null;

        JPanel form = new JPanel();
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        form.add(new JLabel("<html>Two or more charts share a name, so none of them can be loaded.<br>"
                + "Choose what happens to each. Nothing is changed until you press OK.</html>"));
        java.util.Map<Integer, JComboBox<String>> actions = new java.util.LinkedHashMap<>();
        java.util.Map<Integer, JTextField> names = new java.util.LinkedHashMap<>();
        for (var duplicate : duplicates) {
            form.add(Box.createVerticalStrut(UiTheme.GAP));
            form.add(UiText.label("\"" + duplicate.name() + "\""));   // SF-2: a chart name
            for (int index : duplicate.indices()) {
                JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
                // what is in it, so a person is not asked to destroy something unnamed
                row.add(UiText.label(telamin.fluxtion.audit.analyser.analyser.config.DuplicateChartRepair
                        .describe(saved.get(index)) + " →"));
                JComboBox<String> action = new JComboBox<>(new String[]{"Choose…", "Rename to", "Delete"});
                JTextField field = new JTextField(duplicate.name(), 16);
                field.setEnabled(false);
                action.addActionListener(e -> field.setEnabled(action.getSelectedIndex() == 1));
                row.add(action);
                row.add(field);
                actions.put(index, action);
                names.put(index, field);
                form.add(row);
            }
        }
        int answer = JOptionPane.showConfirmDialog(this, new JScrollPane(form), "Repair chart names",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (answer != JOptionPane.OK_OPTION) return null;

        var choices = new java.util.LinkedHashMap<Integer,
                telamin.fluxtion.audit.analyser.analyser.config.DuplicateChartRepair.Choice>();
        // R13-5: the row-to-choice step is DuplicateChartRepair.choiceFor, not an if/else here, because
        // nothing could reach it here — mutating it so "Choose…" meant DELETE left every test green.
        // A null contributes no entry, so apply() refuses the partial repair and names the unanswered row.
        actions.forEach((index, action) -> {
            var choice = telamin.fluxtion.audit.analyser.analyser.config.DuplicateChartRepair
                    .choiceFor(action.getSelectedIndex(), names.get(index).getText());
            if (choice != null) choices.put(index, choice);
        });
        return choices;
    }

    /** Legacy global settings can contain duplicates that project/import validation now refuses. */
    private void restoreGraphDefinitions(List<telamin.fluxtion.audit.analyser.analyser.config.GraphSpec> saved) {
        try {
            telamin.fluxtion.audit.analyser.analyser.config.SavedGraphMerge.requireUniqueNames(saved);
        } catch (IllegalArgumentException ambiguous) {
            String source = project.hasProject() ? project.activeFile().toString() : configStore.path().toString();
            // R13-3: this used to send people away to hand-edit a file. There is now a way out in the app,
            // and the assistant's graph verb returns this same text, so it must name the control.
            graphTabs.refuseDefinitions("Charts not loaded: " + ambiguous.getMessage()
                    + ". All definitions are retained. Use Repair names… on the Graph panel to rename or"
                    + " delete the duplicates, or edit them in " + source + " yourself."
                    + " New charts and log inspection remain available.");
            return;
        }
        graphTabs.restore(saved);
    }

    /** M38.4: Project ▸ Run analysis — one item per saved analysis; the rationale is the tooltip. */
    private final JMenu analysesMenu = new JMenu("Run analysis");

    private void rebuildAnalysesMenu() {
        analysesMenu.removeAll();
        analysesMenu.setEnabled(!config.analyses.isEmpty());
        analysesMenu.setToolTipText(config.analyses.isEmpty()
                ? "No saved analyses — declare them in the project profile (analysis.N.*); see the Portable context guide" : null);
        for (telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec a : config.analyses) {
            // SF-2: an analysis is a profile value — its name, parameters and rationale are a project author's
            JMenuItem item = UiText.menuItem(a.name() + (a.parameters().isEmpty() ? "" : "…"));
            item.setToolTipText(UiText.tooltip(a.rationale().isBlank() ? a.steps().size() + " step(s)" : a.rationale()));
            item.addActionListener(e -> runAnalysisFromMenu(a));
            analysesMenu.add(item);
        }
    }

    /** Ask for the parameters an analysis declares (defaults prefilled), then run it off the EDT. */
    private void runAnalysisFromMenu(telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec a) {
        Map<String, String> bind = new java.util.LinkedHashMap<>();
        if (!a.parameters().isEmpty()) {
            JPanel form = new JPanel(new java.awt.GridLayout(0, 2, 8, 4));
            Map<String, JTextField> fields = new java.util.LinkedHashMap<>();
            for (String p : a.parameters()) {
                form.add(UiText.label(p + ":"));
                JTextField f = new JTextField(a.defaults().getOrDefault(p, ""), 32);
                fields.put(p, f);
                form.add(f);
            }
            JPanel box = new JPanel(new BorderLayout(0, 8));
            // SF-2: the rationale was spliced into this markup raw — an <img> in a profile was fetched
            String rationale = a.rationale().isBlank() ? a.steps().size() + " steps" : a.rationale();
            JLabel why = new JLabel("<html><i>" + UiText.escape(rationale) + "</i></html>");
            box.add(why, BorderLayout.NORTH);
            box.add(form, BorderLayout.CENTER);
            int ok = JOptionPane.showConfirmDialog(this, box, "Run analysis: " + a.name(), JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
            if (ok != JOptionPane.OK_OPTION) return;
            fields.forEach((k, f) -> bind.put(k, f.getText()));
        }
        status.setText("Running analysis '" + a.name() + "'…");
        telamin.fluxtion.audit.analyser.analyser.core.Background.run(
                () -> actionControl.runAnalysis(a.name(), bind),
                r -> status.setText(r.ok() ? "Analysis '" + a.name() + "': " + summarise(r) : "Analysis '" + a.name() + "' — " + r.error()),
                err -> status.setText("Analysis '" + a.name() + "' failed: " + err.getMessage()));
    }

    private static String summarise(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult r) {
        Object a = r.toMap().get("analysis");
        if (a instanceof Map<?, ?> m) return String.valueOf(m.get("completed")) + (m.get("stoppedAt") != null ? " — stopped at step " + m.get("stoppedAt") : "");
        return "done";
    }

    private void updateProjectMenuState() {
        rebuildAnalysesMenu();
        saveProjectAsItem.setEnabled(project.hasProject());
        closeProjectItem.setEnabled(project.hasProject());
        updateLifecycleMenu();
        fillRecent(recentProjectsMenu, config.recentProjects,
                path -> requestProject(Path.of(path), telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.EXPLICIT_SWITCH, "recent"));
        if (startPanel != null) {
            startPanel.setRecentProjects(config.recentProjects);
            startPanel.setRecentBundles(config.recentBundles);
        }
    }

    /** The window title carries the project, because "which settings am I using" is easy to lose. */
    private void setTitleForProject() {
        var bundle = sessionSnapshot().bundle();
        String base = project.hasProject()
                // activeLabel, not activeName: several profiles can share a project root and edits
                // auto-save into whichever is active, so the title must say WHICH (#22).
                ? "Fluxtion Audit Log Analyser — " + project.activeLabel()
                : "Fluxtion Audit Log Analyser";
        // #76: a bundle SUPPLIES a project profile, so the label alone reads exactly like the person's own
        // work. Say which bundle, for the session's life, from the session's published fact.
        if (!bundle.fromBundle()) {
            setTitle(base);
            return;
        }
        // ...and say it by the bundle's OWN name. The project label here is the working copy's folder
        // -- "bundle-6f1f46d5f9aa-16834159882839104220" -- which is a temp directory's name and is not
        // something a person can follow or reason about (owner, 2026-09-30). The file they were sent is.
        String named = bundle.source() == null ? project.activeLabel()
                : String.valueOf(java.nio.file.Path.of(bundle.source()).getFileName());
        setTitle("Fluxtion Audit Log Analyser — " + named
                + "  [evidence bundle " + bundle.shortIdentity() + "]");
    }

    /** Write pending project edits and surface a failure once. Called by the debounce timer. */
    private void flushProject() {
        project.flush();
        String err = project.takeError();
        if (project.conflict() != null) {
            // #177: refused because the file changed on disk — a FACT for the session, which offers the choice
            observeProfile(true);
            return;
        }
        if (err != null) {
            status.setText(err);
        }
    }

    /**
     * Two recent lists, not one. A log and a topology are opened for different reasons and neither
     * substitutes for the other, so a single list means scrolling past logs to find a graph — and picking
     * the wrong kind silently does nothing useful.
     */
    private void rebuildRecentMenu() {
        fillRecent(recentMenu, config.recentFiles, this::openLocation);
        fillRecent(recentGraphmlMenu, config.recentGraphml, this::openGraphml);
    }

    private void fillRecent(JMenu menu, List<String> paths, java.util.function.Consumer<String> open) {
        menu.removeAll();
        if (paths.isEmpty()) {
            JMenuItem none = new JMenuItem("(none)");
            none.setEnabled(false);
            menu.add(none);
            return;
        }
        for (String p : paths) {
            JMenuItem item = UiText.menuItem(p);       // SF-2: a recent path — a folder or file name on disk
            item.addActionListener(e -> open.accept(p));
            menu.add(item);
        }
    }

    /** Load a topology and remember it, from wherever it was chosen — menu, recent list or a drop. */
    /**
     * The chooser the offer puts up, or null for the real dialog. A seam rather than a direct call: a
     * frame test drives a project open through the same code a person does, and a modal there would
     * hang it. STATIC, and the same shape as {@code beforeProjectRender}, because the offer can fire
     * during construction (a project restored at startup) -- a per-instance field cannot be set in
     * time, and the first run of this test put a real dialog on the screen. Tests set it; nothing else.
     */
    static volatile java.util.function.BiFunction<String,
            telamin.fluxtion.audit.analyser.analyser.config.ProjectReopen,
            ProjectReopenDialog.Choice> reopenChooser;

    /**
     * O3: offer this project's logs and topologies. A profile holds settings and never session state,
     * so opening a project left the log and the topology closed with nothing on screen to say which
     * ones belonged to it (found in use, 2026-09-30). Nothing is opened unasked.
     */
    private void offerToReopen() {
        var driver = session();
        driver.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectReopenRequested(
                driver.nextOpId(), project.activeFile() == null ? null : project.activeFile().toString(),
                new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectAudience(
                        telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.OperationOrigin.PERSON, offersAllowed())));
    }

    /**
     * Whether an UNASKED offer may raise a modal at all.
     *
     * <p>Off by default, and turned on by the application, so no test can be surprised by a real
     * dialog: the seam is {@code static}, it defaults to the real {@link ProjectReopenDialog}, and a
     * frame suite whose isolated home happens to hold a restored project with a readable recent log
     * would have raised one and hung under a headless CI display. One static field stood between the
     * suite set and a hang (review, 2026-09-30). A test that WANTS the offer installs a chooser, which
     * is itself permission.
     */
    private boolean offersAllowed() {
        return offersEnabled || reopenChooser != null;
    }

    /** The application says it is a real session; nothing else does. */
    public static void enableReopenOffers() {
        offersEnabled = true;
    }

    private static volatile boolean offersEnabled;

    /** True while the constructor is applying a RESTORED project: apply it, do not re-save it. */
    private boolean startingUp;
    /** A restored project is offered its log and topology once the window exists, never before. */
    private boolean offerWhenShown;

    /**
     * What to offer: this project's own logs and topologies, or — when it has none — the machine's.
     *
     * <p>Narrowing to the project alone read well and was useless on the first real machine it met:
     * every recent entry there was inside a bundle working copy, so the offer found nothing and said
     * nothing (found in use, 2026-09-30). Working copies are now excluded outright, and a project
     * with nothing of its own is a reason to widen rather than to go quiet.
     */
    private telamin.fluxtion.audit.analyser.analyser.config.ProjectReopen reopenCandidates() {
        Path root = project.hasProject() ? project.activeFile().getParent() : null;
        if (root != null && ".analyser".equals(String.valueOf(root.getFileName()))) root = root.getParent();
        java.util.function.Predicate<String> exists = path -> Files.isReadable(Path.of(path));
        // the project's OWN places: its directory, and every source root it declares
        List<Path> scopes = new java.util.ArrayList<>();
        if (root != null) scopes.add(root);
        for (String source : effectiveSourceRoots()) {
            try {
                scopes.add(Path.of(source));
            } catch (RuntimeException invalid) {
                // a root that is not a path cannot narrow anything; the list is a person's to edit
            }
        }
        var mine = telamin.fluxtion.audit.analyser.analyser.config.ProjectReopen.forScopes(
                scopes, config.recentFiles, config.recentGraphml, exists);
        var machine = telamin.fluxtion.audit.analyser.analyser.config.ProjectReopen.recent(
                config.recentFiles, config.recentGraphml, exists);
        // ...and each list falls back ON ITS OWN. Falling back only when BOTH were empty meant a
        // project with logs but no topology of its own offered logs and no topology at all, which is
        // exactly the case reported: the topology never loaded because it was never offered.
        return mine.withFallback(machine);
    }

    /**
     * Whether a walkthrough or a spotlight is on screen right now — something the person is being
     * SHOWN, which an unasked modal would interrupt and destroy.
     */
    private boolean showingSomething() {
        return sessionSnapshot().walkPlayback().showing() || !spotlight.lit().isEmpty();
    }

    /** Project ▸ Open recent log and topology… — the same offer, asked for rather than volunteered. */
    private void openRecentPair() {
        sessionInteractive = true;      // a menu item is a person, at the entrance, per the convention
        var candidates = reopenCandidates();
        if (candidates.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "Nothing to reopen yet — no audit log or topology has been opened on this machine "
                            + "outside an evidence bundle's working copy.",
                    "Open recent log and topology", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        offerToReopen(candidates, project.hasProject() ? project.activeLabel() : "this machine");
    }

    private void offerToReopen(telamin.fluxtion.audit.analyser.analyser.config.ProjectReopen candidates,
                               String label) {
        if (candidates.isEmpty() || !offersAllowed()) return;      // nothing to offer, or not ours to ask

        var chooser = reopenChooser;
        var chosen = chooser != null
                ? chooser.apply(label, candidates)
                : ProjectReopenDialog.choose(this, label, candidates);
        applyReopenChoice(chosen);
    }

    private void applyReopenChoice(ProjectReopenDialog.Choice chosen) {
        if (chosen == null) return;
        if (chosen.topology() != null) openGraphml(chosen.topology());
        if (chosen.log() != null) {
            sessionInteractive = true;
            requestOpenLog(chosen.log(), null, OpenRequest.HUMAN);
        }
    }

    private void openGraphml(String path) {
        sessionInteractive = true;      // R3-B1/R4-F2: the Recent-GraphML entrance — a person can answer a dialog
        java.nio.file.Path file = java.nio.file.Path.of(path);
        if (!java.nio.file.Files.isReadable(file)) {
            JOptionPane.showMessageDialog(this, UiText.inert("Cannot read " + path),
                    "Open GraphML", JOptionPane.WARNING_MESSAGE);
            return;
        }
        try { bundleCopies.hold(file); }
        catch (java.io.IOException unavailable) {
            sayToStatus(unavailable.getMessage());
            return;
        }
        topologyPanel.load(file);   // the load listener records it
        if (sideTabs != null) sideTabs.setSelectedComponent(topologyPanel);
    }

    /**
     * Owner hands-on test (2026-10-18): {@code source {bean}} with no design open, for a bean the GRAPH has — the call
     * meant the node's Java class, so the refusal names the call that opens it. The class comes from the processor's
     * source (its field's declared type) or else the loaded GraphML; nothing is opened here.
     */
    private String graphNodeHint(Map<String, Object> params) {
        if (params == null || !params.keySet().equals(java.util.Set.of("bean"))
                || session().processor().designSession.path() != null) return "";
        String bean = String.valueOf(params.get("bean"));
        String fqn = sourceService.fqnForInstance(bean);
        if (fqn == null || fqn.isBlank()) {
            var node = topologyPanel.hasNode(bean) ? topologyPanel.nodeInfo(bean) : null;
            fqn = node == null ? null : node.className();
        }
        return telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.graphNodeHint(bean, fqn);
    }

    /**
     * {@link telamin.fluxtion.audit.analyser.analyser.llm.AppControl} over this frame — the verbs that
     * open files and configure source roots.
     *
     * <p>An inner class rather than {@code MainFrame implements AppControl}: these methods reach the
     * filesystem, and keeping them in one named place makes the app's whole scriptable surface visible
     * at a glance instead of scattered among two hundred UI methods.
     */
    private final class AppControlAdapter implements telamin.fluxtion.audit.analyser.analyser.llm.AppControl {

        @Override public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult follow(boolean on) {
            if (on && loadInFlight)
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Follow was not started: a log is still opening; wait for context.graphPairing.loading to clear");
            if (on && (store == null || !store.supportsFollow() || followPath == null))
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Not following: this reader cannot follow. Open a heap-loaded local file; the Follow toolbar control shows availability.");
            setFollowing(on);
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "opened", Map.of("following", following()));
        }


        @Override public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openDesign(String path) {
            return openDesign(path, () -> true);
        }
        private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openDesign(String path, java.util.function.BooleanSupplier allowed) {
            return readDesign("open", workspace -> workspace.open(path), prepared -> {
                clearSpotlightHere();
                if (!prepared.error().isEmpty()) {
                    sourcePanel.designNote(designNote()); renderProducerFindings(false);
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(prepared.error() + "; roots: " + designFiles().roots());
                }
                var view = prepared.value();
                sourcePanel.showFile(view, designViewNote(view), true); selectSideTab("source");
                renderProducerFindings(false); startDesignFollow();
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "design", session().processor().designSession.echo());
            }, allowed);
        }

        @Override public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult source(Map<String, Object> params) {
            // owner 2026-10-18: {…, text} also returns the chosen lines as data — read-only, the same root check, capped;
            // without it the call and its reply are exactly as before
            boolean lines = params.containsKey("text");
            telamin.fluxtion.audit.analyser.analyser.design.SourceText.Request wanted = null;
            Map<String, Object> selectors = params;
            if (lines) {
                var parsed = telamin.fluxtion.audit.analyser.analyser.design.SourceText.parse(params.get("text"));
                if (!parsed.ok()) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(parsed.error());
                wanted = parsed.request();
                selectors = new java.util.LinkedHashMap<>(params);
                selectors.remove("text");
            }
            final Map<String, Object> select = selectors;
            final telamin.fluxtion.audit.analyser.analyser.design.SourceText.Request request = wanted;
            return readDesign("source", workspace -> workspace.source(select, lines), prepared -> {
                clearSpotlightHere();
                if (!prepared.error().isEmpty()) {
                    String reason = prepared.error() + graphNodeHint(select) + "; roots: " + designFiles().roots()
                            + "; accepted selectors: " + telamin.fluxtion.audit.analyser.analyser.design.DesignWorkspace.SHAPES;
                    sourcePanel.navigationFailed();
                    status.setText(reason);
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(reason);
                }
                var view = prepared.value();
                telamin.fluxtion.audit.analyser.analyser.design.SourceText.Slice slice = null;
                if (request != null) {
                    slice = telamin.fluxtion.audit.analyser.analyser.design.SourceText.slice(view.text(), request, view.line());
                    if (!slice.ok()) {
                        sourcePanel.navigationFailed();
                        status.setText(slice.error());
                        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(slice.error());
                    }
                }
                sourcePanel.showFile(view, designViewNote(view), true); selectSideTab("source");
                Map<String, Object> echo = view.echo();
                if (slice != null) echo.put("text", slice.echo());
                if (view.bean() != null) {
                    echo.put("nodeId", view.bean()); echo.put("recordsRelationship", "unverified");
                    String fqn = view.document() == null ? "" : view.document().beans(view.bean()).getFirst().attr("class");
                    if (fqn.isBlank()) {
                        fqn = sourceService.fqnForInstance(view.bean());
                        if (fqn == null && !sourceService.modelRead()) echo.put("classLookup", "processor source not yet read");
                    }
                    boolean source = false;
                    if (fqn != null) try { designFiles().fqn(fqn); source = true; } catch (java.io.IOException ignored) { }
                    echo.put("source", source);
                    if (fqn != null) echo.put("class", fqn);
                    // A bounded preview, explicitly scoped rather than presented as a full-log total.
                    int count = 0, scanned = store == null ? 0 : Math.min(store.size(), PAIRING_SAMPLE);
                    for (int i = 0; i < scanned; i++) if (store.record(i).nodeLogs().stream().anyMatch(n -> view.bean().equals(n.instanceId()))) count++;
                    echo.put("records", count); echo.put("recordsScanned", scanned);
                    echo.put("recordsExact", store == null || scanned == store.size());
                }
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("source", "source", echo);
            });
        }

        @Override public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openDiagnostics(String path) {
            return openDiagnostics(path, () -> true);
        }
        private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openDiagnostics(String path, java.util.function.BooleanSupplier allowed) {
            return readDesign("open", workspace -> workspace.diagnostics(path), prepared -> {
                renderProducerFindings(true); selectSideTab("reports"); sourcePanel.designNote(designViewNote(sourcePanel.fileView()));
                if (!prepared.error().isEmpty()) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("producer result cleared: " + prepared.error() + "; roots: " + designFiles().roots());
                var result = prepared.value();
                Map<String, Object> echo = new java.util.LinkedHashMap<>(result.relationship(session().processor().designSession.document()));
                echo.put("file", result.file());
                echo.put("findings", result.findings().stream().map(f -> {
                    Map<String, Object> finding = new java.util.LinkedHashMap<>();
                    finding.put("code", f.code()); finding.put("severity", f.severity()); finding.put("message", f.message());
                    finding.put("element", f.element()); finding.put("suggestedFix", f.fix());
                    finding.put("location", telamin.fluxtion.audit.analyser.analyser.design.DiagnosticLocation.resolve(result, f, session().processor().designSession.document(), designFiles(), session().processor().designSession.path()).echo());
                    finding.put("relatedLocation", telamin.fluxtion.audit.analyser.analyser.design.DiagnosticLocation.related(f, session().processor().designSession.document(), designFiles()).echo());
                    return finding;
                }).toList());
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "diagnostics", echo);
            }, allowed);
        }

        @Override public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult discoverDiagnostics() {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "discovered", Map.of(
                    "diagnostics", designFiles().discoverDiagnostics(), "loaded", false, "roots", designFiles().roots()));
        }

        /** The graph echo while a log is still loading; the same words the executor uses for a same-call open. */
        private static final String PAIRING_PENDING =
                telamin.fluxtion.audit.analyser.analyser.ui.ActionExecutor.PAIRING_PENDING;

        /** context's own wording: it IS the place the echo points at, so it cannot point at itself. */
        private static final String PAIRING_PENDING_CONTEXT = "pending — a log is loading; the graph is judged "
                + "against it when the load lands, and the verdict appears here";

        @Override public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult dismissSessionRestore() {
            if (recovery == null || !Boolean.TRUE.equals(session().processor().sessionRecovery.echo().get("available")))
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("No unaccepted session offer is available");
            recovery.dismiss(session().processor().sessionRecovery.generation());
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "restoration", telamin.fluxtion.audit.analyser.analyser.llm.AssistantDisclosure.restoration(
                    session().processor().sessionRecovery.echo()));
        }

        @Override public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult restoreSession() {
            if (recovery == null) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Session recovery is not available");
            if (!Boolean.TRUE.equals(session().processor().sessionRecovery.echo().get("available")))
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("No unaccepted session offer is available; inspect context.restoration");
            recovery.restore(session().processor().sessionRecovery.generation());
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "restoration", telamin.fluxtion.audit.analyser.analyser.llm.AssistantDisclosure.restoration(
                    session().processor().sessionRecovery.echo()));
        }

        @Override
        /**
         * #83: the READ happens on the calling thread, and only the change hops to the event thread.
         *
         * <p>This used to run whole through {@code onEdt}: two SHA-256 passes over every entry and an
         * unzip, on the event thread, with no progress and no way to cancel — a large bundle froze the
         * window and the app looked hung. Every other bundle path already does its reading off the EDT.
         * Nothing here touches Swing until {@link #applyBorrowedSettings}, which is the only part that
         * has to.
         */
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult importFromBundle(
                String path, java.util.List<String> categories) {
            if (SwingUtilities.isEventDispatchThread()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "bundle import must run on a worker thread; no settings were changed");
            }
            var basis = actionExecutor.onEdt(() -> session().processor().activeProject.borrowBasis());
            if (basis == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "import borrows INTO a project; none is open. Use open {project} first, or "
                                + "open {bundle} to work in the bundle itself");
            }
            Path file = Path.of(path.trim());
            if (!Files.isRegularFile(file)) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("no evidence bundle at " + file);
            }
            beforeBundleRead.run();     // a test's hold on the reading half; a no-op in the product
            final String settingsText;
            final Path settingsBase;
            final String identity;
            // Borrowing reads ONE file out of the bundle -- its profile -- so the copy it needs is a
            // scratch one, removed when we are done. It used to unpack into the working-copies
            // directory, which meant a PREVIEW left a full working copy behind while its own echo said
            // "nothing was changed", and the Private settings panel then counted bundles the person had
            // never opened (review, 2026-09-30).
            Path scratch = null;
            try {
                scratch = Files.createTempDirectory("fexp-borrow-");
                var unpacked = telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.unpack(file, scratch);
                if (!unpacked.verification().ok()) {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            "evidence bundle refused: " + unpacked.verification().refusal());
                }
                identity = unpacked.verification().identity();
                Path profile = unpacked.workingCopy().resolve("profile/project.fluxtion-settings");
                if (!Files.isRegularFile(profile)) {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            "the bundle carries no project profile to borrow from");
                }
                settingsText = Files.readString(profile);
                settingsBase = profile.getParent();
            } catch (java.io.IOException | RuntimeException ex) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "could not read the bundle: " + ex);
            } finally {
                deleteTree(scratch);
            }
            return actionExecutor.onEdt(() -> {
                if (!session().processor().activeProject.permitsBorrow(basis)) {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            "the project changed while the bundle was read; no settings were changed");
                }
                var plan = new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare()
                        .preview(settingsText, config, settingsBase);
                Map<String, Object> echo = new java.util.LinkedHashMap<>();
                echo.put("bundle", file.toString());
                echo.put("identity", identity);
                Map<String, Object> offered = new java.util.LinkedHashMap<>();
                plan.summary().forEach((cat, text) -> offered.put(cat.name(), text));
                echo.put("offers", offered);
                if (!plan.machineOnly().isEmpty()) echo.put("ignored", plan.machineOnly());   // P3: never applied
                if (categories == null) {
                    echo.put("applied", false);
                    echo.put("note", "PREVIEW — your settings were not changed, and the scratch copy this "
                            + "read was removed. Name 'categories' to apply. REPORTS carries "
                            + "prose the sender wrote about their data, so it is applied only when named");
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("import", "preview", echo);
                }
                var selected = new java.util.LinkedHashSet<
                        telamin.fluxtion.audit.analyser.analyser.config.SettingsShare.Category>();
                List<String> unknown = new java.util.ArrayList<>();
                for (String name : categories) {
                    var match = telamin.fluxtion.audit.analyser.analyser.config.SettingsShare.CATEGORIES_BY_NAME
                            .get(name == null ? "" : name.trim().toUpperCase(java.util.Locale.ROOT));
                    if (match == null) unknown.add(String.valueOf(name));
                    else selected.add(match);
                }
                if (!unknown.isEmpty()) {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            "not a category this bundle can carry: " + unknown + " — a bundle holds "
                                    + telamin.fluxtion.audit.analyser.bundle.BundleProfile.CATEGORIES);
                }
                selected.retainAll(plan.present());
                if (selected.isEmpty()) {
                    echo.put("applied", false);
                    echo.put("note", "none of the named categories is in this bundle");
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("import", "preview", echo);
                }
                applyBorrowedSettings(plan, selected);
                echo.put("applied", true);
                echo.put("categories", selected.stream().map(Enum::name).toList());
                echo.put("into", project.activeFile().toString());
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("import", "applied", echo);
            });
        }

        /**
         * The only part of a borrow that must be on the event thread: it changes the config and
         * re-renders. #83 — verification and unzip run on the worker; preview and apply read live config on the EDT. Reading a
         * large bundle on the EDT froze the window.
         */
        private void applyBorrowedSettings(
                telamin.fluxtion.audit.analyser.analyser.config.SettingsShare.ImportPlan plan,
                java.util.Set<telamin.fluxtion.audit.analyser.analyser.config.SettingsShare.Category> selected) {
            // Called only inside ActionExecutor.onEdt, after its cancellation guard and the node's basis check.
            new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare().apply(plan, selected, config);
            if (selected.contains(telamin.fluxtion.audit.analyser.analyser.config.SettingsShare.Category.GRAPHS)) {
                restoreGraphDefinitions(List.copyOf(config.savedGraphs));
            }
            onConfigChanged();
            refreshProjectPanel();
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openBundle(String path) {
            if (path == null || path.isBlank()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("'bundle' is empty");
            }
            Path file = Path.of(path.trim());
            if (!Files.isRegularFile(file)) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "no evidence bundle at " + file);
            }
            loadExperiment(file);
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            echo.put("bundle", file.toString());
            // Verification and the open run off the event thread, exactly as a log open does, so the
            // verb returns before either lands. Nothing judged in THIS call was judged against the
            // bundle; context {project} carries identity, notes, limits and the source anchor once it has.
            echo.put("verifying", true);
            echo.put("next", "read context {sections:[\"project\"]} for project.bundle once it lands");
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "bundle", echo);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openLog(String path) {
            return openLog(path, null, null);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openLog(String path, String format) {
            return openLog(path, format, null);
        }

        /**
         * M35.9: the request is built HERE, from the verb's own params, and travels with the load.
         * There is no field to set before or clear after — a failed pre-check simply never builds it.
         */
        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openLog(String path, String format,
                                                                               String provenance) {
            if (path == null || path.isBlank()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("'log' is empty");
            }
            OpenRequest request = new OpenRequest(true, provenance, OpenRequest.Launch.NONE, ActionExecutor.assistantOrigin(),
                    hostedOutputOrigin(path, telamin.fluxtion.audit.analyser.analyser.session.ProjectOutputsState.Kind.LOG));
            // M35.7: no modal on this path
            if (format != null && !format.isBlank()) {
                java.nio.file.Path f = java.nio.file.Path.of(path);
                if (readerRegistry.readerFor(f, format) == null) {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            "no installed reader has format '" + format + "' — installed: "
                                    + readerRegistry.describeReaders());
                }
                requestOpenLog(path, format, request);
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "applied",
                        java.util.Map.of("log", path, "format", format, "loading", true));
            }
            if (!S3Source.isS3(path) && !Files.isReadable(Path.of(path))) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "cannot read log '" + path + "'");
            }
            openLocation(path, request);
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            echo.put("path", path);
            // the load runs on the background executor and lands in onLoaded; the verb returns before
            // it does. Saying so lets a caller (and the executor combining this with a graphml open)
            // know that nothing judged in this call was judged against THIS log.
            echo.put("loading", true);
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "log", echo);
        }

        @Override
        public String qualifyPublishedPairing(java.util.Map<String, Object> coverageEcho) {
            // M44.4c: the comparison is a fact for the session, which binds it to the pair it names — the identity the
            // coverage verb captured BEFORE its scan — or refuses it as stale. Round 3's N2 rules (a narrower comparison
            // never replaces a wider one) live in PairingQualifications, now held by the session's pairingQualifier.
            var driver = session;
            if (driver == null || !(coverageEcho.get(ActionExecutor.PAIR_LOG_GENERATION) instanceof Long generation)
                    || !(coverageEcho.get(ActionExecutor.PAIR_GRAPH_REVISION) instanceof Long revision)) {
                return null;                          // no pair identity, no qualification: never bind by guesswork
            }
            driver.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.MembershipCompared(generation, revision, coverageEcho));
            return driver.processor().pairingQualifier.lastSaid();
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult discoverGraphs() {
            var result = discoverGraphs0();
            java.util.List<Map<String, Object>> found = new java.util.ArrayList<>();
            for (var c : result.candidates()) {
                found.add(c.toMap());
            }
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            echo.put("roots", java.util.List.copyOf(config.sourceRoots));
            echo.put("candidates", found);
            echo.put("copyGroups", result.copyGroups().stream().map(g -> g.toMap()).toList());
            echo.put("ranked", store != null);
            if (store == null) {
                echo.put("note", "no log is open, so these are listed but NOT ranked — there is "
                        + "nothing to judge fit against");
            }
            if (result.truncated()) echo.put("truncated", true);
            if (!result.notes().isEmpty()) echo.put("warnings", result.notes());
            // M35.4's whole point, said where an agent will read it
            echo.put("opened", "nothing — this lists candidates; open one with open {graphml}");
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "discover", echo);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult close(String what) {
            sessionInteractive = false;     // R3-B1: this operation's audience is the socket, whatever came before
            String w = what == null ? "" : what.trim().toLowerCase(java.util.Locale.ROOT);
            boolean hadLog = store != null;
            boolean hadGraph = topologyPanel.hasGraph();
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            switch (w) {
                // M44.3b: each is a REQUEST the processor hears before the adapter acts. A close covering the
                // log supersedes a pending open, and the echo SAYS so — an agent that closed during a load
                // must not be left wondering whether the log it no longer wants is still on its way.
                case "log" -> {
                    String superseded = requestClose(telamin.fluxtion.audit.analyser.analyser.session
                            .SessionEvents.CloseRequested.Target.LOG);
                    closeLog(); echo.put("closed", "log");
                    if (superseded != null) echo.put("supersededPendingOpen", superseded);
                }
                case "graph", "graphml" -> {
                    requestClose(telamin.fluxtion.audit.analyser.analyser.session
                            .SessionEvents.CloseRequested.Target.GRAPH);
                    closeGraph(); echo.put("closed", "graph");
                }
                case "all", "both" -> {
                    String superseded = requestClose(telamin.fluxtion.audit.analyser.analyser.session
                            .SessionEvents.CloseRequested.Target.ALL);
                    resetAll(); echo.put("closed", "all");
                    if (superseded != null) echo.put("supersededPendingOpen", superseded);
                }
                case "project" -> {
                    // M35.8: the way back from open {project} when what was in force before it was
                    // "your own settings" — there is no path to name for that, so it needs a verb.
                    // Its echo is its own: the `kept` sentence below is FALSE here, because leaving a
                    // project is exactly the act that swaps the profile-state categories.
                    if (!project.hasProject()) {
                        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                                "no project is open — these are already your own settings");
                    }
                    String was = project.activeName();
                    Path wasFile = project.activeFile();
                    String wasPath = wasFile.toString();
                    var before = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.snapshot(config);
                    // The processor decides that leaving a project ends the session, and the adapter
                    // records what it actually closed while doing it — so the echo below reports
                    // outcomes rather than a prediction made before the switch.
                    if (!requestProject(wasFile, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.CLOSE, "socket", false)) {
                        // F1: held — nothing was closed; the person is asked to save the edits elsewhere or discard them
                        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(sessionProblem);
                    }
                    Map<String, Object> closedEcho = sessionEndEcho();
                    var after = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.snapshot(config);
                    echo.put("closed", "project");
                    echo.put("project", was);
                    echo.put("now", "your own settings — the ones in force before any project was opened");
                    echo.put("replaced", replacedCounts(before, after));
                    echo.putAll(closedEcho);
                    echo.put("reversible", "open {project: \"" + wasPath + "\"} puts it back"
                            + (closedEcho.get("closed") instanceof Map<?, ?> c && !c.isEmpty()
                                    ? " — the settings, not the session: reopen what `closed` names" : ""));
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "applied", echo);
                }
                default -> {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            "close takes 'log', 'graph', 'all' or 'project', got '" + what + "'");
                }
            }
            // M26.4: say what was actually there, so a no-op close does not read as a success
            echo.put("logWasOpen", hadLog);
            echo.put("graphWasOpen", hadGraph);
            if (!hadLog && !hadGraph) echo.put("note", "nothing was open");
            echo.put("kept", "named graphs, focuses, source roots and reports are profile state and "
                    + "survive; anything that can no longer resolve says so rather than vanishing");
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "applied", echo);
        }

        /**
         * M35.8 — a route to machinery that exists: {@code project.open} never throws and
         * the session processor already closes the log and graph. What is NEW is the echo, and the echo
         * is the whole safety story: this verb APPLIES (a modal cannot be answered at the socket —
         * M35.7), so what it replaced, what it closed and how to undo it must all be in the answer.
         * The request is made NON-interactive for that reason: a failed load comes back as text.
         */
        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openProject(String path) {
            return openProject(path, false);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openProject(String path, boolean reload) {
            if (path == null || path.isBlank()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("'project' is empty");
            }
            Path given = Path.of(path.trim());
            Path file = Files.isDirectory(given)
                    ? telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(given)
                    : given;
            if (!Files.isRegularFile(file)) {
                // named, not thrown: the same degradation ProjectProfile.load promises, one step earlier
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "project settings not found: " + file
                                + (Files.isDirectory(given) ? " (a project directory carries "
                                + telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.CANONICAL_RELATIVE
                                + ")" : ""));
            }
            Path active = project.activeFile();
            Path target = file.toAbsolutePath().normalize();
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            if (active != null && active.toAbsolutePath().normalize().equals(target) && reload) {
                // #177: read the open profile from disk again. The session decides and performs it (profileOnDisk);
                // the log and graph stay open, because this is the same project, not a switch.
                lastProfileReplaced = null;
                postProfileChoice(telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.identityKey(active),
                        telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileChoice.RELOAD, "socket");
                var disk = session().processor().profileOnDisk.state();
                Object last = disk == null ? null : disk.get("last");
                echo.put("project", project.activeName());
                echo.put("settings", active.toString());
                echo.put("alreadyActive", true);
                echo.put("reloaded", lastProfileReplaced != null);
                if (lastProfileReplaced != null) {
                    echo.put("replaced", replacedCounts(
                            (telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.Snapshot) lastProfileReplaced[0],
                            (telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.Snapshot) lastProfileReplaced[1]));
                }
                if (last != null) echo.put("note", last);
                echo.put("kept", "the log and graph stay open: a reload re-reads this project's settings, it is not a switch");
                if (lastProfileReplaced == null) {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            last == null ? "the profile was not reloaded" : String.valueOf(last));
                }
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "opened", echo);
            }
            if (active != null && active.toAbsolutePath().normalize().equals(target)) {
                // Re-opening the active project would flush its in-memory state OVER the file and read
                // it back — nothing changes, but the session would end for nothing. Say so instead.
                echo.put("project", project.activeName());
                echo.put("settings", active.toString());
                echo.put("alreadyActive", true);
                echo.put("note", "nothing replaced and nothing closed — this project is already in force, "
                        + "and its edits auto-save; open {project, reload: true} reads the file again if it was "
                        + "edited outside the analyser");
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "opened", echo);
            }
            String previousName = project.hasProject() ? project.activeName() : null;
            String previousPath = active == null ? null : active.toString();
            var before = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.snapshot(config);

            // M35.5's rule now lives in the processor: an EXPLICIT_SWITCH ends the session. Not
            // interactive, so a failed load is returned rather than shown — a modal cannot be answered
            // at the socket (M35.7).
            if (!requestProject(file, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.EXPLICIT_SWITCH, "socket", false)) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(sessionProblem);
            }
            echo.putAll(switchEcho(file, previousName, previousPath, before, false));
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "opened", echo);
        }

        /**
         * The M35.8 echo of a project that is now in force: what it replaced, what it closed, and the call that puts
         * the settings back. Read AFTER the transition, so it reports outcomes.
         */
        private Map<String, Object> switchEcho(Path file, String previousName, String previousPath,
                                               telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.Snapshot before,
                                               boolean created) {
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            Map<String, Object> closedEcho = sessionEndEcho();
            var after = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.snapshot(config);
            echo.put("project", project.activeName());
            echo.put("settings", file.toString());
            echo.put("replaced", replacedCounts(before, after));
            echo.putAll(closedEcho);
            echo.put("previous", previousName == null ? "your own settings" : previousName);
            // review N1: "reversible" and "closed" are individually true and jointly misleading — the
            // SETTINGS come back in one call, the log and graph do not (they are named in `closed`)
            String notTheSession = closedEcho.get("closed") instanceof Map<?, ?> c && !c.isEmpty()
                    ? " — the settings, not the session: reopen what `closed` names" : "";
            echo.put("reversible", (created
                    ? (previousPath != null ? "open {project: \"" + previousPath + "\"}" : "open {close: \"project\"}")
                            + " restores the settings in force before; the created files stay"
                    : previousPath != null
                    ? "open {project: \"" + previousPath + "\"} puts it back"
                    : "open {close: \"project\"} puts your own settings back") + notTheSession);
            return echo;
        }

        /**
         * M73 — {@code open {project, create}}: the preview ({@code create: true}) and the apply ({@code create: {…}}).
         *
         * <p>The READ happens on the calling thread — discovery walks the directory (skills to depth 7, GraphML to
         * depth 12) and must not freeze the window — and only the request hops to the event thread, where the session
         * decides. The preview never enters the session: it is a read with no state change. The gap between observing
         * and submitting is covered by {@code CREATE_NEW} and the digest check (spec §4, [R r2-6]).
         */
        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult createProject(String dir, Object create) {
            if (SwingUtilities.isEventDispatchThread()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "open {project, create} reads the directory on a worker thread; nothing was created");
            }
            if (dir == null || dir.isBlank()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("'project' is empty");
            }
            Path given = Path.of(dir.trim());
            boolean preview = Boolean.TRUE.equals(create);
            if (preview && !Files.isDirectory(given)) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        given + " is not an existing directory — create it first, then preview; nothing was read");
            }
            Path root = CreateProjectObservation.realDir(given);
            NewProjectDiscovery.Offer offer = Files.isDirectory(given) ? NewProjectDiscovery.discover(root) : null;
            // the filesystem only, on this thread; the config-derived facts are the event thread's (review m3)
            var observed = CreateProjectObservation.facts(given, offer, null);
            if (preview) {
                var facts = actionExecutor.onEdt(() -> CreateProjectObservation.withConfig(observed, config));
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "createPreview",
                        CreateProjectObservation.preview(offer, facts));
            }
            if (!(create instanceof Map<?, ?> chosen)) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "'create' is true (preview) or an object (apply)");
            }
            var selection = CreateProjectObservation.fromSocket(chosen);
            Path file = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(root);
            return actionExecutor.onEdt(() -> {
                var facts = CreateProjectObservation.withConfig(observed, config);
                var request = new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CreateRequest(facts, selection);
                Path active = project.activeFile();
                String previousName = project.hasProject() ? project.activeName() : null;
                String previousPath = active == null ? null : active.toString();
                var before = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.snapshot(config);
                if (!requestProject(file, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.CREATE,
                        "socket", false, request) || sessionCreated == null) {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            sessionProblem == null ? "the project was not created" : sessionProblem);
                }
                Map<String, Object> echo = switchEcho(file, previousName, previousPath, before, true);
                echo.put("created", sessionCreated);
                if (!facts.namedProfiles().isEmpty()) echo.put("namedProfiles", facts.namedProfiles());
                echo.put("next", "read each adopted skill's file before acting — they are this project's runbooks "
                        + "(context.runbooks lists them); open a graph with open {graphml}");
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "opened", echo);
            });
        }

        /**
         * What a session boundary is about to close, WITH paths — so the answer carries what is needed
         * to reopen them, not just the fact that they went (M35.5 made the closing a rule; this makes
         * it reversible from the echo).
         */
        private Map<String, Object> sessionEndEcho() {
            // M44: this used to be called BEFORE the switch and list what was about to close — a
            // prediction, and one that would have been wrong on every path where the transition did not
            // proceed. It is now called AFTER, and reads what the adapter recorded closing.
            Map<String, Object> closed = new java.util.LinkedHashMap<>(sessionClosed);
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("closed", closed);
            out.put("closedWhy", closed.isEmpty()
                    ? "nothing was open"
                    : "a project is a session boundary (M35.5): its settings change underneath the log, "
                            + "so the log and graph go with it — reopen them inside the new project");
            return out;
        }

        /**
         * Before/after counts for every category a project owns — {@code ProjectProfile.PROJECT_SCOPED},
         * spelled out. A switch that says "project loaded" and nothing else leaves the caller to
         * discover from a failing source lookup that its three roots became one.
         */
        private Map<String, Object> replacedCounts(
                telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.Snapshot before,
                telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.Snapshot after) {
            Map<String, Object> r = new java.util.LinkedHashMap<>();
            r.put("sourceRoots", counts(before.sourceRoots().size(), after.sourceRoots().size()));
            r.put("mavenRepos", counts(before.mavenRepos().size(), after.mavenRepos().size()));
            r.put("eventProcessors", counts(before.eventProcessorFqns().size(), after.eventProcessorFqns().size()));
            Map<String, Object> sel = new java.util.LinkedHashMap<>();
            sel.put("before", blankToNull(before.selectedEventProcessor()));
            sel.put("after", blankToNull(after.selectedEventProcessor()));
            r.put("selectedEventProcessor", sel);
            r.put("namedGraphs", counts(before.savedGraphs().size(), after.savedGraphs().size()));
            r.put("namedFocuses", counts(before.namedFocuses().size(), after.namedFocuses().size()));
            r.put("reports", counts(before.reports().size(), after.reports().size()));
            r.put("hiddenColumns", counts(before.hiddenColumns().size(), after.hiddenColumns().size()));
            return r;
        }

        private static Map<String, Object> counts(int before, int after) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("before", before);
            m.put("after", after);
            return m;
        }

        private static String blankToNull(String s) {
            return s == null || s.isBlank() ? null : s;
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openGraphml(String path) {
            sessionInteractive = false;     // R3-B1
            if (path == null || path.isBlank()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("'graphml' is empty");
            }
            Path file = Path.of(path);
            OpenRequest.OutputOrigin outputOrigin = hostedOutputOrigin(path,
                    telamin.fluxtion.audit.analyser.analyser.session.ProjectOutputsState.Kind.GRAPHML);
            if (!Files.isReadable(file)) {
                // A relative path resolves against this process's working directory, never the project: say so,
                // or a model reports that the (committed) GraphML "does not exist".
                String why = file.isAbsolute() ? "" : "; a relative path resolves against the analyser's working "
                        + "directory (" + Path.of("").toAbsolutePath() + "), not a project"
                        + (project.hasProject() ? " — the open project is "
                                + telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile()) : "")
                        + ". Pass an absolute path";
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "cannot read graphml '" + path + "'" + why);
            }
            try { bundleCopies.hold(file); }
            catch (java.io.IOException unavailable) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(unavailable.getMessage());
            }
            long openingsBefore = session().processor().openGraph.openings();
            topologyPanel.load(file);
            if (!topologyPanel.hasTopology() || session().processor().openGraph.openings() == openingsBefore) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "not a readable Fluxtion .graphml: " + path);
            }
            if (outputOrigin != null && topologyPanel.loadedGraphSha256() != null && outputStillMatches(outputOrigin.file())) {
                String actual = sessionSnapshot().graphPath();
                try {
                    if (actual != null && outputOrigin.file().pathKey().equals(telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(
                            Path.of(actual).toRealPath().toString()))) session().post(
                            new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.HostedProjectOutputOpened(
                                    outputOrigin.watch(), outputOrigin.projectGeneration(), outputOrigin.generation(),
                                    outputOrigin.ticket(), outputOrigin.file()));
                } catch (java.io.IOException | RuntimeException unknown) { /* no proven successful file, no receipt */ }
            }
            if (sideTabs != null) sideTabs.setSelectedComponent(topologyPanel);
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            echo.put("path", path);
            // M46 A3: this used to be one key, `nodes`, holding the AUTHORED count — 10 for the demo
            // graph the status bar calls 20 nodes. Beside a pairing verdict it read as the graph's size
            // and corroborated a wrong verdict. Two facts, two names; no key left that means either.
            echo.put("graphNodes", topologyPanel.graphNodeCount());
            echo.put("authoredNodes", topologyPanel.authoredNodeIds().size());
            // M68.1 (D-E10): say how "authored" was decided — declared by the graph, inferred from class
            // names, or mixed — so the count can be checked rather than taken on trust
            echo.put("authorshipBasis", telamin.fluxtion.audit.analyser.analyser.topology.Scaffolding
                    .authorshipBasis(topologyPanel.fullTopology()));
            echo.put("copyComparison", graphCopyComparison());
            if (loadInFlight) {
                // A log is still loading (openLog returns before its load lands). Judging now would
                // compare this graph with the PREVIOUS log, or with none — the 2026-09-16 session
                // report saw both: "no log is open" on a first open, and the old log's node count on a
                // re-open. onLoaded re-judges the opened graph against the log that lands.
                // Review B1: the verdict in force was about the previous pair, so it goes with it —
                // otherwise context and the topology note attached graph A's verdict to graph B.
                publishPairing();                     // the snapshot is pending: no verdict about the previous pair
                updateLifecycleMenu();
                echo.put("pairing", PAIRING_PENDING);
                echo.put("loading", true);
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok(
                        "open", "graphml", echo);
            }
            var pairing = judgeOpenedGraph();      // M35.3 — say at once whether it fits this log
            updateLifecycleMenu();
            if (pairing == null) {
                echo.put("pairing", store == null
                        ? "no log is open — nothing to check this graph against"
                        : "no graph loaded");
            } else {
                echo.put("appliesToOpenLog", pairing.applies());
                echo.put("loggedNodes", pairing.logged());
                echo.put("declaredByGraph", pairing.matched());
                echo.putAll(pairing.facts());
                echo.put("verdict", pairing.reason() + (pairing.applies() ? ""
                        : " — kept anyway, because you opened it deliberately (M35.3). A stale "
                                + "graph is only closed when a LOG arrives and finds it there."));
            }
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok(
                    "open", "graphml", echo);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult selectProcessor(String fqn) {
            sessionInteractive = false;     // R3-B1
            if (fqn == null || fqn.isBlank()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("'processor' is empty");
            }
            if (sourceService.sourceForFqn(fqn).isEmpty()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "no source for '" + fqn + "' under the configured roots");
            }
            config.selectedEventProcessor = fqn;
            sourceService.select(fqn);
            onConfigChanged();
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok(
                    "open", "processor", Map.of("fqn", fqn));
        }

        @Override
        public List<String> sourceRoots() {
            return List.copyOf(config.sourceRoots);
        }

        /** M64: light or put out the spotlight. The resolution is pure ({@link SpotlightTarget}); this only supplies the frame. */
        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult spotlight(Map<String, Object> params) {
            if (params != null && SpotlightTarget.hasJava(params))
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Use asynchronous Java spotlight preparation");
            return applySpotlight(params == null ? Map.of() : params);
        }

        @Override
        public java.util.concurrent.CompletableFuture<telamin.fluxtion.audit.analyser.analyser.llm.ActionResult> prepareJavaSpotlight(
                Map<String, Object> params, Runnable revealRows) {
            return prepareJavaSpotlightHere(params, revealRows);
        }

        @Override
        public java.util.List<String> spotlightLit() {
            return spotlight.lit().stream().map(SpotlightOverlay.Lit::target).toList();
        }

        /** M64 D-SP3: a view-changing verb is about to run. */
        @Override
        public void clearSpotlight() {
            clearSpotlightHere();
        }

        /** M48.7: the socket's half of the handoff write path — the same rules as the menu's, attributed to the agent. */
        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult handoff(Map<String, Object> params) {
            var refused = handoff.apply(params == null ? Map.of() : params,
                    telamin.fluxtion.audit.analyser.analyser.llm.CanvasHandoff.Author.AGENT, java.time.Instant.now());
            if (refused.isPresent()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(refused.get());
            }
            refreshProjectPanel();          // one state, two renderings: the person sees what the agent wrote
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "handoff",
                    handoff.toContext(project.hasProject()));
        }

        /** M38.4 D-C5: bind, then run each step through the socket's own dispatcher; stop at the first failure. */
        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult runAnalysis(String name, Map<String, String> bindings) {
            telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec spec = config.analyses.stream()
                    .filter(a -> a.name().equals(name)).findFirst().orElse(null);
            if (spec == null) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("no saved analysis named '" + name
                        + "' — saved: " + config.analyses.stream().map(telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec::name).toList());
            }
            List<String> missing = spec.unbound(bindings);
            if (!missing.isEmpty()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("analysis '" + name + "' needs "
                        + missing + " — pass bind: {" + String.join(": …, ", missing) + ": …}; these parameters have no default");
            }
            // review F1: project-relative paths in open/source_root steps resolve against THIS project's root
            var bound = telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec.resolvePaths(spec.bind(bindings),
                    project.hasProject() ? telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile()) : null);
            var run = telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec.run(bound, step -> {
                telamin.fluxtion.audit.analyser.analyser.llm.ActionResult r =
                        actionExecutor.render(step.action(), new java.util.LinkedHashMap<>(step.params()));
                // Opening a log is ASYNCHRONOUS (the docs tell agents to read `context` after it). A sequence
                // cannot be told that: step 2 on a log step 1 has not finished loading fails with "no log is
                // loaded" — seen on the first live run. So an open step waits for its load to settle, success
                // or failure, before the next step runs.
                if (r.ok() && step.action().equals("open")
                        && (step.params().get("log") != null || step.params().get("logs") != null)) {
                    long deadline = System.currentTimeMillis() + 120_000;
                    while (loadInFlight && System.currentTimeMillis() < deadline) {
                        try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                    }
                    if (loadInFlight) {
                        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("the log did not finish loading within 120s");
                    }
                    if (store == null) {
                        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("the log failed to load — "
                                + status.getText());
                    }
                }
                return r;
            });
            Map<String, Object> echo = new java.util.LinkedHashMap<>();
            echo.put("analysis", name);
            echo.put("rationale", spec.rationale());
            List<Map<String, Object>> steps = new ArrayList<>();
            for (var sr : run.steps()) {
                Map<String, Object> one = new java.util.LinkedHashMap<>();
                one.put("step", sr.index());
                one.put("action", sr.action());
                one.put("ok", sr.ok());
                if (sr.error() != null) one.put("error", sr.error());
                steps.add(one);
            }
            echo.put("steps", steps);
            echo.put("completed", run.steps().stream().filter(telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec.StepResult::ok).count()
                    + "/" + bound.size() + " steps");
            if (!run.completed()) {
                echo.put("stoppedAt", run.stoppedAt());                       // review N2: which step failed…
                echo.put("skipped", bound.size() - run.steps().size());     // …and how many never ran, so the
                echo.put("note", "the steps before " + run.stoppedAt() + " HAVE changed the view; the rest did not run");   // viewer's state is knowable
            }
            refreshProjectPanel();
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "analysis", echo);
        }


        @Override
        public Path projectRoot() {
            return MainFrame.this.projectRoot();
        }

        @Override
        public boolean addSourceRoot(String path) {
            if (path == null || path.isBlank()) return false;
            Path dir = Path.of(path);
            if (!Files.isDirectory(dir)) return false;
            String canonical = dir.toAbsolutePath().normalize().toString();
            if (!config.sourceRoots.contains(canonical)) config.sourceRoots.add(canonical);
            onConfigChanged();
            // Adding a root IS the statement "the code is here". Inference runs when a log is opened, so
            // a root added afterwards would otherwise leave the processor unresolved and every
            // source-navigation attempt reporting "no source mapping" with the source sitting right there.
            inferAndPopulateSource();
            return true;
        }

        @Override
        public boolean removeSourceRoot(String path) {
            if (path == null) return false;
            String canonical = Path.of(path).toAbsolutePath().normalize().toString();
            boolean removed = config.sourceRoots.remove(canonical) || config.sourceRoots.remove(path);
            if (removed) onConfigChanged();
            return removed;
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult screenshot(String path, String scope) {
            if (path == null || path.isBlank()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("'path' is required");
            }
            // Refuse before opening a menu, taking focus, exposing native bounds, or creating a file.
            if (captureContainsPrivateHistory()) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "Picture unavailable while private history is visible. Return to the workspace and close recent-file menus.");
            }
            // menu:<Name> opens a top-level menu and leaves it open, so a NATIVE screen capture of the
            // returned windowBounds includes the popup. The painted fallback cannot: a Swing popup is a
            // separate layer, not part of the content pane's paint. menu:close puts it back.
            String requested = scope == null ? "window" : scope.toLowerCase(java.util.Locale.ROOT);
            if (requested.startsWith("menu:")) {
                String which = scope.substring("menu:".length());
                if ("close".equalsIgnoreCase(which)) {
                    javax.swing.MenuSelectionManager.defaultManager().clearSelectedPath();
                } else {
                    javax.swing.JMenu menu = topLevelMenu(which);
                    if (menu == null) {
                        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                                "no menu '" + which + "' — try one of " + topLevelMenuNames());
                    }
                    // the canonical way to open a menu programmatically: hand the selection manager
                    // the full path. setPopupMenuVisible alone highlights the title without laying the
                    // popup out, which looks right in the app and is empty in a capture.
                    javax.swing.MenuSelectionManager.defaultManager().setSelectedPath(
                            new javax.swing.MenuElement[]{getJMenuBar(), menu, menu.getPopupMenu()});
                }
            }
            // Raise the window before reporting bounds. A native capture of those bounds photographs
            // whatever is ON SCREEN there — so any window sitting on top of the analyser lands in the
            // image, and a documentation screenshot is exactly where someone else's browser tabs must
            // never appear. CLAUDE.md rule 1 exists because a text sweep cannot see inside a PNG.
            toFront();
            requestFocus();
            try {
                java.awt.Desktop desktop = java.awt.Desktop.getDesktop();
                if (desktop.isSupported(java.awt.Desktop.Action.APP_REQUEST_FOREGROUND)) {
                    desktop.requestForeground(true);
                }
            } catch (RuntimeException ignored) {
                // headless or unsupported platform: toFront() is the best we can do
            }

            java.awt.Component target = switch (requested) {
                case "topology" -> topologyPanel;
                case "records" -> tablePanel;
                default -> getContentPane();
            };
            if (target.getWidth() <= 0 || target.getHeight() <= 0) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "nothing to capture — the window has no size yet");
            }
            try {
                java.awt.image.BufferedImage img = composeImage(target);
                Path out = Path.of(path);
                if (out.getParent() != null) Files.createDirectories(out.getParent());
                javax.imageio.ImageIO.write(img, "png", out.toFile());
                // The window's position on screen, so a caller that DOES have the OS screen-recording
                // permission can take a native capture (with the title bar) of exactly this window —
                // `screencapture -R x,y,w,h`. Painting cannot draw the title bar; the window server owns it.
                java.awt.Rectangle onScreen = new java.awt.Rectangle(getLocationOnScreen(), getSize());
                Map<String, Object> wrote = new java.util.LinkedHashMap<>();
                wrote.put("path", out.toAbsolutePath().toString());
                wrote.put("width", img.getWidth());
                wrote.put("height", img.getHeight());
                wrote.put("windowBounds", Map.of("x", onScreen.x, "y", onScreen.y,
                        "width", onScreen.width, "height", onScreen.height));
                // menu:<Name> — WHERE each item of the open menu is, relative to windowBounds. A native capture
                // of those bounds shows the popup; this says where in it "New project from template…" is, so a
                // caller can point at an item instead of describing it. (It is also what a future
                // spotlight target for menu items would measure — tracker M64.11.)
                if (requested.startsWith("menu:") && !requested.equals("menu:close")) {
                    javax.swing.JMenu open = topLevelMenu(scope.substring("menu:".length()));
                    if (open != null) wrote.put("menuItems", menuItemBounds(open, onScreen));
                }
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("screenshot", "wrote", wrote);
            } catch (java.io.IOException e) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "could not write " + path + ": " + e.getMessage());
            }
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult exportFinding(
                String path, Integer recordIndex, String title, String graph, boolean withTopology) {
            return MainFrame.this.exportFinding(path, recordIndex, title, graph, withTopology);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult report(
                java.util.Map<String, Object> params, String resolvedPath) {
            return MainFrame.this.reportVerb(params, resolvedPath, null);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult report(
                java.util.Map<String, Object> params, String resolvedPath,
                telamin.fluxtion.audit.analyser.analyser.mcp.McpTools.ReportAdmission admission) {
            return MainFrame.this.reportVerb(params, resolvedPath, admission);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult walk(java.util.Map<String, Object> params) {
            return walkVerb.run(params);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult walkReel(
                java.util.Map<String, Object> params, String resolvedPath) {
            return MainFrame.this.walkReelVerb(params, resolvedPath);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult captureBundle(String path, String notes, Long from, Long to) {
            return requestCapture(path, notes, from, to, "action socket");
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult captureBundle(String path, String notes, Long from, Long to,
                                                                                       String replay) {
            return requestCapture(path, notes, from, to, replay, "action socket");
        }

        @Override

        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openLogs(java.util.List<String> paths) {
            return openLogs(paths, null);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult openLogs(java.util.List<String> paths,
                                                                                String provenance) {
            java.util.List<java.nio.file.Path> files = new java.util.ArrayList<>();
            for (String p : paths) {
                java.nio.file.Path f = java.nio.file.Path.of(p);
                if (!java.nio.file.Files.isRegularFile(f)) {
                    return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                            "'" + p + "' is not a readable file");
                }
                files.add(f);
            }
            try {
                var set = telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.resolve(files);
                // M35.9: this path never set the socket flag, so its time-order modal fired on agents
                requestOpenRolledSet(set, OpenRequest.socket(provenance, ActionExecutor.assistantOrigin()));
                // async; the echo reports what was decided NOW
                Map<String, Object> echo = new java.util.LinkedHashMap<>();
                echo.put("files", set.ordered().stream()
                        .map(s -> s.file().getFileName().toString()).toList());
                echo.put("order", "by content — each file's first timed logTime (names never order)");
                if (!set.report().isClean()) echo.put("timeOrder", set.report().summarise());
                echo.put("loading", true);
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("open", "applied", echo);
            } catch (Exception e) {
                return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(
                        "could not resolve the set: " + e.getMessage());
            }
        }

        private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult contextResult(Map<String,Object> out,
                telamin.fluxtion.audit.analyser.analyser.llm.ContextSections.Selection sections) {
            // §H feedback 17: a projection is never drawn — the Project panel reads the whole payload
            if (sections != null) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok(
                    "context", "context", sections.project(out));
            if (projectPanel != null) projectPanel.render(ProjectModel.from(out));
            if (sourcePanel != null) sourcePanel.designNote(designViewNote(sourcePanel.fileView()));
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("context", "context", out);
        }

        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult context() {
            return context((telamin.fluxtion.audit.analyser.analyser.llm.ContextSections.Selection) null);
        }

        @Override
        public telamin.fluxtion.audit.analyser.analyser.llm.ActionResult context(
                telamin.fluxtion.audit.analyser.analyser.llm.ContextSections.Selection sections) {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            // §H feedback 17: with a selection, the file reads and source lookups nobody asked for are skipped.
            // Only skipped — a needed key is built by exactly the code below, and contextResult then filters.
            java.util.function.Predicate<String> need = sections == null ? k -> true : sections::needs;

            // the same assembly the pasted prompt uses, rendered as JSON instead of prose
            telamin.fluxtion.audit.analyser.analyser.llm.SessionFacts facts = !need.test("log") && !need.test("source") ? null
                    : telamin.fluxtion.audit.analyser.analyser.llm.SessionFacts.of(
                            currentLogFileInfo(), config.selectedEventProcessor, sourceService,
                            telamin.fluxtion.audit.analyser.analyser.llm.PromptBuilder.nodeTypes(
                                    selectedRecords, sourceService));
            Map<String, Object> log = facts == null ? new java.util.LinkedHashMap<>() : facts.logAsMap();
            // M37: who asked. The OpenRequest carries it (M35.9); the Project panel is its first human reader
            if (!log.isEmpty()) log.put("openedBy", currentRequest.openedBy());   // M46 A4: a startup open says so
            if (store != null) {
                log.put("freshness", logFreshness());
                // evidence bundle v1, B1 (spec §4.1): the session's log generation, PROJECTED from the snapshot. A
                // capture skill records it, copies, and re-reads it: if it moved, another log was opened meanwhile and the
                // copy is incoherent. The same rule the walk save enforces internally, exposed rather than duplicated.
                if (session != null) log.put("generation", sessionSnapshot().logGeneration());
                log.put("following", following());
                log.put("supportsFollow", store.supportsFollow() && followPath != null && !loadInFlight);
                // M68.5 (D-E6): what Follow established about the FILE, from the session; absent before the first poll
                var identitySnap = sessionSnapshot();
                var observedNow = observeReadIdentity();       // not following: observed at THIS request (D-E6)
                if (observedNow != null) {
                    log.put("identity", Map.of("state", observedNow.verdict().name().toLowerCase(java.util.Locale.ROOT),
                            "reason", observedNow.reason(), "readsSuspended", observedNow.suspendsReads()));
                } else if (identitySnap.logIdentity() != null) {
                    log.put("identity", Map.of("state", identitySnap.logIdentity().toLowerCase(java.util.Locale.ROOT),
                            "reason", String.valueOf(identitySnap.logIdentityReason())));
                } else if (!store.readThroughAssessed()) {
                    // independent review R3: a store that never looks at its file is SAID not to — its null identity
                    // would otherwise read exactly like a check that passed (agents only: the status bar speaks only
                    // of a change, and there is none to speak of)
                    log.put("identity", Map.of("state", "not assessed", "reason", "this log's reader does not report "
                            + "whether its file has changed since it was read, so no change being shown is not evidence "
                            + "that there was none"));
                }
            }
            if (store != null && store.trailingRecordsIncluded() >= 0) {
                log.put("trailingRecordsIncluded", store.trailingRecordsIncluded());
                if (store.trailingRecordsIncluded() > 0) log.put("tailNote",
                        "EOF record included without a closing separator (legal Format 1); completeness unknown. Follow reopens as a live read.");
            }
            if (store != null && store.trailingRecordsPending() >= 0) {
                log.put("trailingRecordsPending", store.trailingRecordsPending());
                if (store.trailingRecordsPending() > 0) log.put("pendingNote", store.trailingRecordsPending() + " trailing record(s) pending — awaiting complete separator lines");
            }
            // spec-audit-stream-end D-E3: whether the FILE says it is whole. Always present when a log is
            // open, including "unknown" — an agent that cannot tell complete from unverified will read
            // silence as success, which is the failure the whole contract exists to prevent (D-T8).
            // Human surface: the status bar ("· complete") and the existing source-diagnostic line (the
            // states that have something to report). Docs: log-format.md ▸ "Is the log whole?"
            // and site/format-spec.md §1a. The pointer said log-sources.md, which never mentioned it.
            if (!log.isEmpty() && store != null) {
                log.put("streamEnd", streamEndFacts(store.streamEnd(), store.size()));
            }
            if (!log.isEmpty()) out.put("log", log);
            // §E: absent means absent. No key at all rather than a null an agent might read as ""
            if (logProvenance() != null) out.put("provenance", logProvenance());
            if (logProvenanceSource() != null) out.put("provenanceSource", logProvenanceSource());   // M38.3: declared, never inferred — and by whom
            // M35.8: which settings are in force. Outside the store block — a project is open (or
            // not) whether or not a log is, and "which settings am I using" must never be a guess.
            Map<String, Object> proj = new java.util.LinkedHashMap<>();
            proj.put("active", project.hasProject());
            if (project.hasProject()) {
                proj.put("name", project.activeName());
                // #22: name is the DIRECTORY and is identical for every profile under one root.
                // label is what a person should be shown; profile names the one in force, or is
                // absent for the canonical project.fluxtion-settings.
                proj.put("label", project.activeLabel());
                if (project.activeProfileName() != null) proj.put("profile", project.activeProfileName());
                proj.put("settings", project.activeFile().toString());
                proj.put("root", telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile
                        .baseDirFor(project.activeFile()).toString());        // M37: the project's directory
                // evidence bundle v1 (spec r3 §4.1): project writes are debounced, so the file can lag the session by
                // one window, or indefinitely when a write fails. A tool that copies the FILE waits for this to clear
                // instead of guessing a delay. Read from the one owner of that fact, never recomputed here.
                proj.put("unsavedEdits", project.isDirty());
                // #76: a bundle supplies a project, so "which settings" cannot tell a recipient whether this is
                // their own work or something they were sent. Rendered from openBundle's published fact.
                var received = sessionSnapshot().bundle();
                if (received.fromBundle()) {
                    Map<String, Object> bundle = new java.util.LinkedHashMap<>();
                    bundle.put("identity", received.identity());
                    bundle.put("source", received.source());
                    bundle.put("workingCopy", received.workingCopy());
                    bundle.put("verified", true);
                    // The processor is the SENDER'S CLAIM, not a verified fact: nothing pairs it against
                    // the log, it is whatever they happened to have selected when they captured. This app
                    // qualifies every other unverified claim it carries (recordsRelationship, DECLARED vs
                    // INFERRED, "unsigned, so not authenticated to a sender") and this one was adopted in
                    // silence (review, 2026-09-30). Say whose claim it is, and that it is unverified.
                    if (received.processor() != null && !received.processor().isBlank()) {
                        bundle.put("processorClaimed", received.processor());
                        bundle.put("processorClaimedRelationship",
                                "the sender's selection at capture; not paired against this log");
                    }
                    if (!received.notes().isEmpty()) bundle.put("notes", received.notes());
                    // #75: no source root survives capture, so say plainly whether this machine has
                    // supplied one. The graph names the classes; only a root says where they are.
                    var anchors = config.bundleSourceRoots(received.source());
                    bundle.put("sourceAnchor", anchors.isEmpty() ? "none" : String.join(", ", anchors));
                    if (anchors.isEmpty()) bundle.put("sourceAnchorNote",
                            "the bundle carries no source; add a root to read the code behind these records");
                    if (!received.limits().isEmpty()) bundle.put("limits", received.limits());
                    // #178: the flags the bundle carried, how many went back on their records, and why any did not
                    var flags = session == null ? null : session.processor().bundleFlags.state();
                    if (flags != null) bundle.put("flags", flags);
                    proj.put("bundle", bundle);
                }
            } else {
                proj.put("note", "your own settings — no project is open");
                telamin.fluxtion.audit.analyser.analyser.llm.NewProjectRoute.addTo(proj);
            }
            // #177: the open profile changed on disk — the session's statement of it, and how to take the file's version;
            // after a close or switch, where the window's unsaved edits were set aside
            if (session != null) {
                var disk = session.processor().profileOnDisk.state();
                if (disk != null) {
                    // This local recovery path deliberately survives leaving its project. It belongs
                    // to the person's status line, not the newly opened project's assistant context.
                    var current = new java.util.LinkedHashMap<>(disk);
                    current.remove("setAside");
                    if (!current.isEmpty()) proj.put("profileOnDisk", current);
                }
            }
            out.put("project", proj);
            if (session != null) proj.put("assistant", telamin.fluxtion.audit.analyser.analyser.assistant.localagent.ActivityText
                    .context(sessionSnapshot().localAgent(), localAgentStore::text));
            if (session != null && !sessionSnapshot().projectOutputs().pendingKinds().isEmpty())
                proj.put("pendingOutputOffers", sessionSnapshot().projectOutputs().pendingKinds());
            // Machine history belongs to the person's start page, not an assistant's context.
            // An opened bundle is described by project.bundle above; discovery is not consent to open.
            if (need.test("bundles")) {
                Map<String, Object> bundles = new java.util.LinkedHashMap<>();
                bundles.put("recent", List.of());
                bundles.put("inProject", List.of());
                bundlesInProject(bundles);
                bundles.put("note", "Bundle history stays on the start page. An opened bundle appears in project.bundle.");
                out.put("bundles", bundles);
            }
            if (project.hasProject() && need.test("skills")) {
                telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile
                        .skillsProvenance(project.activeFile()).ifPresent(value -> {
                            Map<String, Object> skills = new java.util.LinkedHashMap<>();
                            skills.put("provenance", value);
                            skills.put("from", "project declaration (inert; never a retrieval control)");
                            out.put("skills", skills);
                        });
            }
            // M37: the graph is reported whether or not a log is open. It sat inside the store block, so
            // with the log closed and a graph "still loaded" (closeLog's own words) context disowned it —
            // the disowning defect M34.2 fixed for hasGraph(), one level up.
            {
                // D-A1a: state it BEFORE anything is derived from position. An agent stepping a
                // cycle, or reading the topology's dispatch badges, is entitled to know whether
                // that order was derived or merely observed — and must not have to infer it.
                Map<String, Object> pair = new java.util.LinkedHashMap<>();
                // M34.2: ask "is there a graph", not "is there a graph FILE" — a source-supplied
                // graph has no file, and reporting null for it disowns a graph the app is holding
                boolean gf = topologyPanel.hasGraph();
                pair.put("graph", topologyPanel.graphLabel());
                pair.put("graphSource", topologyPanel.graphSource().name());
                if (topologyPanel.graphPath() != null) pair.put("freshness", topologyPanel.fileFreshness());
                if (topologyPanel.graphPath() != null) pair.put("graphPath", topologyPanel.graphPath());   // M37
                if (declinedSourceGraph != null) {
                    pair.put("sourceGraphOffered", declinedSourceGraph);
                    pair.put("sourceGraphDeclined", "an OPENED graph holds the slot — a graph someone "
                            + "named outranks one that arrived with the log (M34.1 precedence)");
                }
                if (store != null && store.sourceGraphNote() != null) {
                    pair.put("sourceGraphNote", store.sourceGraphNote());   // review M34 F2
                }
                // only describe a graph that is actually there: a verdict beside "graph": null is
                // the tool asserting something about an artefact it does not have, which is the
                // defect class this milestone is about
                var snap = sessionSnapshot();         // M44.4c: one completed operation's verdict, whole
                var published = snap.publishedPairing();
                if (snap.pending()) {
                    // review B1: while a log loads, ANY verdict here would be about the previous pair
                    pair.put("pairing", PAIRING_PENDING_CONTEXT);
                    pair.put("loading", true);
                } else if (gf && published != null) {
                    pair.put("applies", published.applies());
                    pair.put("loggedNodes", published.logged());
                    pair.put("declaredByGraph", published.matched());
                    pair.putAll(published.facts());
                    var held = snap.qualifications();
                    if (held != null) pair.put("qualifiedBy", held.toMap(snap.total(), snap.filterKey()));
                    pair.put("verdict", published.reason());
                }
                // M40 (review F1): the audit verdict is a fact about the loaded GRAPH, so it belongs
                // beside the pairing, not inside the topology block — that block sits below a
                // fresh-start early return, so with only a graph open the verdict never appeared. The
                // case where it matters most is exactly that one: a graph open, no log, nothing yet run.
                var audit = topologyPanel.auditReadiness();
                // put the keys LITERALLY, not via putAll: the M37 parity test reads context()'s source
                // to prove every key the Project panel consumes is one this method puts, and a putAll
                // hides them from that check — and from anyone reading this method to learn the shape.
                pair.put("auditLogging", audit.verdict().name().toLowerCase(java.util.Locale.ROOT));
                if (audit.message() != null) pair.put("auditLoggingNote", audit.message());
                if (gf) pair.put("copyComparison", graphCopyComparison());
                if (need.test("graphPairing")) out.put("graphPairing", pair);
                // M44.3 D-A4: a load that has not landed is reportable — today a hung load looked idle
                String inFlight = session == null ? null : session.processor().operationGate.inFlightWhat();
                if (inFlight != null) out.put("inFlight", inFlight);
            }
            // M37: the processors as a LIST — configured, selected, and whether each resolves to source.
            // A dropdown shows one value at a time; the panel and the agent both need the set.
            if (need.test("processors")) {
                List<Map<String, Object>> procs = new ArrayList<>();
                java.util.Set<String> configured = new java.util.LinkedHashSet<>(config.eventProcessorFqns);
                for (String fqn : candidateProcessors()) {
                    Map<String, Object> one = new java.util.LinkedHashMap<>();
                    one.put("class", fqn);
                    one.put("selected", fqn.equals(config.selectedEventProcessor));
                    one.put("source", sourceService.resolver().find(fqn).isPresent() ? "found" : "not found");
                    one.put("from", telamin.fluxtion.audit.analyser.analyser.llm.SessionFacts.processorFrom(fqn,
                            configured, config.selectedEventProcessor, project.hasProject()));
                    procs.add(one);
                }
                if (!procs.isEmpty()) out.put("processors", procs);
            }
            // M38.1: runbook POINTERS — where the knowledge is, never what to do. Reported whether or not a
            // log is open; the panel renders each as a row because a pointer an agent will act on and a
            // human cannot see is precisely the shape spec-portable-context exists to avoid (D-C7).
            if (need.test("runbooks")) {
                List<Map<String, Object>> rbs = runbooksForContext();
                if (!rbs.isEmpty()) out.put("runbooks", rbs);
            }
            out.put("processorDeclarations", telamin.fluxtion.audit.analyser.analyser.llm.SessionFacts.processorDeclarations(config.processorDeclarations));
            // The menu bar, as spotlight targets name it: an assistant can READ where an action lives instead of
            // provoking a refusal to learn it, or guessing (1.20.0 virgin-LLM check).
            out.put("menus", menuMap());
            out.put("menuChanges", MenuHints.changes(menuMap()));
            out.put("savedGraphs", telamin.fluxtion.audit.analyser.analyser.llm.SessionFacts.savedGraphs(
                    config.savedGraphs, graphTabs.specs().stream().map(telamin.fluxtion.audit.analyser.analyser.config.GraphSpec::name)
                            .collect(java.util.stream.Collectors.toSet()), store != null));
            // M64 D-SP4: the live spotlight, and ONLY while one is lit — so the tutor's own loop (context →
            // screenshot) can confirm what it pointed at. Above the fresh-start return: a tab, the toolbar
            // and the status line can be lit with nothing open. Nothing else anywhere holds a spotlight.
            if (spotlight.isLit()) {
                out.put("spotlight", Map.of("lit", litEcho(false)));
            }
            // M48.7: the shared canvas's handoff — the session's posture (set, or derived and SAID to be
            // derived) and the mode selector's record when someone has placed one. Above the fresh-start
            // return on purpose: posture has an answer with nothing open, and that is when it is asked.
            out.put("handoff", handoff.toContext(project.hasProject()));
            if (session != null) {
                out.put("design", session.processor().designSession.echo());
                out.put("restoration", telamin.fluxtion.audit.analyser.analyser.llm.AssistantDisclosure.restoration(
                        session.processor().sessionRecovery.echo()));
            }
            if (!designWentOut.isEmpty()) out.put("designSpotlights", Map.of("wentOut", java.util.List.copyOf(designWentOut)));
            // M38.3: the environments the project declares, so an agent can name one when it opens a log
            if (!config.environments.isEmpty()) {
                List<Map<String, Object>> envs = new ArrayList<>();
                for (telamin.fluxtion.audit.analyser.analyser.config.Environment e : config.environments) {
                    Map<String, Object> one = new java.util.LinkedHashMap<>();
                    one.put("name", e.name());
                    one.put("provenance", e.provenance());
                    if (e.logDir() != null) one.put("logDir", e.logDir());
                    one.put("default", e.name().equals(config.defaultEnvironment));
                    // D-E7 (set 13): a logDir that cannot be followed says why, naming the root tried
                    if (e.logDir() != null) {
                        String why = telamin.fluxtion.audit.analyser.analyser.config.Runbooks.directoryResolution(
                                projectRootForPointers(), e.logDir()).problem();
                        if (why != null) one.put("problem", why);
                    }
                    envs.add(one);
                }
                out.put("environments", envs);
            }
            // M38.2: the glossary pointer — and, when the file is there, its text (D-C3: served in context).
            // Tier 1 and inert, which is why serving the CONTENT here is right where serving a runbook's
            // would be wrong: a glossary is read, a runbook is acted on.
            if (need.test("vocabulary")) {
                Map<String, Object> v = vocabularyForContext();
                if (!v.isEmpty()) out.put("vocabulary", v);
            }
            // M38.4: the saved analyses — the OFFER (D-C5). Listed with their rationale and the parameters they
            // declare, so an agent can bind and recall one with open {analysis, bind}; nothing runs by itself.
            if (!config.analyses.isEmpty()) {
                List<Map<String, Object>> list = new ArrayList<>();
                for (telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec a : config.analyses) {
                    Map<String, Object> one = new java.util.LinkedHashMap<>();
                    one.put("name", a.name());
                    one.put("rationale", a.rationale());
                    List<Map<String, Object>> ps = new ArrayList<>();
                    for (String pn : a.parameters()) {
                        Map<String, Object> pm = new java.util.LinkedHashMap<>();
                        pm.put("name", pn);
                        if (a.defaults().containsKey(pn)) pm.put("default", a.defaults().get(pn));
                        ps.add(pm);
                    }
                    one.put("parameters", ps);
                    one.put("steps", a.steps().stream().map(telamin.fluxtion.audit.analyser.analyser.config.AnalysisSpec.Step::action).toList());
                    one.put("from", project.hasProject() ? "project" : "own settings");
                    list.add(one);
                }
                out.put("analyses", list);
            }
            // M38.5 D-C6: where reports are PUBLISHED — stated, never acted on. The publisher (an agent with its
            // own credentials, or a person) reads this; the analyser never writes outside its exchange directory.
            if (!config.reportDestinations.isEmpty()) {
                List<Map<String, Object>> ds = new ArrayList<>();
                for (telamin.fluxtion.audit.analyser.analyser.config.ReportDestination d : config.reportDestinations) {
                    Map<String, Object> one = new java.util.LinkedHashMap<>();
                    one.put("name", d.name());
                    one.put("location", d.location());
                    one.put("kind", d.kind().name().toLowerCase(java.util.Locale.ROOT));
                    one.put("from", project.hasProject() ? "project" : "own settings");
                    // D-E7 (set 13): a directory that is not there says so; a remote place says it is not checked
                    String why = telamin.fluxtion.audit.analyser.analyser.config.Runbooks.destinationProblem(
                            projectRootForPointers(), d);
                    if (why != null) one.put("problem", why);
                    String unchecked = telamin.fluxtion.audit.analyser.analyser.config.Runbooks.destinationNote(d);
                    if (unchecked != null) one.put("note", unchecked);
                    ds.add(one);
                }
                out.put("reportDestinations", ds);
            }
            // M37.6: where files LEAVE, and the reports the project holds. Both were invisible outside
            // their dialog/tab — and "exports off" is the state that made screenshot fail twice on
            // 2026-08-27 with nothing on screen saying so.
            //
            // #21: the OPT-IN is machine-tier and stays so; the DIRECTORY may be project-supplied, so
            // `source` says which tier answered. Without it, "my screenshot landed somewhere else"
            // has two indistinguishable causes.
            {
                Map<String, Object> exports = new java.util.LinkedHashMap<>();
                exports.put("enabled", config.assistantExports);
                var exchange = telamin.fluxtion.audit.analyser.analyser.config.ExchangeDir.of(config);
                if (config.assistantExports && exchange.dir() != null && !exchange.dir().isBlank()) {
                    exports.put("dir", exchange.dir());
                    exports.put("source", exchange.source());
                    // #182: the project declared nothing, so its own analyser-exchange/ answers (made on first write)
                    if (exchange.projectDefault()) exports.put("projectDefault", true);
                }
                if (exchange.refusal() != null) {
                    exports.put("refused", exchange.refusal());
                }
                out.put("exports", exports);
                List<Map<String, Object>> reps = new ArrayList<>();
                for (telamin.fluxtion.audit.analyser.analyser.report.ReportSpec r : config.reports) {
                    Map<String, Object> one = new java.util.LinkedHashMap<>();
                    one.put("name", r.name());
                    one.put("title", r.title());
                    one.put("sections", r.sections() == null ? 0 : r.sections().size());
                    if (r.createdAt() != null) one.put("createdAt", r.createdAt());
                    one.put("from", project.hasProject() ? "project" : "own settings");
                    reps.add(one);
                }
                if (!reps.isEmpty()) out.put("reports", reps);
                // M69 S4: the walks, and the showing step's target states — the ones the strip shows
                var walks = WalkVerb.context(config, session == null
                                ? telamin.fluxtion.audit.analyser.analyser.session.WalkPlaybackState.IDLE
                                : sessionSnapshot().walkPlayback(), store != null,
                        walkRunBasisNow(),
                        project.hasProject() ? "project" : "own settings");
                if (walks != null) out.put("walks", walks);
                // M74 P2b (§5.6): the onboarding proposal, rendered from onboardingProposal — ids, kinds, states and the
                // analyser's verdicts only, never Claude's reasons
                if (session != null && sessionSnapshot().proposal().exists()) {
                    out.put("proposals", sessionSnapshot().proposal().contextRows());
                }
                // Option 2: the starters, RENDERED from starterProject's state and what was read — context fetches nothing
                if (session != null) {
                    var starters = sessionSnapshot().starter();
                    out.put("starters", StarterContext.render(starters, starterCatalogues.get(starters.entriesRef()),
                            StarterListPreference.showAll()));
                }
                // evidence bundle capture, rendered from the session's decision (evidenceCapture), never composed here
                var capture = session == null ? null : sessionSnapshot().capture();
                if (capture != null && !"IDLE".equals(capture.phase())) {
                    Map<String, Object> c = new java.util.LinkedHashMap<>();
                    c.put("phase", capture.phase());
                    if (capture.path() != null) c.put("path", capture.path());
                    if (capture.identity() != null) c.put("identity", capture.identity());
                    if (!capture.reason().isEmpty()) c.put("reason", capture.reason());
                    if (!capture.lines().isEmpty()) c.put("lines", capture.lines());
                    out.put("capture", c);
                }
                // OA-1/OA-2 (spec §10): the onboard assistant's STATUS, rendered from assistantLoop's decision. Ids,
                // phase, host and basis only — never the transcript, a question, an answer or a credential
                if (session != null) {
                    var a = sessionSnapshot().assistant();
                    var w = sessionSnapshot().walkPlayback();
                    Map<String, Object> as = new java.util.LinkedHashMap<>();
                    boolean demo = w.showing() && w.definition() != null && w.definition().conversation() != null;
                    as.put("mode", demo ? w.definition().conversation().label() : "Live assistant");
                    as.put("host", a.docked() ? "docked" : "window");
                    as.put("conversation", a.conversation());
                    as.put("turn", a.entries().isEmpty() ? 0 : a.entries().get(a.entries().size() - 1).turn());
                    as.put("phase", a.phase());
                    if (a.busy() && a.runningVerb() != null) as.put("running", a.runningVerb());
                    if (!a.basis().isBlank()) as.put("basis", a.basis());
                    if (a.frozen()) as.put("frozen", true);
                    if (!a.reason().isBlank()) as.put("reason", a.reason());
                    out.put("assistant", as);
                }
            }
            if (store != null) {
                if (pendingRolledSetOffer != null) {
                    // M35.9: the dialog the socket path did not show. The member files are named so
                    // the set is one call away — open {logs: [...]} — and the agent decides, not the app.
                    out.put("rolledSetOffer", Map.of(
                            "files", pendingRolledSetOffer,
                            "note", "this log is one member of a rolled set; opening the set is a decision, "
                                    + "so it is offered — open {logs: [...]} with these files loads it in "
                                    + "content order"));
                }
                if (pendingProjectOffer != null) {
                    // M35.7: the offer the agent path did not show as a dialog. Reported, never applied
                    // — loading a project replaces source roots, graphs and hidden columns, which is a
                    // human's decision (Project ▸ Open project).
                    out.put("projectOffer", Map.of(
                            "settings", pendingProjectOffer.toString(),
                            "note", "this log sits inside a project with analyser settings; loading "
                                    + "them replaces source roots, event processors, graphs and hidden "
                                    + "columns, so it is offered and never applied automatically"));
                }
                out.put("dispatchOrder", store.index().totalOrder()
                        ? "total — position in nodeLogs IS dispatch order (derived); safe to read "
                                + "as causality"
                        : "PARTIAL — this source could not supply an order within a cycle. Position "
                                + "is arrival order, not cause. Do not read step-through or the "
                                + "topology's order badges as causality on this log.");
            }

            // M37: the source roots, BEFORE the fresh-start early return below. Until now `source` was
            // assembled last, so a socket-driven fresh start — the exact case `--rest` exists for — reported
            // no roots at all until the first log had loaded, and the Project panel drew "No source roots"
            // over roots a project had just supplied.
            if (need.test("source")) {
                Map<String, Object> source = facts.sourceAsMap();
                // each root with its tier — a flat list cannot say which roots a project brought, which are the
                // user's own, and which is the demo's transient root that a restart forgets
                List<Map<String, Object>> tiers = new ArrayList<>();
                Path projRoot = project.hasProject()
                        ? telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.baseDirFor(project.activeFile()) : null;
                for (String r : effectiveSourceRoots()) {
                    Map<String, Object> one = new java.util.LinkedHashMap<>();
                    one.put("path", r);
                    one.put("tier", demoRoots.contains(r) ? "demo (transient)" : project.hasProject() ? "project" : "own settings");
                    // M38.6 D-C9: the FORM the profile stores it in — "absolute" on a row you are about to share is
                    // the whole warning, delivered before a colleague's machine delivers it as a failure
                    one.put("form", telamin.fluxtion.audit.analyser.analyser.config.PathForm
                            .of(r, projRoot, config.workspaceRoot, System.getProperty("user.home")).label);
                    tiers.add(one);
                }
                source.put("rootTiers", tiers);
                if (config.workspaceRoot != null && !config.workspaceRoot.isBlank()) {
                    source.put("workspaceRoot", config.workspaceRoot);
                    Path ws = telamin.fluxtion.audit.analyser.analyser.config.PathForm.workspaceDir(projRoot, config.workspaceRoot);
                    if (ws != null) source.put("workspaceDir", ws.toString());
                }
                // PR #30 review, finding 2: the EDT does not read the processor to answer. Until a source pane has
                // read it, node types are omitted and this says why, rather than stalling or guessing.
                if (config.selectedEventProcessor != null && !config.selectedEventProcessor.isBlank()
                        && !sourceService.modelRead())
                    source.put("processorModel", "not yet read — node types appear once a source pane reads the processor");
                out.put("source", source);
            }

            // M40.1 review F1: the topology BEFORE the fresh-start early return below. It sat after it, so with a
            // graph open and no log ever loaded — the exact case audit readiness exists for — `context` carried
            // no `topology` and therefore no verdict; only the `topology` verb's echo had it. Same trap that hid
            // `source` until M37.
            if (topologyPanel.hasTopology() && need.test("topology")) out.put("topology", topologyPanel.cursorState());

            // exactly the shape 'aggregate' takes for its own filter, so it can be passed straight back
            Map<String, Object> f = new java.util.LinkedHashMap<>();
            // Found driving M35.8 E7.0: on a FRESH start no log has ever been loaded, `filter` is still
            // null, and `context` — the first call any agent makes — threw. An app that cannot describe
            // "nothing is open" cannot be bootstrapped from the socket at all.
            if (filter == null) {
                out.put("filter", f);
                return contextResult(out, sections);
            }
            if (filter.fromMillis() != null) f.put("from", filter.fromMillis());
            if (filter.toMillis() != null) f.put("to", filter.toMillis());
            if (filter.dimensions() != null && !filter.dimensions().isEmpty()) {
                f.put("dimensions", List.copyOf(filter.dimensions()));
            }
            if (filter.text() != null && !filter.text().isBlank()) f.put("text", filter.text());
            out.put("filter", f);
            // ordered on purpose: Map.of's iteration order changes from run to run, which made the GENERATED
            // sample-conversations page flip these two lines on every capture (re-review R3)
            Map<String, Object> showing = new java.util.LinkedHashMap<>();
            showing.put("visible", tablePanel.viewRowCount());
            showing.put("total", store == null ? 0 : store.size());
            out.put("showing", showing);
            // ADDITIVE (robot walk of P3, 2026-10-18): what each active filter hides, from the session's records-view
            // counts (rule 9), so an assistant asked "why are records missing?" can say which filter does it
            var hidden = contextHidden(sessionSnapshot());
            if (hidden != null) out.put("hidden", hidden);

            List<Map<String, Object>> selected = new ArrayList<>();
            for (LogRecord r : selectedRecords) {
                selected.add(Map.of("byteOffset", r.fileOffset(),
                        "event", String.valueOf(r.event()),
                        "logTime", r.logTime() == null ? -1L : r.logTime()));
            }
            out.put("selection", selected);

            // the user's findings so far — the highest-value thing here, and the part a pasted prompt
            // usually loses
            List<Map<String, Object>> flags = new ArrayList<>();
            for (Integer row : new java.util.TreeSet<>(flaggedRows)) {
                Map<String, Object> flag = new java.util.LinkedHashMap<>();
                flag.put("recordIndex", row);
                var finding = findings.get(row);
                // a bare flag (no note, fix or kind) is a bookmark, not a fault
                flag.put("kind", finding == null
                        ? telamin.fluxtion.audit.analyser.analyser.report.Finding.FLAG_DEFAULT_KIND : finding.kind());
                if (finding != null && finding.hasNote()) flag.put("note", finding.note());
                if (finding != null && finding.hasFix()) flag.put("fix", finding.fix());
                flags.add(flag);
            }
            out.put("flags", flags);

            if (store != null && store.index().fileCount() > 1) {
                out.put("files", store.index().files());   // rolled set: offsets are file-local (M30)
            }
            var order = sessionSnapshot().timeOrder();       // M44.5: logEvidence's, for the log open now
            var producer = sessionSnapshot().producerFindings();
            if (order != null && !order.isClean()) {
                out.put("timeOrder", order.summarise());   // D-R3: agents must not discover
                // disorder by getting wrong answers from 'at'
            }
            if (producer != null && !producer.isClean()) {
                // an agent reads the count and believes it; these are the cases where the count is a
                // lie about the file rather than a fact about the run
                out.put("producer", producer.messages());
            }


            List<String> graphs = graphTabs.graphNames();
            if (!graphs.isEmpty()) {
                out.put("graphs", graphs);
                // M68.6 (D-E5): how to POINT at each chart. Plain where the grammar carries the name, quoted for one
                // saved before names were refused — so an agent never has to work out the escape for itself
                if (need.test("graphAddresses")) out.put("graphAddresses", graphs.stream().map(SpotlightTarget::graphAddress).toList());
                // R8: a chart with no address is SAID to have none (null above), and why — never given one that fails
                if (need.test("graphAddressUnavailable")) {
                    Map<String, Object> unavailable = new java.util.LinkedHashMap<>();
                    for (String g : graphs) {
                        String why = SpotlightTarget.graphAddressUnavailable(g);
                        if (why != null) unavailable.put(g, why);
                    }
                    if (!unavailable.isEmpty()) out.put("graphAddressUnavailable", unavailable);
                }
                if (need.test("graphScopes")) out.put("graphScopes", graphs.stream().map(n -> graphTabs.graphNamed(n).scopeFacts()).toList());
            }

            return contextResult(out, sections);
        }

        @Override
        public boolean showTab(String name) {
            return selectTab(name);
        }
    }

    /** Bring a right-hand tab forward by title. One implementation, used by the verb and by M36. */
    private boolean selectTab(String name) {
        if (sideTabs == null || name == null) return false;
        for (int i = 0; i < sideTabs.getTabCount(); i++) {
            if (sideTabs.getTitleAt(i).equalsIgnoreCase(name)
                    || ("messages".equalsIgnoreCase(name) && sideTabs.getComponentAt(i) == projectOutputsPanel)) {
                sideTabs.setSelectedIndex(i);
                return true;
            }
        }
        return false;
    }

    private void rememberGraphml(java.nio.file.Path file) {
        config.graphmlFile = file.toAbsolutePath().toString();
        config.addRecentGraphml(config.graphmlFile);
        rebuildRecentMenu();
        saveConfigQuietly();
        applyFocusOnOpen();
    }

    /** The project whose focus history this is — its profile path, or null with no project open. */
    private String focusProjectKey() {
        return project.hasProject() ? project.activeFile().toAbsolutePath().normalize().toString() : null;
    }

    /**
     * Open the topology where this project says to, or where you left off.
     *
     * <p>Two sources, kept apart on purpose (see {@link telamin.fluxtion.audit.analyser.analyser.config.FocusOnOpen}):
     * the profile's {@code defaultFocus} is the PROJECT's advice and travels to a colleague; the
     * remembered one is YOUR history and stays on this machine. Silent when neither names a focus
     * this topology has — a profile outlives a rename, and that is not worth a dialog.
     */
    private void applyFocusOnOpen() {
        String key = focusProjectKey();
        var available = config.namedFocuses.stream()
                .map(telamin.fluxtion.audit.analyser.analyser.config.FocusSpec::name).toList();
        var choice = telamin.fluxtion.audit.analyser.analyser.config.FocusOnOpen.choose(
                key == null ? null : config.lastFocusByProject.get(key), config.defaultFocus, available);
        if (!choice.any()) return;
        String refusal = topologyPanel.recallFocus(choice.name());
        if (refusal == null) {
            sayToStatus("Focus '" + choice.name() + "' (" + choice.source() + ")");
        }
    }

    /** Remember, per project, the focus just applied — machine tier, never written to a profile. */
    private void rememberFocus(String name) {
        String key = focusProjectKey();
        if (key == null || name == null || name.isBlank()) return;
        if (name.equals(config.lastFocusByProject.get(key))) return;
        config.lastFocusByProject.put(key, name);
        saveConfigQuietly();
    }

    /** Compatibility entrance: remembered topology is offered with its session, never opened implicitly. */
    public void reopenLastGraphml() { offerSessionRecovery(); }

    private void initialiseRecovery() {
        var files = new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore(
                configStore.path().getParent().resolve("sessions"));
        recovery = new SessionRecoveryController(files, new SessionRecoveryController.Host() {
            public telamin.fluxtion.audit.analyser.analyser.session.SessionDriver driver() { return session(); }
            public SessionRecoveryController.Capture capture() { return captureSession(); }
            public void render() { refreshProjectPanel(); }
            public void apply(long generation, telamin.fluxtion.audit.analyser.analyser.session.node.SessionRecovery.Plan plan,
                              java.util.function.Consumer<ResumeEvents.Outcome> completion) {
                applyRecovery(generation, plan, completion);
            }
            public void failed(String message) { status.setText(message); }
        });
    }

    /** Startup and project reopen use exactly the same offer; CLI opens grant no restore permission. */
    public void offerSessionRecovery() {
        recovery.activate(project.activeFile(), project.activeNonce(), projectLoadNote != null && !projectLoadNote.loaded()
                ? projectLoadNote.message() : null);
    }

    private SessionRecoveryController.Capture captureSession() {
        var inputs = new java.util.ArrayList<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Input>();
        if (store instanceof telamin.fluxtion.audit.analyser.analyser.parse.RolledLogStore rolled) {
            for (Path path : rolled.files()) inputs.add(new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Input("log", path.toString()));
        } else if (store != null && logLocalPath != null) {
            inputs.add(new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Input("log", logLocalPath));
        }
        if (topologyPanel.graphPath() != null) inputs.add(new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Input("topology", topologyPanel.graphPath()));
        var design = session().processor().designSession;
        if (design.path() != null) inputs.add(new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Input("design", design.path()));
        if (design.result() != null) inputs.add(new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Input("diagnostics", design.result().file()));
        Map<String,Object> view = new java.util.LinkedHashMap<>();
        if (filter != null) {
            Map<String,Object> savedFilter = new java.util.LinkedHashMap<>();
            savedFilter.put("from", filter.fromMillis()); savedFilter.put("to", filter.toMillis());
            savedFilter.put("dimensions", filter.dimensions() == null ? null : List.copyOf(filter.dimensions()));
            savedFilter.put("text", filter.text()); savedFilter.put("groupMode", filter.groupMode().name());
            view.put("filter", savedFilter);
        }
        view.put("findings", flaggedRows.stream().sorted().map(row -> findings.getOrDefault(row,
                new telamin.fluxtion.audit.analyser.analyser.report.Finding(row, null, null,
                        telamin.fluxtion.audit.analyser.analyser.report.Finding.FLAG_DEFAULT_KIND)).toMap()).toList());
        view.put("selectedRecords", java.util.Arrays.stream(tablePanel.selectedModelRows()).boxed().toList());
        view.put("topology", topologyPanel.recoveryView());
        view.put("selectedGraph", graphTabs.selectedGraphName());
        view.put("loadedLogHashes", loadedLogIdentity.stream().map(i -> Map.of("path", i.path(), "sha256", i.sha256())).toList());
        view.put("loadedGraphHash", topologyPanel.loadedGraphSha256());
        view.put("provenance", logProvenance());
        view.put("format", loadedLogFormat);
        // §E: the capturing profile's identity is taken here, with the inputs, not when the queued save runs
        return new SessionRecoveryController.Capture(project.activeFile(), project.activeNonce(), inputs, view);
    }

    private void applyRecovery(long generation,
            telamin.fluxtion.audit.analyser.analyser.session.node.SessionRecovery.Plan plan,
            java.util.function.Consumer<ResumeEvents.Outcome> completion) {
        var outcomes = new java.util.ArrayList<>(plan.omitted());
        var logs = plan.available().stream().filter(i -> i.role().equals("log")).toList();
        if (logs.isEmpty()) {
            finishRecoveryInputs(generation, session().processor().operationGate.expectedOpId(), plan, outcomes, completion, false);
            return;
        }
        try {
            var request = OpenRequest.explicitRestore((String)plan.snapshot().view().get("provenance"));
            if (logs.size() == 1) requestOpenLog(logs.getFirst().path(), (String)plan.snapshot().view().get("format"), request);
            else {
                var paths = logs.stream().map(i -> Path.of(i.path())).toList();
                var set = telamin.fluxtion.audit.analyser.analyser.parse.RollSetResolver.resolve(paths);
                if (!set.ordered().stream().map(s -> s.file().toAbsolutePath().normalize()).toList()
                        .equals(paths.stream().map(p -> p.toAbsolutePath().normalize()).toList()))
                    throw new IllegalStateException("rolled-set order no longer matches the captured order");
                requestOpenRolledSet(set, request);
            }
            long opId = session().processor().operationGate.expectedOpId();
            pendingRecovery = new PendingRecovery(generation, opId, plan, outcomes, completion);
            if (session().processor().operationGate.inFlightWhat() == null)
                completeRecoveryLog(opId, "log request did not start; see session diagnostics");
        } catch (RuntimeException | java.io.IOException e) {
            outcomes.add("Log not restored: " + e.getMessage());
            finishRecoveryInputs(generation, session().processor().operationGate.expectedOpId(), plan, outcomes, completion, false);
        }
    }

    /** Submit reader facts before publishing ANY member of a recovered log set. The graph decides. */
    private boolean acceptRecoveryRead(long opId, LogStore loaded,
            List<telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Identity> identities) {
        var pending = pendingRecovery;
        if (pending == null || pending.opId() != opId || !recoveryCurrent(pending.generation(), opId)) return true;
        var checks = pending.plan().snapshot().inputs().stream().map(input ->
                new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Check(input,
                        (input.role().equals("log") ? identities.contains(input) : pending.plan().available().contains(input))
                                ? "unchanged" : "input changed or could not be verified during restore")).toList();
        session().submit(new ResumeEvents.Checked(pending.generation(), checks, null, opId));
        var applied = session().processor().sessionRecovery.plan();
        if (applied != null && applied.available().stream().anyMatch(i -> i.role().equals("log"))) return true;
        loaded.close();
        session().submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LogOpenFailed(
                opId, "session recovery", "Log set withheld: a member changed or could not be verified during restore"));
        setBusy(false);
        completeRecoveryLog(opId, "Log set withheld: a member changed or could not be verified during restore");
        return false;
    }

    private void supersedeRecoveryLog(long opId) {
        PendingRecovery pending = pendingRecovery;
        if (pending == null || pending.opId() != opId) return;
        pendingRecovery = null;
        pending.completion().accept(ResumeEvents.Outcome.superseded("Restore superseded by another open; saved view not applied"));
    }

    private void completeRecoveryLog(long opId, String error) {
        PendingRecovery pending = pendingRecovery;
        if (pending == null) return;
        if (pending.opId() != opId) return;
        pendingRecovery = null;
        pending.outcomes().add(error == null ? "Log loaded" : error);
        finishRecoveryInputs(pending.generation(), opId, pending.plan(), pending.outcomes(), pending.completion(), error == null);
    }

    private boolean recoveryCurrent(long generation, long opId) {
        return session().processor().sessionRecovery.generation() == generation
                && session().processor().operationGate.expectedOpId() == opId;
    }

    /** Read design/results off the EDT; only completed reads are called restored. */
    private void finishRecoveryInputs(long generation, long opId,
            telamin.fluxtion.audit.analyser.analyser.session.node.SessionRecovery.Plan plan,
            java.util.List<String> outcomes, java.util.function.Consumer<ResumeEvents.Outcome> completion, boolean logLoaded) {
        if (!recoveryCurrent(generation, opId)) { completion.accept(ResumeEvents.Outcome.superseded("Restore superseded; saved view not applied")); return; }
        long designGeneration = session().processor().designSession.generation();
        Background.run(() -> {
            // Log facts came from the completed reader. Recheck independent files off-EDT, then let
            // the graph narrow the plan under the SAME whole-log-set rule before applying anything.
            var files = new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore(
                    configStore.path().getParent().resolve("sessions"));
            var independent = new telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore.Snapshot(
                    plan.snapshot().key(), plan.snapshot().capturedAt(),
                    plan.snapshot().inputs().stream().filter(i -> !i.role().equals("log")).toList(), Map.of());
            var independentChecks = files.check(independent);
            var appliedPlan = actionExecutor.onEdt(() -> {
                if (!recoveryCurrent(generation, opId)) return null;
                var node = session().processor().sessionRecovery;
                var facts = plan.snapshot().inputs().stream().map(input -> input.role().equals("log")
                        ? node.checks().stream().filter(c -> c.input().equals(input)).findFirst().orElseThrow()
                        : independentChecks.stream().filter(c -> c.input().equals(input)).findFirst().orElseThrow()).toList();
                session().submit(new ResumeEvents.Checked(generation, facts, null, opId));
                return node.plan();
            });
            if (appliedPlan == null) return ResumeEvents.Outcome.superseded("Restore superseded; saved view not applied");
            outcomes.addAll(appliedPlan.omitted());
            var unchanged = new java.util.HashSet<>(appliedPlan.available());
            var capturedLogs = plan.snapshot().inputs().stream().filter(i -> i.role().equals("log") && i.sha256() != null)
                    .map(i -> Map.of("path", i.path(), "sha256", i.sha256())).toList();
            boolean logIdentity = logLoaded && !capturedLogs.isEmpty()
                    && capturedLogs.equals(plan.snapshot().view().get("loadedLogHashes"))
                    && plan.available().stream().filter(i -> i.role().equals("log")).allMatch(unchanged::contains);
            var designEpoch = new long[]{designGeneration};
            for (String role : List.of("topology", "design", "diagnostics")) {
                for (var input : appliedPlan.available()) {
                    if (!input.role().equals(role)) continue;
                    var result = actionExecutor.onEdt(() -> {
                        if (!recoveryCurrent(generation, opId) || session().processor().designSession.generation() != designEpoch[0])
                            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("Restore superseded by a newer open");
                        if (role.equals("topology")) return actionControl.openGraphml(input.path());
                        return null;
                    });
                    if (result == null) {
                        // The design reader checks its own generation at commit as well.
                        var allowed = new RecoveryReadGuard(generation, opId, designEpoch);
                        result = role.equals("design") ? ((AppControlAdapter)actionControl).openDesign(input.path(), allowed)
                                : ((AppControlAdapter)actionControl).openDiagnostics(input.path(), allowed);
                        if (!result.ok()) return ResumeEvents.Outcome.done("Restore incomplete: " + result.error() + "; " + String.join("; ", outcomes));
                    }
                    outcomes.add(role + (result.ok() ? " opened" : " refused: " + result.error()));
                    if (!result.ok() && result.error().contains("superseded")) return ResumeEvents.Outcome.superseded("Restore superseded; " + String.join("; ", outcomes));
                }
            }
            return actionExecutor.onEdt(() -> {
                if (!recoveryCurrent(generation, opId)) return ResumeEvents.Outcome.superseded("Restore superseded; " + String.join("; ", outcomes));
                boolean anchors = logIdentity && capturedLogs.equals(loadedLogIdentity.stream().map(i -> Map.of("path", i.path(), "sha256", i.sha256())).toList());
                restoreRecoveryView(plan.snapshot().view(), outcomes, anchors,
                        plan.available().stream().filter(i -> i.role().equals("topology")).anyMatch(i -> unchanged.contains(i)
                                && java.util.Objects.equals(i.sha256(), plan.snapshot().view().get("loadedGraphHash"))
                                && java.util.Objects.equals(i.sha256(), topologyPanel.loadedGraphSha256())
                                && java.util.Objects.equals(i.path(), topologyPanel.graphPath())));
                if (logLoaded && !anchors) outcomes.add("Saved view withheld: log identity differs from the captured view or changed during restore");
                refreshProjectPanel();
                return ResumeEvents.Outcome.done("Restore finished: " + String.join("; ", outcomes));
            });
        }, completion, error -> completion.accept(ResumeEvents.Outcome.done("Restore incomplete: " + rootMessage(error) + "; " + String.join("; ", outcomes))));
    }

    @SuppressWarnings("unchecked")
    private void restoreRecoveryView(Map<String,Object> view, java.util.List<String> outcomes, boolean logIdentity, boolean graphIdentity) {
        try {
            if (view.get("findings") instanceof List<?> saved) {
                if (logIdentity && store != null) {
                    var restored = new java.util.LinkedHashMap<Integer, telamin.fluxtion.audit.analyser.analyser.report.Finding>();
                    for (Object entry : saved) {
                        if (!(entry instanceof Map<?,?> map)) throw new IllegalArgumentException("invalid saved finding");
                        var finding = telamin.fluxtion.audit.analyser.analyser.report.Finding.fromMap(map);
                        if (finding.recordIndex() >= store.size()) throw new IllegalArgumentException("saved finding outside log");
                        restored.put(finding.recordIndex(), finding);
                    }
                    findings.clear(); findings.putAll(restored);
                    flaggedRows.clear(); flaggedRows.addAll(restored.keySet());
                    tablePanel.repaintRows(); topologyPanel.refreshFinding(); graphTabs.refreshFlagRug(); reportFlagsToSession();
                    outcomes.add("Restored " + restored.size() + " flags/findings against the unchanged log");
                } else outcomes.add("Flags/findings withheld: no unchanged log identity");
            }
            if (logIdentity && filter != null && view.get("filter") instanceof Map<?,?> f) {
                var snapshot = new telamin.fluxtion.audit.analyser.analyser.report.FilterSnapshot(
                        f.get("from") instanceof Number n ? n.longValue() : null,
                        f.get("to") instanceof Number n ? n.longValue() : null,
                        f.get("dimensions") instanceof List<?> d ? new java.util.HashSet<>((List<String>)d) : null,
                        (String)f.get("text"), FilterState.GroupMode.valueOf((String)f.get("groupMode")));
                snapshot.applyTo(filter);
                outcomes.add("Record filter restored: " + snapshot.describe() + "; " + tablePanel.visibleRowCount() + " of " + store.size() + " records visible");
            }
            if (logIdentity && view.get("selectedRecords") instanceof List<?> rows) {
                if (!tablePanel.selectModelRows(rows.stream().map(r -> ((Number)r).intValue()).toList()))
                    outcomes.add("Saved record selection is outside the restored filter; none selected");
            }
            if (view.get("selectedGraph") instanceof String name) graphTabs.selectGraph(name);
            for (var graph : store == null ? List.<telamin.fluxtion.audit.analyser.analyser.config.GraphSpec>of() : graphTabs.specs()) {
                if ((graph.from() != null && store.maxLogTime() != null && graph.from() > store.maxLogTime())
                        || (graph.to() != null && store.minLogTime() != null && graph.to() < store.minLogTime()))
                    outcomes.add("Chart '" + graph.name() + "' retains a pinned window outside this log; unpin explicitly to follow its data");
            }
            if (view.get("topology") instanceof Map<?,?> topology && !topology.isEmpty()) {
                if (graphIdentity) outcomes.add(topologyPanel.restoreRecoveryView((Map<String,Object>)topology, logIdentity));
                else outcomes.add("Topology cursor/focus withheld: no unchanged explicit topology identity");
            }
        } catch (RuntimeException e) { outcomes.add("Saved view could not be fully restored: " + e.getMessage()); }
    }

    private void restoreBounds() {
        setPreferredSize(new Dimension(Math.max(600, config.windowW), Math.max(400, config.windowH)));
        pack();
        if (config.windowX >= 0 && config.windowY >= 0) {
            setLocation(config.windowX, config.windowY);
        } else {
            setLocationRelativeTo(null);
        }
    }

    /**
     * F1 (#198 review): the person's answer while leaving the project is held — the edits saved to {@code saveTo}, or
     * explicitly discarded. Null from {@link #heldLeaveChooser} keeps the project open.
     */
    record HeldLeaveAnswer(Path saveTo, boolean discard) {
    }

    /** F1: a test's answer to the held-leave question, or null for the real dialog — the same seam as {@link #profileReloadChooser}. */
    static volatile java.util.function.Function<String, HeldLeaveAnswer> heldLeaveChooser;

    /** F1: quitting leaves the project — admitted only when its edits are saved, set aside, or the person discards them. */
    private boolean admitQuit() {
        if (project == null || !project.hasProject()) return true;
        var left = project.leaveForQuit();
        return left.mayLeave() || resolveHeldLeave(left.reason());
    }

    /** F1: ask after the transition that was held; {@code retry} repeats it once the edits are saved or discarded. */
    private void offerHeldLeave(String reason, Runnable retry) {
        SwingUtilities.invokeLater(() -> {
            if (resolveHeldLeave(reason) && retry != null) retry.run();
        });
    }

    /**
     * F1: render ProjectSession's held leave as the person's choice and perform the answer. Decides nothing: whether
     * leaving is held is {@link telamin.fluxtion.audit.analyser.analyser.config.ProjectSession#leave()}'s call.
     *
     * @return true when the edits were saved elsewhere or discarded, so leaving may go ahead
     */
    private boolean resolveHeldLeave(String reason) {
        var chooser = heldLeaveChooser;
        if (chooser == null && !offersEnabled) {
            System.err.println("[analyser] " + reason);    // no one to ask: hold, never discard
            return false;
        }
        String asked = reason;
        while (true) {
            HeldLeaveAnswer answer = chooser != null ? chooser.apply(asked) : askHeldLeave(asked);
            if (answer == null) return false;
            if (answer.discard()) {
                project.discardUnsaved();
                return true;
            }
            try {
                project.setAsideTo(answer.saveTo());
                return true;
            } catch (java.io.IOException | RuntimeException e) {
                asked = "Could not write " + answer.saveTo() + ": " + e.getMessage() + "\n\n" + reason;
                if (chooser != null) return false;
            }
        }
    }

    /** F1: the real question — save the edits to another file, discard them, or keep the project open. */
    private HeldLeaveAnswer askHeldLeave(String reason) {
        Object[] options = {"Save edits to another file…", "Discard my edits", "Keep the project open"};
        while (true) {
            int choice = JOptionPane.showOptionDialog(this, UiText.inert(reason), "Unsaved project edits", JOptionPane.DEFAULT_OPTION,
                    JOptionPane.WARNING_MESSAGE, null, options, options[0]);
            if (choice == 1) {
                int sure = JOptionPane.showConfirmDialog(this, "Discard your unsaved project edits?",
                        "Unsaved project edits", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                if (sure == JOptionPane.YES_OPTION) return new HeldLeaveAnswer(null, true);
                continue;
            }
            if (choice != 0) return null;
            JFileChooser fc = new JFileChooser();
            fc.setDialogTitle("Save unsaved project edits to");
            Path active = project.activeFile();
            if (active != null) fc.setSelectedFile(new java.io.File(active.getFileName() + ".unsaved-edits"));
            if (fc.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
                return new HeldLeaveAnswer(fc.getSelectedFile().toPath(), false);
            }
        }
    }

    /**
     * Quit. Every step is isolated and the exit is in a {@code finally}, because a shutdown that throws
     * half way used to leave the app <em>unquittable</em>: the exception escaped {@code windowClosing},
     * {@link System#exit} was never reached, and each further click on the close box threw again — with
     * the REST transport already stopped and the window still on screen. (Seen for real when the jar was
     * rebuilt underneath a running app, so a class not yet loaded went missing: a normal thing to do here,
     * since UI changes are verified by building and running the jar.)
     *
     * <p>So: one failing step must never cost the others, and nothing may cost the exit.
     */
    private void onExit() {
        // F1 (#198 review): quitting is leaving, and it is admitted FIRST — before recovery closes, transports stop or
        // the window is disabled. A held leave keeps the analyser running with the edits until the person answers.
        if (!admitQuit()) return;
        flushProject();
        if (recovery != null) {
            if (actionServer != null) actionServer.stop();
            setEnabled(false);
            recovery.closeThen(this::finishExit);
        } else finishExit();
    }

    private void finishExit() {
        flushProject();   // a debounce window must not eat the last edit of a session
        try {
            // OA-1: exit cancels pending assistant work through the session, then stops its workers
            step(() -> { if (session != null) session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantCancelRequested("the analyser is exiting")); });
            step(() -> { if (assistantAdapter != null) assistantAdapter.shutdown(); });
            step(() -> {                              // OA-2: the window is disposed with the analyser; its place is kept
                rememberAssistantBounds();
                if (assistantWindow != null) assistantWindow.dispose();
            });
            step(() -> { if (followTimer != null) followTimer.stop(); });
            step(() -> { if (designFollowTimer != null) designFollowTimer.stop(); });
            step(() -> { if (projectOutputsTimer != null) projectOutputsTimer.stop(); });
            step(() -> { if (mcpIndicatorTimer != null) mcpIndicatorTimer.stop(); });
            step(() -> { if (localAgentAdapter != null) localAgentAdapter.shutdown(); });   // M74 §4.7
            step(() -> { if (actionServer != null) actionServer.stop(); });
            // stop() already removes it; this also clears a file stranded by an earlier crash of ours, so a
            // clean quit never leaves a stale endpoint for an MCP client to find (M13.1)
            step(() -> telamin.fluxtion.audit.analyser.analyser.net.RestEndpointFile.wellKnown()
                    .deleteIfOwnedByThisProcess());
            step(() -> {
                config.windowX = getX();
                config.windowY = getY();
                config.windowW = getWidth();
                config.windowH = getHeight();
            });
            // remember open graphs — via the guarded sync, so quitting with NO log open can never
            // wipe the saved graphs with an empty tab set (the old raw clear+add here did exactly that)
            step(this::syncOpenGraphsIntoConfig);
            step(() -> {
                // B-M20-3: the profile gets the final state too — without this, graphs made this
                // session never reached the active project at all
                if (project != null) {
                    // #177: with the file changed on disk, quitting is leaving: unsaved edits are set aside, not dropped,
                    // and a forced save would only mark nothing-new as unsaved. F1: admitQuit already left once, before
                    // any teardown; this catches what changed since (normally nothing).
                    var left = project.leaveForQuit();
                    if (!left.mayLeave()) {
                        System.err.println("[analyser] " + left.reason());
                    }
                    String aside = project.takeSetAside();
                    if (aside != null) {
                        System.err.println("[analyser] unsaved project edits kept in " + aside
                                + " (they could not be saved to the profile)");
                        if (offersEnabled) JOptionPane.showMessageDialog(this, UiText.inert("Unsaved project edits kept in\n"
                                + aside + "\n(they could not be saved to the profile)"), "Quit", JOptionPane.INFORMATION_MESSAGE);
                    }
                }
            });
            step(this::saveConfigQuietly);   // still runs even if the steps above failed
        } finally {
            try {
                dispose();
            } catch (Throwable ignore) {
                // never let a disposal failure keep the process alive
            }
            exitProcess.accept(0);
        }
    }

    /**
     * Run one shutdown step, absorbing anything it throws. {@code Throwable}, not {@code Exception}: the
     * failure this exists for was a {@link NoClassDefFoundError}, and at exit there is nothing left to
     * protect by rethrowing.
     */
    static void step(Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            System.err.println("[analyser] shutdown step failed, continuing: " + t);
        }
    }

    private void saveConfigQuietly() {
        saveConfigReporting();   // config persistence is best-effort here
    }

    /** Save the config; null when written, else why not (review P3+UX S4: a caller that reports a result needs it). */
    private String saveConfigReporting() {
        syncOpenGraphsIntoConfig();   // never write a stale graph list (B-M20-3)
        try {
            // while a project is open the live config holds BOTH tiers; the global file must keep the
            // user's own pre-project values, or deleting a project directory would leave them with a
            // stale project's settings as their personal ones
            configStore.save(config, project == null ? null : project.globalTier());
            return null;
        } catch (RuntimeException ex) {
            return rootMessage(ex);
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable r = t;
        while (r.getCause() != null) r = r.getCause();
        return r.getClass().getSimpleName() + ": " + r.getMessage();
    }

    public AppConfig config() {
        return config;
    }

    /** M74 P3: the permission dialog shown for each request, by store reference, and those closed before they showed. */
    private final java.util.Map<Long, LocalAgentPermissionDialog> permissionDialogs = new java.util.HashMap<>();
    private final java.util.Set<Long> permissionClosed = new java.util.HashSet<>();
    /** One modal, owned by the analyser window (§5.7); a frame test may show it modeless so its thread stays free. */
    boolean permissionDialogsModal = true;
    /** For the frame test: the window last brought forward for a permission dialog, and what was asked of the platform. */
    Window permissionAttentionOwner;
    java.util.List<String> permissionAttention = java.util.List.of();

    /**
     * M74 P3 (§5.7): show the one permission dialog the node asked for — outside the dispatch, owned by the window the
     * Assistant is in — and report the person's buttons as facts. It decides nothing: it closes only on the node's
     * {@code ClosePermissionDialogEffect}, and the deadline is the node's.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result showPermissionDialog(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowPermissionDialogEffect e) {
        long ref = e.requestRef();
        var content = PermissionText.of(localAgentStore.permission(ref), e.toolClass(), e.name(), projectRoot());
        SwingUtilities.invokeLater(() -> {
            if (permissionClosed.remove(ref) || session == null) return;   // answered before it could show
            if (sessionSnapshot().permission().pendingRef() != ref) return;
            LocalAgentPermissionDialog existing = permissionDialogs.get(ref);
            if (existing != null && existing.isDisplayable()) {
                existing.toFront();
                existing.requestFocusInWindow();
                return;
            }
            Window owner = SwingUtilities.getWindowAncestor(localAgentPanel);
            LocalAgentPermissionDialog d = new LocalAgentPermissionDialog(owner == null ? this : owner, content,
                    e.deadlineMs(), new LocalAgentPermissionDialog.Answers() {
                @Override public void chosen(boolean allow) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                            .LocalAgentPermissionChosen(ref, allow));
                }

                @Override public void stop() {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                            .LocalAgentStopRequested("permission dialog"));
                }
            }, permissionDialogsModal);
            permissionDialogs.put(ref, d);
            var now = sessionSnapshot().permission();
            if (now.pendingRef() == ref) d.setWaiting(now.queued());
            // owner hands-on test (2026-10-18): a popped-out assistant's window may be behind another — bring it forward
            permissionAttentionOwner = owner == null ? this : owner;
            permissionAttention = LocalAgentPermissionDialog.bringForward(permissionAttentionOwner);
            d.setVisible(true);                         // modal: returns when the node's close effect disposes it
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentEffectStarted(e.opId(),
                e.generation(), "showPermissionDialog");
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result closePermissionDialog(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ClosePermissionDialogEffect e) {
        LocalAgentPermissionDialog d = permissionDialogs.remove(e.requestRef());
        if (d != null) d.close();
        else permissionClosed.add(e.requestRef());
        while (permissionClosed.size() > 64) permissionClosed.remove(permissionClosed.iterator().next());
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentEffectStarted(e.opId(), 0,
                d != null ? "closePermissionDialog" : "closePermissionDialog:notShown");
    }

    /** For the frame tests: the permission dialog shown for {@code requestRef}, or null. */
    LocalAgentPermissionDialog permissionDialog(long requestRef) {
        return permissionDialogs.get(requestRef);
    }

    /** M74: the ONE performer of the local agent's process effects (OneDispatchModelTest pins it). */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result performLocalAgent(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects effect) {
        return localAgentAdapter.perform(effect);
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result confirmLocalAgentFolder(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmLocalAgentFolderEffect e) {
        return confirmLocalAgentFolderNow(e);
    }

    // ---- M74 P2 (spec-claude-code-provider.md §5.5, §5.8, §5.9): the Ask catalogue's entrances, the start page's
    // prompt, and the performers of what startPagePrompt, localAgentSession and assistantLoop decide. Nothing here
    // decides a route, a refusal or whether a draft may be sent (rule 9): the frame assembles rendering input (an
    // AskContext), shows the pop-up, reports the person's answers as facts and performs the effects. ---------------

    /** Which assistant a catalogue item drafts for: the session's mode. */
    private telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.Mode askMode() {
        return sessionSnapshot().localAgent().mode() == telamin.fluxtion.audit.analyser.analyser.session.AssistantMode.LOCAL_AGENT
                ? telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.Mode.CLAUDE_CODE
                : telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.Mode.IN_APP;
    }

    /**
     * §5.5: the frame's rendering input when a menu opens — selected indexes, the flagged subset, the current record,
     * the open log's file NAME, identity digest and generation, and the cycle's node ids. Pointers only: no value, note
     * or finding has a place to go.
     */
    private telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.Builder askContext() {
        var snap = sessionSnapshot();
        var b = telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.builder(askMode())
                .inProcessActions(config.assistantActionsInProcess);
        if (store != null && snap.logOpen() && snap.logPath() != null) {
            String name = java.nio.file.Path.of(snap.logPath()).getFileName() == null ? snap.logPath()
                    : java.nio.file.Path.of(snap.logPath()).getFileName().toString();
            b.log(name, telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(snap.logPath()),
                    snap.logGeneration(), store.size());
            int[] rows = tablePanel.selectedModelRows();
            java.util.List<Integer> selected = new java.util.ArrayList<>();
            for (int r : rows) selected.add(r);
            b.selected(selected).flagged(java.util.Set.copyOf(flaggedRows));
            if (rows.length > 0) {
                b.current(rows[rows.length - 1]);
                if (rows.length == 1) {
                    java.util.List<String> ids = new java.util.ArrayList<>();
                    for (var n : store.record(rows[0]).nodeLogs()) ids.add(n.instanceId());
                    b.cycleNodeIds(ids);
                }
            }
        }
        Path graph = topologyPanel.loadedGraphFile();
        if (graph != null && graph.getFileName() != null) b.graphName(graph.getFileName().toString());
        return b;
    }

    /** M77-2: " (set up AI first)" while nothing is set up and the wizard is the entry — the node's words; else "". */
    private String askCue() {
        if (session == null) return "";
        var s = sessionSnapshot().aiSetup();
        return s.nothingSetUp() ? telamin.fluxtion.audit.analyser.analyser.session.AiSetupLines.ASK_CUE : "";
    }

    /** Code-view requests follow the record menu: append a draft, never send implicitly. */
    private void askCodeExplanation(String text) {
        composeDraft(new telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Draft(
                "CODE_EXPLAIN", text, null, 0), "explain displayed code");
    }

    private void copyCodeExplanation(String text) {
        try {
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                    new java.awt.datatransfer.StringSelection(text), null);
            status.setText("Code explanation prompt copied — nothing sent");
        } catch (IllegalStateException | java.awt.HeadlessException unavailable) {
            status.setText("Clipboard unavailable — try Copy prompt again");
        }
    }

    /** The registry's items for {@code surface}: the label in the mode in force, disabled with the reason. */
    private java.util.List<JMenuItem> askItems(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface surface,
                                               telamin.fluxtion.audit.analyser.analyser.assistant.AskContext ctx) {
        java.util.List<JMenuItem> out = new java.util.ArrayList<>();
        for (var item : telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.items(surface, ctx)) {
            // M77-2 (review R1-23): while nothing is set up, the Ask items keep their question and add the cue
            JMenuItem m = UiText.menuItem(item.label() + askCue());
            m.setEnabled(item.enabled());
            m.setToolTipText(UiText.tooltip(item.enabled()
                    ? "Drafts a question naming where to look; nothing is sent until you press Send"
                    : item.disabledReason()));
            m.putClientProperty("ask.entry", item.entry().id());
            m.addActionListener(e -> askFromCatalogue(item.entry(), surface, ctx));
            out.add(m);
        }
        return out;
    }

    /** §5.5: the surfaces that are not the frame's own hand over their pointers; the items come from the registry. */
    private AskMenus askMenus() {
        return new AskMenus() {
            @Override public java.util.List<JMenuItem> forNode(String instanceId, int position, Boolean logged) {
                return askItems(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.TOPOLOGY_NODE,
                        askContext().node(instanceId, position, logged).build());
            }
            @Override public java.util.List<JMenuItem> forChart(String chartName, String series, long at, Integer noteNumber,
                                                              Long windowFrom, Long windowTo) {
                var b = askContext().chartPoint(chartName, series, at, nearestRecord(at), noteNumber);
                if (windowFrom != null && windowTo != null) rangeInto(b, windowFrom, windowTo);
                return askItems(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.CHART_POINT, b.build());
            }
            @Override public java.util.List<JMenuItem> forRange(long from, long to) {
                var b = askContext();
                rangeInto(b, from, to);
                return askItems(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.TIME_SLIDER, b.build());
            }
        };
    }

    /** The record whose log time is nearest {@code at} (a pointer for Q4), or null with no log. */
    private Integer nearestRecord(long at) {
        if (store == null || store.size() == 0) return null;
        int best = 0;
        long bestGap = Long.MAX_VALUE;
        var idx = store.index();
        for (int i = 0; i < store.size(); i++) {
            Long t = idx.logTime(i);
            if (t == null) continue;
            long gap = Math.abs(t - at);
            if (gap < bestGap) {
                bestGap = gap;
                best = i;
            }
        }
        return best;
    }

    /** Q6's pointers for a window: its first and last record and the count, from the index (the analyser's own count). */
    private void rangeInto(telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.Builder b, long from, long to) {
        if (store == null) return;
        int first = -1, last = -1, count = 0;
        var idx = store.index();
        for (int i = 0; i < store.size(); i++) {
            Long t = idx.logTime(i);
            if (t == null || t < from || t > to) continue;
            if (first < 0) first = i;
            last = i;
            count++;
        }
        b.range(from, to, first < 0 ? null : first, last < 0 ? null : last, count);
    }

    /** The toolbar and the detail panel: Q1 with one row, Q2 with more (§5.5). */
    private void askSingle(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface surface) {
        var ctx = askContext().build();
        var item = telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.singleAction(surface, ctx);
        if (item == null) {
            status.setText(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("surface." + surface.name() + ".none"));
            return;
        }
        if (!item.enabled()) {
            status.setText(item.label() + ": " + item.disabledReason());
            return;
        }
        askFromCatalogue(item.entry(), surface, ctx);
    }

    /** The single-action entrances follow the selection: their label and tooltip are the question's (§5.5). */
    private void refreshAskEntrances(int selected) {
        var ctx = askContext().build();
        var tool = telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.singleAction(
                telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.TOOLBAR, ctx);
        if (askToolButton != null) {
            askToolButton.setEnabled(selected > 0 && tool != null && tool.enabled());
            askToolButton.setToolTipText(UiText.tooltip(tool == null
                    ? telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("surface.TOOLBAR.none")
                    : tool.enabled() ? tool.label() : tool.label() + " — " + tool.disabledReason()));
        }
        var detail = telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.singleAction(
                telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface.DETAIL_BUTTON, ctx);
        detailPanel.setAskEntrance(detail == null
                ? telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("surface.DETAIL_BUTTON.none")
                : detail.enabled() ? detail.label() + askCue() : detail.label() + " — " + detail.disabledReason(),
                detail != null && detail.enabled());
    }

    /**
     * OD-74.14 (owner decision 2026-10-17: the "Ask Claude this?" pop-up is cut, in both modes): a catalogue question
     * places its draft straight into the composer — appended after the person's text, the added lines highlighted,
     * nothing sent until Send — by reporting the composed draft as a fact the node places and arms. Under a recorded
     * tutorial the same action reveals the next recorded turn instead: no model, no process.
     */
    private void askFromCatalogue(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Entry entry,
                                  telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Surface surface,
                                  telamin.fluxtion.audit.analyser.analyser.assistant.AskContext ctx) {
        var walk = sessionSnapshot().walkPlayback();
        if (TutorialTurns.tutorial(walk)) {
            var next = TutorialTurns.next(walk);
            if (next == null) {
                status.setText(TutorialTurns.NO_MORE);
                return;
            }
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.WalkNavigated(
                    next.step() - walk.step()));
            return;
        }
        String why = telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.disabledReason(entry, surface, ctx);
        if (why != null) {
            status.setText(why);
            return;
        }
        composeDraft(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.compose(entry, surface, ctx),
                "ask " + entry.id() + " from " + surface.name().toLowerCase(java.util.Locale.ROOT));
    }

    /** A composed draft into the store of the assistant in force, reported as a fact. The words never enter it. */
    private void composeDraft(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Draft d, String origin) {
        if (d == null) return;
        if (session != null && sessionSnapshot().profiles().observedNone()) {
            // robot walkthrough #1 (2026-10-18): no assistant is chosen, so the question is not composed for the mode's
            // silent default — it is REPORTED as waiting; assistantProfile decides where it goes once one is chosen
            long ref = ++pendingDraftRef;
            pendingDrafts.put(ref, new ComposedDraft(d, origin));
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantDraftPending(ref,
                    d.questionId(), origin));
            return;
        }
        composeFor(askMode() == telamin.fluxtion.audit.analyser.analyser.assistant.AskContext.Mode.CLAUDE_CODE, d, origin);
    }

    /** A draft into the store of {@code claude} (Claude Code) or the in-app assistant, reported as composed for it. */
    private void composeFor(boolean claude, telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Draft d,
                            String origin) {
        if (claude) {
            long ref = localAgentStore.add(
                    telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentTranscript.Kind.USER, d.text());
            composedDrafts.put(ref, new ComposedDraft(d, origin));
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentDraftComposed(ref,
                    d.questionId(), d.logIdentity(), d.generation(), localAgentConsent(), origin));
        } else {
            long ref = assistantTranscript.add(
                    telamin.fluxtion.audit.analyser.analyser.assistant.AssistantTranscript.Kind.USER, d.text());
            composedDrafts.put(ref, new ComposedDraft(d, origin));
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantDraftComposed(ref,
                    d.questionId(), d.logIdentity(), d.generation(), origin));
        }
        while (composedDrafts.size() > 64) composedDrafts.remove(composedDrafts.keySet().iterator().next());
    }

    /** What a composed draft was, by its reference — to compose it again for the other assistant (walkthrough #1). */
    private record ComposedDraft(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Draft draft, String origin) {
    }

    private final java.util.Map<Long, ComposedDraft> pendingDrafts = new java.util.LinkedHashMap<>();
    private final java.util.Map<Long, ComposedDraft> composedDrafts = new java.util.LinkedHashMap<>();
    private long pendingDraftRef;

    /** PlacePendingDraftEffect: assistantProfile chose where the waiting question goes; it is composed for that assistant. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result placePendingDraft(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PlacePendingDraftEffect e) {
        ComposedDraft c = pendingDrafts.remove(e.draftRef());
        if (c != null) {
            composeFor(e.mode() == telamin.fluxtion.audit.analyser.analyser.session.AssistantMode.LOCAL_AGENT, c.draft(),
                    c.origin() + ", placed after the assistant was chosen");
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.DraftPlaced(e.opId(), e.draftRef(),
                c != null, c != null ? "" : "the question is no longer held");
    }

    /** PlaceRecoveryDraftEffect: the node chose the interrupted request and its fixed recovery line; nothing is sent. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result placeRecoveryDraft(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PlaceRecoveryDraftEffect e) {
        String text = localAgentStore.text(e.draftRef());
        String recovered = text + "\n\n" + e.fixedLine();
        composeFor(true, new telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Draft(
                "RECOVERY", recovered, null, 0), "recovery");
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.DraftPlaced(e.opId(), e.draftRef(), true, "");
    }

    /** RecomposeLocalAgentDraftsEffect: localAgentSession asked for these questions again, composed for Claude Code. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result recomposeLocalAgentDrafts(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RecomposeLocalAgentDraftsEffect e) {
        int placed = 0;
        for (long ref : e.draftRefs()) {
            ComposedDraft c = composedDrafts.get(ref);
            if (c == null) continue;
            composeFor(true, c.draft(), c.origin() + ", asked again for Claude Code");
            placed++;
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.DraftPlaced(e.opId(), 0, placed > 0,
                placed > 0 ? "" : "the question could not be composed again — ask it again from the records");
    }

    /** PrimeLocalAgentDraftEffect: reveal the assistant (programmatically: warm start never fires), append, light. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result primeLocalAgentDraft(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PrimeLocalAgentDraftEffect e) {
        String text = localAgentStore.text(e.draftRef());
        revealAssistant();
        localAgentPanel.appendDraft(e.draftRef(), text,
                telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("composer.hint.CLAUDE_CODE"),
                e.logGeneration());
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.DraftPlaced(e.opId(), e.draftRef(), true, "");
    }

    /** PrimeAssistantDraftEffect: the same for the in-app composer. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result primeAssistantDraft(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PrimeAssistantDraftEffect e) {
        String text = assistantTranscript.text(e.draftRef());
        revealAssistant();
        assistantPanel.appendDraft(e.draftRef(), text,
                telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("composer.hint.IN_APP"),
                e.logGeneration());
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.DraftPlaced(e.opId(), e.draftRef(), true, "");
    }

    /** §5.9: what resolves in the current snapshot — a set lookup per candidate, bounded. */
    private TranscriptView.Chips transcriptChips() {
        return new TranscriptView.Chips() {
            @Override public boolean isRecord(int index) { return store != null && index >= 0 && index < store.size(); }
            @Override public boolean isNode(String id) {
                var full = topologyPanel.fullTopology();
                if (full == null || full.nodes().size() > TranscriptView.MAX_NODE_IDS) return false;
                return telamin.fluxtion.audit.analyser.analyser.topology.GraphPairing.declaredNodeIds(full).contains(id);
            }
            @Override public boolean isChart(String name) {
                return config.savedGraphs.stream().anyMatch(g -> g.name().equals(name));
            }
            @Override public long generation() { return store == null ? 0 : sessionSnapshot().logGeneration(); }
        };
    }

    /** §5.9 / D-L3: where a chip goes — REVEAL calls only (OneDispatchModelTest holds the allow-list). */
    private TranscriptView.Navigator transcriptNavigator() {
        return new TranscriptView.Navigator() {
            @Override public void revealRecord(int index) { tablePanel.selectModelRow(index); }
            @Override public void revealNode(String id) {
                selectSideTab("Topology");
                topologyPanel.selectNode(id);
            }
            @Override public void revealChart(String name) {
                selectSideTab("Graph");
                graphTabs.selectGraph(name);
            }
            @Override public void say(String words) { sayToStatus(words); }
        };
    }

    /** Owner request 2026-10-17: the Assistant tab and the pop-out window carry a marker while the full posture is cued. */
    private void renderFullPostureMarkers(telamin.fluxtion.audit.analyser.analyser.session.LocalAgentState agent) {
        var cue = agent.fullCue();
        String marker = cue == telamin.fluxtion.audit.analyser.analyser.session.LocalAgentState.FullCue.NONE ? ""
                : agent.strongCue() ? " ◆◆" : " ◆";
        if (sideTabs != null) {
            int at = sideTabs.indexOfComponent(assistantDock);
            if (at >= 0) {
                boolean none = marker.isEmpty();
                boolean strong = agent.strongCue();
                if (!("Analyser assistant" + marker).equals(sideTabs.getTitleAt(at))) {
                    sideTabs.setTitleAt(at, none ? "Analyser assistant" : strong ? "Analyser assistant ◆◆" : "Analyser assistant ◆");
                }
                sideTabs.setToolTipTextAt(at, marker.isEmpty() ? null
                        : UiText.tooltip(LocalAgentPanel.fullBadgeText(agent)));
            }
        }
        if (assistantWindow != null) {
            String title = AssistantPanel.WINDOW_TITLE + (marker.isEmpty() ? "" : " —" + marker + " full Claude Code ("
                    + agent.cuePosture().fullMode().cli() + ")");
            if (!title.equals(assistantWindow.getTitle())) assistantWindow.setTitle(title);
        }
    }

    // ---- the start page's prompt (§5.8) -------------------------------------------------------------------------------

    private void renderStartPrompt(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        if (startPanel != null) {
            startPanel.renderPrompt(next.startPage(), next.localAgent());
            startPanel.renderExample(next.example());
        }
        checkStartFlow(next);
    }

    // ---- M74 UX: the assistant profile — assistantProfile decides when its cards open and whether Apply applies now;
    // the frame performs: it brings the panel forward, and writes the same settings Settings ▸ Assistant writes ---------

    /**
     * ApplyAssistantProfileEffect: the node accepted the person's Apply. The surface's details (the wizard holds them; no
     * fact does) are written to this machine's settings by {@code AssistantProfiles.apply} — the same fields Settings ▸
     * Assistant writes — and then reported exactly as a Settings save reports them: the mode, the consent, what can
     * answer, and the profile in force. localAgentSession and assistantLoop decide what the new settings mean.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result applyAssistantProfile(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ApplyAssistantProfileEffect e) {
        var before = telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.snapshot(config);
        // the details are those of the surface that asked: the wizard's (M77-2), or none for the quick switch
        var details = profileDetailsFor(e.origin());
        if (e.fullMode() != null) {
            // the full mode the node decided (the wizard's sub-choice), with the surface's other details
            details = new telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.Details(e.fullMode(),
                    details.claudeModel(), details.provider(), details.model(), details.apiKey());
        }
        telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.apply(e.profile(), details,
                config);
        // review P3+UX S4: the result reports the REAL save — a failed write puts the previous settings back and says so;
        // the mode change is assistantProfile's to ask for, after this fact
        String failure = saveConfigReporting();
        if (failure != null) {
            telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.restore(before, config);
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantProfileApplied(e.opId(),
                    e.request(), e.profile(), false, "the settings could not be saved, so nothing changed ("
                    + telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(failure) + ")", e.origin());
        }
        reportAssistantSettings();
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantProfileApplied(e.opId(),
                e.request(), e.profile(), true, "", e.origin());
    }

    /**
     * The details of the surface whose Apply this is: the wizard's (Screen 2a's mode, Other options' key), or — for the
     * Assistant ▾ quick switch, which asks for none (M77-4) — this machine's own, so a switch keeps Full's mode and the
     * models as Settings ▸ Assistant set them.
     */
    telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.Details profileDetailsFor(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileOrigin origin) {
        if (origin == telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProfileOrigin.SETUP
                && aiSetupWindow != null) {
            return aiSetupWindow.details();      // Other options: the in-app details the person typed in the wizard
        }
        return new telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.Details(config.claudeCodeFullMode,
                null, null, null, null);
    }

    /** Review PR151 F4: modal in the application; a frame test shows it modeless so its thread stays free. */
    boolean fullProfileConfirmModal = true;
    /** For the frame test: the confirmation last shown for the cards' Full Claude Code. */
    SafeChoice.Asked fullProfileAsked;

    /**
     * ConfirmFullProfileEffect (review PR151 F4, owner 2026-10-18): the cards' Full Claude Code asks what Settings ▸
     * Assistant asks — the same warning in the same dialog, Cancel the default. Shown outside the dispatch; the answer is
     * reported as a fact, and assistantProfile decides what it means. Nothing is written here.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result confirmFullProfile(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmFullProfileEffect e) {
        SwingUtilities.invokeLater(() -> {
            // the surface that asked owns the confirmation: the wizard while it is open, else the assistant's window
            Window owner = aiSetupWindow != null && aiSetupWindow.isVisible() ? aiSetupWindow
                    : SwingUtilities.getWindowAncestor(assistantPanel);
            SafeChoice.Asked asked = ConfigPanel.fullPostureDialog(owner == null ? this : owner, fullProfileConfirmModal);
            fullProfileAsked = asked;
            asked.dialog().addWindowListener(new java.awt.event.WindowAdapter() {
                private boolean said;

                @Override public void windowClosed(java.awt.event.WindowEvent w) {
                    if (said || session == null) return;
                    said = true;
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                            .AssistantFullProfileAnswered(e.request(), asked.chosenRisky()));
                }
            });
            asked.dialog().setVisible(true);
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantProfilesShown(e.opId());
    }

    /** ChooseAssistantModeEffect (review P3+UX S4): the node asked for the mode; it is reported as the mode choice. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result chooseAssistantMode(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ChooseAssistantModeEffect e) {
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantModeChosen(e.mode(),
                e.origin()));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantProfilesShown(e.opId());
    }

    // ---- M77: Set up AI — aiSetup decides; the frame performs and reports facts (rule 9) ---------------------------

    /** For the frame tests: the environment the two checks resolve and run claude with (null: this process's). */
    java.util.Map<String, String> setupEnvironmentForTest;
    /** For the frame tests: the checks' runner (null: real processes). */
    telamin.fluxtion.audit.analyser.analyser.assistant.setup.ClaudeProbes.Runner setupRunnerForTest;
    /** Where claude was found, by reference: the view renders it shortened, the snapshot never carries it. */
    private final java.util.Map<Long, Path> setupPaths = new java.util.LinkedHashMap<>();
    private long setupPathNext = 1;
    private Path setupProbeRoot;

    /** The window is the wizard's view (M77-2); this only makes it visible. Its contents render AiSetupState. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result showAiSetup(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowAiSetupEffect e) {
        SwingUtilities.invokeLater(this::frontAiSetupWindow);
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(), "show");
    }

    /** M77-2: the one Set up AI window, created on the node's first ShowAiSetupEffect. */
    AiSetupWindow aiSetupWindow;

    /** Create the one window, or bring it to the front; what it shows is rendered from AiSetupState. */
    void frontAiSetupWindow() {
        if (aiSetupWindow == null) {
            aiSetupWindow = new AiSetupWindow(this, new AiSetupWindow.Host() {
                @Override public void choose(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Choice c) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupChoiceMade(c));
                }
                @Override public void posture(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Posture p, String mode) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupPostureChosen(p, mode));
                }
                @Override public void proceed(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Step step, boolean keyEntered) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupContinue(step, keyEntered));
                }
                @Override public void back(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Step step) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupBack(step));
                }
                @Override public void cancel() {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupCancelled("set up window"));
                }
                @Override public void checkAgain(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.CheckKind k) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupCheckAgain(k));
                }
                @Override public void copy(String text) {
                    java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                            new java.awt.datatransfer.StringSelection(text), null);
                }
                @Override public void installHelp() {
                    openDocsUrl("https://docs.claude.com/en/docs/claude-code/setup");
                }
                @Override public void suggested(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Suggested sg) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupSuggestedTaken(sg));
                }
                @Override public String shownPath(long ref) {
                    return AiSetupWindow.shorten(setupPath(ref), Path.of(System.getProperty("user.home")));
                }
                // ---- M77-3: Screen 2b — the person's acts, reported; aiSetup and actionListener decide
                @Override public void client(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Client c) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupClientChosen(c));
                }
                @Override public void access(boolean on) {
                    requestExternalAccess(on, telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AccessOrigin.SETUP);
                }
                @Override public void copy(telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CopyWhat what) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupCopyRequested(what));
                }
                @Override public void register() {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupRegisterRequested());
                }
                @Override public void moreOptions() {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupMoreOptions());
                }
                @Override public void alsoTurnOff(boolean on) {
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupAlsoTurnOffChosen(on));
                }
                @Override public void saveSnippet() {
                    saveGenericSnippet();
                }
                @Override public String commandText(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Client c) {
                    return c == telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Client.GENERIC
                            ? mcpRegistrar().genericConfiguration()
                            : mcpRegistrar().copyCommand(c == telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Client.CODEX);
                }
                @Override public String clientLabel(long ref) {
                    return setupLabels.get(ref);
                }
            });
            renderAiSetupWindow(sessionSnapshot().aiSetup());
        }
        if (!aiSetupWindow.isVisible()) {
            aiSetupWindow.setLocationRelativeTo(this);
            aiSetupWindow.setVisible(true);
        }
        aiSetupWindow.toFront();
    }

    /** Render Set up AI from the snapshot on every surface that shows it: the window, the start page, the panel. */
    private void renderAiSetup(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        var s = next.aiSetup();
        if (startPanel != null) startPanel.renderAiSetup(s);
        renderAiSetupWindow(s);
        // §7.4: the closing line names what is in force — the node's words, shown once when they change
        if (!s.open() && !s.line().isBlank() && !s.line().equals(aiSetupLineShown)) status.setText(s.line());
        aiSetupLineShown = s.line();
        aiSetupTurnOff.setVisible(s.external().offerTurnOff());   // OD-77.11: rendered from the node's offer only
    }

    private String aiSetupLineShown = "";

    private void renderAiSetupWindow(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState s) {
        if (aiSetupWindow == null) return;
        aiSetupWindow.render(s, config.claudeCodeModel, config.llmProvider, config.llmModel,
                config.apiKey != null && !config.apiKey.isBlank());
        if (!s.open() && aiSetupWindow.isVisible()) aiSetupWindow.setVisible(false);
    }

    /** §6.4: the Summary's suggested action, with the frame's existing actions. Nothing is sent. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result runSuggestedAction(telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RunSuggestedActionEffect e) {
        switch (e.suggested()) {
            case OPEN_SAMPLE -> SwingUtilities.invokeLater(() -> openSampleProject());
            case TOUR -> SwingUtilities.invokeLater(() -> openSampleProject(true));
            default -> { }
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(), "suggested");
    }

    /** The path a check found claude at, by its reference (for the view only). */
    Path setupPath(long ref) {
        return setupPaths.get(ref);
    }

    private java.util.Map<String, String> setupEnvironment() {
        return setupEnvironmentForTest != null ? setupEnvironmentForTest : System.getenv();
    }

    /** Screen 1's badges: the one resolver for Claude Code and for Codex — files only, nothing is run (S2). */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result observeAiClients(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ObserveAiClientsEffect e) {
        postStartAvailability();
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiClientsObserved(
                telamin.fluxtion.audit.analyser.analyser.assistant.localagent.ClaudeResolver.resolveCodex(
                        setupEnvironment(), Path.of(System.getProperty("user.home"))).found(),
                launchCommand().isPresent()));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "observeClients");
    }

    private telamin.fluxtion.audit.analyser.analyser.assistant.setup.ClaudeProbes setupProbes() {
        java.util.function.Supplier<Path> root = this::setupScratchRoot;   // the private scratch area (S10)
        return setupRunnerForTest != null
                ? new telamin.fluxtion.audit.analyser.analyser.assistant.setup.ClaudeProbes(setupRunnerForTest, root)
                : telamin.fluxtion.audit.analyser.analyser.assistant.setup.ClaudeProbes.system(root);
    }

    /** claude --version, off the event thread, reported as ClaudeObserved for the node's probe id. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result probeClaude(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ProbeClaudeEffect e) {
        var probes = setupProbes();
        var env = java.util.Map.copyOf(setupEnvironment());
        Path home = Path.of(System.getProperty("user.home"));
        Background.run(() -> probes.version(env, home, e.full()), v -> {
            long ref = 0;
            if (v.executable() != null) {
                ref = setupPathNext++;
                setupPaths.put(ref, v.executable());
                while (setupPaths.size() > 16) setupPaths.remove(setupPaths.keySet().iterator().next());
            }
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ClaudeObserved(e.probe(),
                    v.outcome(), v.version(), ref));
        }, err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ClaudeObserved(
                e.probe(), telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProbeOutcome.DID_NOT_RUN, "", 0)));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "probeClaude");
    }

    /** claude auth status --json, off the event thread, parsed at the boundary, reported as ClaudeAuthObserved. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result probeClaudeAuth(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ProbeClaudeAuthEffect e) {
        var probes = setupProbes();
        var env = java.util.Map.copyOf(setupEnvironment());
        Path home = Path.of(System.getProperty("user.home"));
        Background.run(() -> probes.auth(env, home, e.full()), a -> session().post(
                new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ClaudeAuthObserved(e.probe(),
                        a.outcome(), a.loggedIn(), a.method(), a.plan(), a.keySource())),
                err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ClaudeAuthObserved(
                        e.probe(), telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AuthOutcome.DID_NOT_RUN,
                        false, null, null, null)));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "probeClaudeAuth");
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result persistSetupDismissed(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PersistSetupDismissedEffect e) {
        config.assistantSetupDismissed = true;
        saveConfigQuietly();
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "persistDismissed");
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result persistSetupClient(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PersistSetupClientEffect e) {
        config.assistantSetupClient = e.client() == null ? null : e.client().stored();
        saveConfigQuietly();
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "persistClient");
    }

    /**
     * Screen 2b's More options… (OD-77.12, M77-4): today's client dialog, at the chosen client — reachable only from
     * here, for what the wizard does not do (project-scope copy, remove, Claude Desktop's note, Check connection).
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result openClientSetup(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenClientSetupEffect e) {
        McpSetupDialog.Target target = switch (e.client() == null
                ? telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Client.CLAUDE_CODE : e.client()) {
            case CODEX -> McpSetupDialog.Target.CODEX;
            case GENERIC -> McpSetupDialog.Target.GENERIC;
            case CLAUDE_CODE, NONE -> McpSetupDialog.Target.CLAUDE_CODE;
        };
        SwingUtilities.invokeLater(() -> McpSetupDialog.show(this, config, () -> {
            onConfigChanged();
            refreshMcpIndicator();
        }, target, false));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "openClientSetup");
    }

    // ---- M77-3: the external client path (spec-ai-setup-wizard.md §6.3, §9) — the nodes decide; these perform ----------

    /** For the frame tests: confirmations shown modeless, so the test thread stays free. */
    boolean setupConfirmModal = true;
    /** For the frame tests: the external-access and registration confirmations last shown. */
    SafeChoice.Asked externalAccessAsked;
    SafeChoice.Asked registerAsked;
    /** For the frame tests: the registrar (null: the real clients, resolved by the one resolver). */
    telamin.fluxtion.audit.analyser.analyser.mcp.McpRegistrar mcpRegistrarForTest;
    /** For the frame tests: the launcher (null: the JBang install or the running jar, as M42 finds them). */
    java.util.Optional<telamin.fluxtion.audit.analyser.analyser.mcp.McpLaunchCommand> launchCommandForTest;
    /** For the frame tests: what the last Copy put on the clipboard. */
    String setupCopiedForTest;
    /** For the frame tests: the 2-minute tip, in milliseconds (null: two minutes). */
    Integer setupTimerMillisForTest;
    /** The verbatim vectors each registration confirmation showed — the ones its RegisterMcpEffect runs (S5). */
    private final java.util.Map<Long, java.util.List<java.util.List<String>>> registerVectors = new java.util.HashMap<>();
    /** What a client called itself, by reference (OD-77.8): the view renders it, the snapshot never carries it. */
    private final java.util.Map<Long, String> setupLabels = new java.util.LinkedHashMap<>();
    private long setupLabelNext = 1;
    /** The live check's armed watch (0: none) — held here so a rebuilt server gets it again (R1-18). */
    private long armedClientWatch;
    private long externalAccessRequestNext;
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpReadiness readinessReported;
    /** OD-77.11: the status bar's one-click "Turn it off" after a cancelled wizard turned access on. */
    final JButton aiSetupTurnOff = UiText.button(telamin.fluxtion.audit.analyser.analyser.session.AiSetupLines.TURN_IT_OFF);

    /** Every door's ask for external access (§9.2): reported as one fact; actionListener decides. */
    void requestExternalAccess(boolean on, telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AccessOrigin origin) {
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExternalAccessRequested(
                ++externalAccessRequestNext, on, origin));
    }

    java.util.Optional<telamin.fluxtion.audit.analyser.analyser.mcp.McpLaunchCommand> launchCommand() {
        if (launchCommandForTest != null) return launchCommandForTest;
        var jbang = telamin.fluxtion.audit.analyser.analyser.mcp.McpLaunchCommand.installedJbang(
                Path.of(System.getProperty("user.home")));
        return jbang.isPresent() ? jbang : telamin.fluxtion.audit.analyser.analyser.mcp.McpLaunchCommand.runningJar();
    }

    /** The registrar: the one resolver's client, run in a fresh empty folder under the private scratch area (S10). */
    telamin.fluxtion.audit.analyser.analyser.mcp.McpRegistrar mcpRegistrar() {
        if (mcpRegistrarForTest != null) return mcpRegistrarForTest;
        return new telamin.fluxtion.audit.analyser.analyser.mcp.McpRegistrar(setupEnvironment(),
                Path.of(System.getProperty("user.home")), launchCommand(), this::setupScratchRoot);
    }

    private Path setupScratchRoot() {
        if (setupProbeRoot == null) {
            try {
                setupProbeRoot = java.nio.file.Files.createTempDirectory("analyser-setup-",
                        java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            } catch (UnsupportedOperationException | java.io.IOException notPosix) {
                try {
                    setupProbeRoot = java.nio.file.Files.createTempDirectory("analyser-setup-");
                } catch (java.io.IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                }
            }
        }
        return setupProbeRoot;
    }

    /** ConfirmExternalAccessEffect (§9.2): the SafeChoice — Cancel the default; the answer is a fact. Nothing is written. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result confirmExternalAccess(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmExternalAccessEffect e) {
        SwingUtilities.invokeLater(() -> {
            Window owner = aiSetupWindow != null && aiSetupWindow.isVisible() ? aiSetupWindow
                    : java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
            SafeChoice.Asked asked = SetupConfirmations.externalAccess(owner == null ? this : owner, setupConfirmModal);
            externalAccessAsked = asked;
            asked.dialog().addWindowListener(new java.awt.event.WindowAdapter() {
                private boolean said;

                @Override public void windowClosed(java.awt.event.WindowEvent w) {
                    if (said || session == null) return;
                    said = true;
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                            .ExternalAccessAnswered(e.request(), asked.chosenRisky()));
                }
            });
            asked.dialog().setVisible(true);
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "confirmExternalAccess");
    }

    /**
     * SetExternalAccessEffect: the ONE writer of {@code assistant.rest} (besides M19.7's {@code --rest} start-up write) —
     * write, save, report the switch. actionListener decided; this decides nothing.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result setExternalAccess(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.SetExternalAccessEffect e) {
        config.assistantActionsRest = e.on();
        saveConfigQuietly();
        reportRestSwitch();
        SwingUtilities.invokeLater(this::refreshMcpIndicator);
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "setExternalAccess");
    }

    /** RequestExternalAccessEffect (OD-77.5): aiSetup's ask, made as a door makes it. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result requestExternalAccessFor(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RequestExternalAccessEffect e) {
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExternalAccessRequested(
                e.request(), e.on(), telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AccessOrigin.SETUP));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "requestExternalAccess");
    }

    private static boolean codex(telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Client c) {
        return c == telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Client.CODEX;
    }

    /** CheckMcpRegistrationEffect: the client's own mcp get, off the event thread, in an empty folder. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result checkMcpRegistration(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CheckMcpRegistrationEffect e) {
        var registrar = mcpRegistrar();
        Background.run(() -> registrar.check(codex(e.client())), found -> session().post(
                new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpRegistrationObserved(e.probe(),
                        e.client(), switch (found) {
                            case PRESENT -> telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RegistrationOutcome.PRESENT;
                            case ABSENT -> telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RegistrationOutcome.ABSENT;
                            case INDETERMINATE -> telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RegistrationOutcome.INDETERMINATE;
                        })),
                err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpRegistrationObserved(
                        e.probe(), e.client(),
                        telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RegistrationOutcome.INDETERMINATE)));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "checkMcpRegistration");
    }

    /** For the frame tests: the bridge check's answer instead of starting a bridge (null: the real probe). */
    java.util.function.Supplier<telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge> bridgeProbeForTest;

    /**
     * ProbeBridgeEffect: Screen 2b's Check connection — the launcher a client is registered with, started off the event
     * thread and asked what is open (McpConnectionProbe, the client dialog's check). Reports the status as a fact.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result probeBridge(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ProbeBridgeEffect e) {
        var command = launchCommand();
        var forTest = bridgeProbeForTest;
        Background.run(() -> {
                    if (forTest != null) return forTest.get();
                    if (command.isEmpty()) return telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge.LAUNCH_FAILED;
                    var r = new telamin.fluxtion.audit.analyser.analyser.mcp.McpConnectionProbe(command.get(),
                            telamin.fluxtion.audit.analyser.analyser.net.RestEndpointFile.wellKnown()).probe();
                    return switch (r.status()) {
                        case VERIFIED -> telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge.VERIFIED;
                        case REST_OFF -> telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge.REST_OFF;
                        case OTHER_INSTANCE -> telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge.OTHER_INSTANCE;
                        case LAUNCH_FAILED -> telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge.LAUNCH_FAILED;
                        case PROTOCOL_FAILED -> telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge.PROTOCOL_FAILED;
                        case ACTION_FAILED -> telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge.ACTION_FAILED;
                    };
                },
                status -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BridgeObserved(
                        e.probe(), status)),
                err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.BridgeObserved(
                        e.probe(), telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Bridge.LAUNCH_FAILED)));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "probeBridge");
    }

    /** ConfirmRegisterEffect (§9.3): the verbatim vectors, kept for the request, shown under the SafeChoice rule. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result confirmRegister(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmRegisterEffect e) {
        java.util.List<java.util.List<String>> vectors = mcpRegistrar().vectors(codex(e.client()), e.replace());
        registerVectors.put(e.request(), vectors);
        SwingUtilities.invokeLater(() -> {
            if (vectors.isEmpty()) {     // nothing could be shown, so nothing may run
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RegisterAnswered(
                        e.request(), false));
                return;
            }
            Window owner = aiSetupWindow != null && aiSetupWindow.isVisible() ? aiSetupWindow : this;
            SafeChoice.Asked asked = SetupConfirmations.register(owner, e.client(), e.replace(), vectors,
                    setupConfirmModal);
            registerAsked = asked;
            asked.dialog().addWindowListener(new java.awt.event.WindowAdapter() {
                private boolean said;

                @Override public void windowClosed(java.awt.event.WindowEvent w) {
                    if (said || session == null) return;
                    said = true;
                    if (!asked.chosenRisky()) registerVectors.remove(e.request());
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.RegisterAnswered(
                            e.request(), asked.chosenRisky()));
                }
            });
            asked.dialog().setVisible(true);
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "confirmRegister");
    }

    /** RegisterMcpEffect (S5): run THE vectors the confirmation showed — never re-rendered. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result registerMcp(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RegisterMcpEffect e) {
        java.util.List<java.util.List<String>> shown = registerVectors.remove(e.request());
        var registrar = mcpRegistrar();
        if (shown == null) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpRegistrationChanged(
                    e.request(), e.client(), false));
        } else {
            Background.run(() -> registrar.run(codex(e.client()), shown), ok -> session().post(
                    new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpRegistrationChanged(e.request(),
                            e.client(), ok)),
                    err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents
                            .McpRegistrationChanged(e.request(), e.client(), false)));
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(),
                "registerMcp");
    }

    /** CopyToClipboardEffect: the text for {@code what}; nothing is run or sent. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result copyForSetup(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CopyToClipboardEffect e) {
        String text = switch (e.what()) {
            case REGISTER_COMMAND -> mcpRegistrar().copyCommand(codex(e.client()));
            case GENERIC_CONFIG -> mcpRegistrar().genericConfiguration();
            case LIVE_QUESTION -> telamin.fluxtion.audit.analyser.analyser.session.AiSetupLines.LIVE_QUESTION;
            case FIRST_QUESTION -> telamin.fluxtion.audit.analyser.analyser.session.AiSetupLines.FIRST_QUESTION;
        };
        setupCopiedForTest = text;
        try {
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                    new java.awt.datatransfer.StringSelection(text), null);
        } catch (IllegalStateException | java.awt.HeadlessException noClipboard) {
            // the text is still shown on screen to select by hand
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(), "copy");
    }

    /** Save snippet… for another MCP client: the person chooses the file; no client configuration is inferred. */
    private void saveGenericSnippet() {
        String text = mcpRegistrar().genericConfiguration();
        if (text.isBlank()) return;
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Save the MCP configuration snippet");
        chooser.setSelectedFile(new java.io.File("fluxtion-analyser-mcp.json"));
        Window owner = aiSetupWindow != null && aiSetupWindow.isVisible() ? aiSetupWindow : this;
        if (chooser.showSaveDialog(owner) != JFileChooser.APPROVE_OPTION) return;
        Path selected = chooser.getSelectedFile().toPath();
        if (java.nio.file.Files.exists(selected) && !SafeChoice.ask(owner, "Replace the file?",
                SetupConfirmations.plain("Replace " + selected.getFileName() + "? Only this MCP snippet is written."),
                "Replace", "Cancel")) {
            return;
        }
        try {
            java.nio.file.Files.writeString(selected, text + System.lineSeparator());
        } catch (java.io.IOException ex) {
            JOptionPane.showMessageDialog(owner, "Could not save the snippet. Choose another file.", "Save snippet",
                    JOptionPane.WARNING_MESSAGE);
        }
    }

    /** WatchExternalClientEffect (§9.4): hold the watch and give it to the server, now and after any rebuild. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result watchExternalClient(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.WatchExternalClientEffect e) {
        armedClientWatch = e.watch();
        applyClientWatch();
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(), "watch");
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result unwatchExternalClient(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.UnwatchExternalClientEffect e) {
        if (armedClientWatch == e.watch()) {
            armedClientWatch = 0;
            if (actionServer != null) actionServer.unwatchExternalClient();
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(), "unwatch");
    }

    /** The server reports once, on its own thread; the sighting is posted on the event thread as a fact. */
    private void applyClientWatch() {
        if (actionServer == null) return;
        long w = armedClientWatch;
        if (w == 0) {
            actionServer.unwatchExternalClient();
            return;
        }
        actionServer.watchExternalClient(label -> {
            long at = System.currentTimeMillis();
            SwingUtilities.invokeLater(() -> {
                if (armedClientWatch == w) armedClientWatch = 0;
                long ref = 0;
                if (label != null && !label.isBlank()) {
                    ref = setupLabelNext++;
                    setupLabels.put(ref, label);
                    while (setupLabels.size() > 16) setupLabels.remove(setupLabels.keySet().iterator().next());
                }
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExternalClientSeen(w,
                        at, ref));
            });
        });
    }

    /** AiSetupTimerEffect: time reported as a fact for the node's watch — the timer decides nothing. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result startSetupTimer(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.AiSetupTimerEffect e) {
        int millis = setupTimerMillisForTest != null ? setupTimerMillisForTest : e.seconds() * 1000;
        javax.swing.Timer t = new javax.swing.Timer(millis, x -> session().post(
                new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupTimerFired(e.watch())));
        t.setRepeats(false);
        t.start();
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupEffectStarted(e.opId(), "timer");
    }

    /** The readiness poll's observation, posted on change (M77-3); the poll still paints the light as before. */
    private void reportReadiness(telamin.fluxtion.audit.analyser.analyser.mcp.McpSetupState.LocalStatus status) {
        if (session == null || status == null) return;
        var r = switch (status) {
            case OFF -> telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpReadiness.OFF;
            case STARTING -> telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpReadiness.STARTING;
            case READY -> telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpReadiness.READY;
            case OTHER_INSTANCE -> telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpReadiness.OTHER_INSTANCE;
        };
        if (r == readinessReported) return;
        readinessReported = r;
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.McpReadinessObserved(r));
    }

    /** What the machine now says about the assistants — the facts a Settings save reports, and the profile in force. */
    private void reportAssistantSettings() {
        if (session == null) return;
        if (localAgentAdapter != null) {
            session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentConsentChanged(
                    localAgentConsent()));
        }
        postStartAvailability();
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantProfileObserved(
                telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.inForce(config)));
    }

    /** The facts a new session needs about this machine: the remembered mode, what can answer, the consent's posture. */
    private void postStartupFacts() {
        reportRestSwitch();   // review B5: actionListener decides whether to listen
        // M77 §8.5 (review R1-3, ★ T21): the mode is derived from the profile in force, for EVERY profile — so the
        // remembered mode can never contradict it, and a key stored before profiles keeps the in-app assistant answering
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantModeChosen(
                telamin.fluxtion.audit.analyser.analyser.session.AiSetupDerived.startupMode(
                        telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.inForce(config)),
                "derived from the profile in force"));
        // M77: the two machine-tier keys, and whether an agent started this process (--rest: nobody at the screen)
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AiSetupStartupObserved(
                config.assistantSetupDismissed,
                telamin.fluxtion.audit.analyser.analyser.session.AiSetupState.Client.parse(config.assistantSetupClient),
                Boolean.getBoolean(telamin.fluxtion.audit.analyser.Main.REST_PROPERTY),
                telamin.fluxtion.audit.analyser.analyser.config.LegacyKeyFile.presentUnder(
                        Path.of(System.getProperty("user.home")))));
        postStartAvailability();
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentConsentChanged(localAgentConsent()));
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantProfileObserved(
                telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.inForce(config)));
    }

    /** OD-74.23: what can answer — the switch, the resolver (a file check; nothing run), a provider, in-process actions. */
    private void postStartAvailability() {
        if (session == null) return;
        // review M74 usability #10a: file exchange on or off, so an approval is never asked for a write it would refuse
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantFileExchangeObserved(
                config.assistantExports));
        session.post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageAvailability(
                config.claudeCodeAllowed, claudeFound(), inAppCanAnswer(), config.assistantActionsInProcess,
                telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.inAppReady(config)));
    }

    /** Test seam: what the resolver would say (a frame test has no {@code claude} installed). Null: ask the resolver. */
    Boolean claudeFoundForTest;

    private boolean claudeFound() {
        if (claudeFoundForTest != null) return claudeFoundForTest;
        return telamin.fluxtion.audit.analyser.analyser.assistant.localagent.ClaudeResolver.resolve(System.getenv(),
                Path.of(System.getProperty("user.home"))).executable() != null;
    }

    private String claudeSearchedLine() {
        return String.join(", ", telamin.fluxtion.audit.analyser.analyser.assistant.localagent.ClaudeResolver.resolve(
                System.getenv(), Path.of(System.getProperty("user.home"))).searched());
    }

    /** A provider with a key, or a local provider (OD-74.23). */
    private boolean inAppCanAnswer() {
        // M74 UX: under the Off profile nothing answers, though a key may still be stored on this machine
        return telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.inAppReady(config)
                && !telamin.fluxtion.audit.analyser.analyser.assistant.AssistantProfiles.off(config);
    }

    private boolean workspaceOpen() {
        boolean designOpen = session != null && session.processor().designSession.path() != null;
        return store != null || topologyPanel.hasGraph() || project.hasProject() || designOpen;
    }

    /** OD-74.23: the mode the person chose, remembered on this machine (machine tier). */
    private void rememberMode(telamin.fluxtion.audit.analyser.analyser.session.AssistantMode mode) {
        String m = mode == telamin.fluxtion.audit.analyser.analyser.session.AssistantMode.LOCAL_AGENT ? "LOCAL_AGENT" : "IN_APP";
        if (m.equals(config.claudeCodeLastMode)) return;
        config.claudeCodeLastMode = m;
        saveConfigQuietly();
    }

    private long startPageWord(String text) {
        if (text == null || text.isEmpty()) return 0;
        long ref = startPageWordNext++;
        startPageWords.put(ref, text);
        while (startPageWords.size() > 32) startPageWords.remove(startPageWords.keySet().iterator().next());
        return ref;
    }

    private String startPageWordText(long ref) {
        return ref == 0 ? null : startPageWords.get(ref);
    }

    /** The start page's button: the person's act, reported with what this machine says can answer. */
    private void pressStartPrompt(String entryId, String text) {
        // robot re-walk #3: the words are checked here, where they are; only the verdict travels
        boolean aboutEvidence = "NONE".equals(entryId)
                && telamin.fluxtion.audit.analyser.analyser.assistant.EvidenceQuestion.reads(text);
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPagePromptSent(
                ++startPageRequest, entryId, startPageWord(text), localAgentConsent(), claudeFound(),
                inAppCanAnswer(), config.assistantActionsInProcess, workspaceOpen(), aboutEvidence, false));
    }

    /** The "No log is open" line's open ended without a log (a cancelled chooser): reported as a fact, nothing more. */
    private void noLogOpenEnded(long request) {
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(request,
                telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.CANCELLED, 0, 0, 0));
    }

    /** Robot re-walk #3: the person's act on the start page's "No log is open" line, reported. */
    private void answerStartNoLog(long request,
                                  telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.NoLogChoice choice) {
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageNoLogAnswered(request,
                choice));
    }

    /**
     * ContinueStartPagePromptEffect (robot re-walk #3): the held question is pressed again as it was asked — its entry and
     * the same words, by reference — acknowledged, with what can answer read now. Outside the dispatch.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result continueStartPrompt(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ContinueStartPagePromptEffect e) {
        SwingUtilities.invokeLater(() -> session().post(
                new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPagePromptSent(++startPageRequest,
                        e.entryId(), e.textRef(), localAgentConsent(), claudeFound(), inAppCanAnswer(),
                        config.assistantActionsInProcess, workspaceOpen(), true, true)));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageEffectStarted(e.opId(),
                e.request(), "continue");
    }

    /**
     * The start page's Copy prompt (r8 F14): the composed draft ONLY — its words; no record context, no glossary, never
     * the REST token. The dialog says so.
     */
    private void copyStartPrompt(String entryId, String text) {
        String words = startPromptCopyText(entryId, text);
        java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                new java.awt.datatransfer.StringSelection(words), null);
        JOptionPane.showMessageDialog(this,
                UiText.inert(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("start.copied")),
                "Copy prompt", JOptionPane.INFORMATION_MESSAGE);
    }

    /** What the start page's Copy prompt copies (r8 F14), composed by the catalogue from pointers and the box alone. */
    String startPromptCopyText(String entryId, String text) {
        var ctx = askContext().build();
        var facts = new telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.StartFacts(ctx.logName(),
                ctx.logIdentity(), ctx.generation(), null, false, null, projectFolderName(), text);
        return telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.copyText(entryId, facts);
    }

    private String projectFolderName() {
        Path root = projectRoot();
        return root == null || root.getFileName() == null ? null : root.getFileName().toString();
    }

    private void openDocsUrl(String url) {
        try {
            java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
        } catch (Exception ignored) {
            status.setText("Could not open the browser for " + url);
        }
    }

    /** PlayDemoJourneyEffect: open the sample project with the journey's log and play it — outside the dispatch. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result playDemoJourney(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PlayDemoJourneyEffect e) {
        SwingUtilities.invokeLater(this::openSampleJourney);
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageEffectStarted(e.opId(), e.request(), "demo");
    }

    /** S1's end: the shipped journey saved under its own name when absent (with its chart), then played. */
    private void finishSampleJourney() {
        if (store == null || !DemoAssets.journeyLog().toString().equals(config.logFile)) return;
        if (telamin.fluxtion.audit.analyser.analyser.config.WalkBin.find(config.walks, DemoJourney.NAME) == null) {
            var parts = DemoJourney.load(DemoAssets.journeyProfile());
            if (parts == null) {
                status.setText("Could not read the DEMO journey from the demo set");
                return;
            }
            if (parts.chart() != null && config.savedGraphs.stream().noneMatch(g -> g.name().equals(parts.chart().name()))) {
                config.savedGraphs.add(parts.chart());
            }
            config.walks.add(parts.walk());
            persistWalks();
        }
        String error = playWalk(DemoJourney.NAME, 0, "start-page demo");
        if (error != null) status.setText("Could not play the DEMO journey: " + error);
    }

    // ---- M74 P2b: propose onboarding (§5.6) — the session decides; the frame observes, asks and performs ---------------

    /**
     * The dispatcher's {@code propose} case, for an admitted hosted call (HTTP thread): the shape passed; the offer is
     * posted as a fact on the session's thread, and the node's answer is what the verb returns. Nothing is applied.
     */
    private telamin.fluxtion.audit.analyser.analyser.llm.ActionResult proposeFromHosted(long generation,
            telamin.fluxtion.audit.analyser.analyser.llm.ProposeShape.Call call) {
        java.util.concurrent.atomic.AtomicReference<telamin.fluxtion.audit.analyser.analyser.llm.ActionResult> out =
                new java.util.concurrent.atomic.AtomicReference<>();
        Runnable r = () -> {
            if (session == null) {
                out.set(telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("unknown verb 'propose'"));
                return;
            }
            long request = ++proposalRequest;
            session().post(proposalFact(request, generation, call, factRefs));
            out.set(proposeAnswer(sessionSnapshot().proposal(), request));
        };
        try {
            if (SwingUtilities.isEventDispatchThread()) r.run();
            else SwingUtilities.invokeAndWait(r);
        } catch (Exception e) {
            return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("propose failed: " + rootMessage(e));
        }
        return out.get();
    }

    /**
     * R6 (spec §4.1): the propose call as a FACT — Claude's kind per item, and its words (the summary, each item's path,
     * class name and reason) by reference into {@code refs}, with digests to compare them by. The session record then
     * holds no model words and no path; the node keeps the references, the review dialog resolves them.
     */
    public static telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalReceived proposalFact(long request, long generation,
            telamin.fluxtion.audit.analyser.analyser.llm.ProposeShape.Call call, telamin.fluxtion.audit.analyser.analyser.session.FactRefs refs) {
        java.util.List<telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalItemFact> items = new java.util.ArrayList<>();
        for (var i : call.items()) {
            items.add(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalItemFact(i.kind(), refs.put(i.path()),
                    telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(i.path()), refs.put(i.className()),
                    telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(i.className()), refs.put(i.reason()), i.tooLong(),
                    i.classNameMalformed(), refs.put(i.starter()),
                    telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(i.starter()),
                    refs.put(i.artifact()), refs.put(i.group()), refs.put(i.basePackage()), i.namesMalformed()));
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalReceived(request, generation, refs.put(call.summary()), items);
    }

    /** The verb's reply from the node's answer: the offer's id and each item's state, and that nothing was applied. */
    static telamin.fluxtion.audit.analyser.analyser.llm.ActionResult proposeAnswer(
            telamin.fluxtion.audit.analyser.analyser.session.ProposalState p, long request) {
        var a = p.answers().get(request);
        if (a == null) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("propose: no answer");
        if (!a.accepted()) return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error(a.refusal());
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("proposalId", a.proposalId());
        java.util.List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (var i : p.items()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", i.id());
            m.put("kind", i.kind());
            m.put("state", i.state() == telamin.fluxtion.audit.analyser.analyser.session.ProposalState.ItemState.CHECKING
                    ? "pending" : i.state().name().toLowerCase(java.util.Locale.ROOT));
            if (!i.why().isBlank()) m.put("why", i.why());
            items.add(m);
        }
        payload.put("items", items);
        payload.put("next", "the person reviews each item in the analyser; call analyser_context to see outcomes — "
                + "nothing has been applied");
        return telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.ok("propose", "proposal", payload);
    }

    /** PreviewProposalEffect: §5.6 step 5 — the analyser's own read-only checks, off the event thread. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result previewProposal(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.PreviewProposalEffect e) {
        Path dir = localAgentDirectory();
        // R6: the effect names Claude's words by reference; they are resolved here, where the analyser checks them
        java.util.List<ProposalPreview.Item> items = new java.util.ArrayList<>();
        for (var i : e.items()) {
            items.add(new ProposalPreview.Item(i.itemId(), i.kind(), factRefs.get(i.pathRef()), factRefs.get(i.classNameRef())));
        }
        long dirRef = dir == null ? 0 : factRefs.put(dir.toString());
        String dirShown = dir == null ? null : telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(dir.toString());
        Background.run(() -> ProposalPreview.check(dir, items, fqn -> sourceService.sourceForFqn(fqn).isPresent()),
                checked -> {
                    for (var c : checked) session().post(c.withProposal(e.proposalId()));
                    boolean exists = dir != null && Files.exists(
                            telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(dir));
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalPreviewDone(
                            e.proposalId(), dirRef, dirShown, exists));
                },
                err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalPreviewDone(
                        e.proposalId(), dirRef, dirShown, false)));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalEffectStarted(e.opId(),
                e.proposalId(), "preview");
    }

    /**
     * ApplyProposalItemEffect: §5.6 step 6 — ONE item through the person's own path for its kind, with person origin,
     * outside the dispatch; its outcome is a fact, and the node asks for the next.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result applyProposalItem(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ApplyProposalItemEffect e) {
        SwingUtilities.invokeLater(() -> {
            String[] outcome = applyProposalItemNow(e.item(), factRefs.get(e.setupDirRef()));
            // R6: the analyser's own words, with any absolute path it named shown as …/name
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalItemApplied(0L,
                    e.proposalId(), e.item().itemId(), outcome[0],
                    telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(outcome[1])));
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalEffectStarted(e.opId(),
                e.proposalId(), "apply:" + e.item().itemId());
    }

    /** The person's path per kind (one home each); {outcome, why}. */
    private String[] applyProposalItemNow(telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ProposalItemRef item,
                                          String setupDir) {
        try {
            Path base = setupDir == null ? null : Path.of(setupDir);
            String itemPath = factRefs.get(item.pathRef());
            String itemClass = factRefs.get(item.classNameRef());
            // review S3: re-checked NOW against the set-up folder's real path — a link swapped in since the preview must not
            // carry the apply outside it — and the REAL path is what is applied and stored
            Path at = null;
            if (!"createProject".equals(item.kind()) && !("processor".equals(item.kind()) && itemPath == null)) {
                var checked = ProposalPreview.atApply(base, itemPath);
                if (checked.refusal() != null) return new String[]{"REFUSED", checked.refusal()};
                at = checked.real();
            }
            switch (item.kind()) {
                case "createProject" -> {
                    // M73's person path: an EMPTY project in the set-up folder — one write, never overwriting
                    Path root = CreateProjectObservation.realDir(base);
                    var offer = NewProjectDiscovery.discover(root);
                    var request = new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CreateRequest(
                            CreateProjectObservation.facts(root, offer, config),
                            telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CreateSelection.empty());
                    boolean ok = requestProject(telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(root),
                            telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.CREATE, "proposal", true, request)
                            && sessionCreated != null;
                    return ok ? new String[]{"APPLIED", ""} : new String[]{"FAILED",
                            sessionProblem == null ? "the project was not created" : sessionProblem};
                }
                case "sourceRoot" -> {
                    String refused = addSourceRootAsPerson(at);
                    return refused == null ? new String[]{"APPLIED", ""} : new String[]{"REFUSED", refused};
                }
                case "processor" -> {
                    String fqn = itemClass != null ? itemClass : ProposalPreview.fqnOf(at);
                    if (fqn == null) return new String[]{"REFUSED", "the processor's class name could not be read"};
                    var r = actionControl.selectProcessor(fqn);      // the Project panel's own processor choice
                    refreshProjectPanel();
                    return r.ok() ? new String[]{"APPLIED", ""} : new String[]{"REFUSED", r.error()};
                }
                case "runbook" -> {
                    Path root = projectRoot();
                    if (root == null || at == null) return new String[]{"REFUSED", "there is no project to add it to"};
                    var refused = PointerDialog.addRunbookPointer(config, root, at);
                    if (refused.isPresent()) return new String[]{"REFUSED", refused.get()};
                    onProfileEdited();
                    return new String[]{"APPLIED", ""};
                }
                case "graphml" -> {
                    openGraphml(at.toString());
                    return new String[]{"APPLIED", ""};
                }
                case "logToOpen" -> {
                    openFile(at);                                    // Open log…'s path: a person's open
                    return new String[]{"APPLIED", ""};
                }
                default -> {
                    return new String[]{"REFUSED", "unknown kind"};
                }
            }
        } catch (RuntimeException ex) {
            return new String[]{"FAILED", rootMessage(ex)};
        }
    }

    /**
     * Settings ▸ Sources' add, as a person's act the review confirmed (a proposal's sourceRoot row, a starter's design
     * folder): the root, then the profile save the dialog performs. P5: never the home folder or a credential folder.
     * Null when added (or already there), else why not.
     */
    private String addSourceRootAsPerson(Path at) {
        if (at == null || !Files.isDirectory(at)) return "not a directory";
        var tier1 = telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.tier1(at,
                telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.home());
        if (tier1 != null) return telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.words(tier1, at);
        String canonical = at.toString();                   // the caller passes the real path (review S3)
        if (!config.sourceRoots.contains(canonical)) config.sourceRoots.add(canonical);
        onConfigChanged();
        inferAndPopulateSource();
        return null;
    }

    /** CheckProposalOutcomeEffect: §5.6 step 8 — the analyser's own verdicts after the last item. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result checkProposal(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.CheckProposalOutcomeEffect e) {
        var snap = sessionSnapshot();
        if (snap.pending()) {
            // review N-a: an item's open is still loading — the pairing now is the OLD one; the node asks again later
            String p = telamin.fluxtion.audit.analyser.analyser.session.node.OnboardingProposal.PENDING;
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalChecked(e.opId(),
                    e.proposalId(), p, p);
        }
        // the graph–log fit IS the pairing comparison here (GraphPairing); fit is UNKNOWN unless both are open
        var pairing = snap.publishedPairing();
        String verdict = pairing == null ? "UNKNOWN" : pairing.auditLabel();
        String fit = !snap.graphOpen() || !snap.logOpen() ? "UNKNOWN" : verdict;
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalChecked(e.opId(),
                e.proposalId(), verdict, fit);
    }

    /** The banner's Review…: the review dialog, rendering the node's state; Apply chosen posts the person's answers. */
    private void reviewProposal(String proposalId) {
        var p = sessionSnapshot().proposal();
        if (!proposalId.equals(p.id())) return;
        // Option 2: a starter row renders starterProject's state; its Choose… reports the person's folder as a fact
        var starterItem = p.items().stream().filter(i -> "starter".equals(i.kind())).findFirst().orElse(null);
        ProposalReviewDialog.StarterControls starter = starterItem == null ? null : new ProposalReviewDialog.StarterControls() {
            @Override public ProposalReviewDialog.StarterRow row() {
                return starterRow(starterItem.id());
            }

            @Override public void choose(String itemId) {
                chooseStarterFolder(proposalId, itemId);
            }
        };
        var answer = ProposalReviewDialog.show(SwingUtilities.getWindowAncestor(localAgentPanel), p, factRefs::get,
                starter);
        if (answer == null) return;                 // closed: nothing answered, the banner stays
        // scorecard R5: every row's answer, Yes and No, as its own fact — then Apply chosen
        for (var row : answer.rows().entrySet()) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalItemAnswered(
                    proposalId, row.getKey(), row.getValue()));
        }
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProposalApplyRequested(
                proposalId, answer.yes(), answer.createProject()));
    }

    /**
     * §5.6 step 1 (S2 toward Claude Code): the person's chooser for the set-up folder, the folder checks as for Start;
     * the choice is a fact for localAgentSession, then the flow's end for the start page.
     */
    private void chooseSetupDirectory(long request) {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Set up a project with Claude — choose your code's folder");
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentSetupDirectoryChosen(
                    request, 0, null, null));
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(request,
                    telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.CANCELLED, 0, 0, 0));
            return;
        }
        Path dir = fc.getSelectedFile().toPath();
        String real = realPathOf(dir);
        var verdict = telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentConsents.setupVerdict(
                Path.of(real), Path.of(System.getProperty("user.home")),
                telamin.fluxtion.audit.analyser.bundle.EvidenceBundle::isWorkingCopy);
        // R6: the folder by reference and as …/name — no absolute path in the session record
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentSetupDirectoryChosen(
                request, factRefs.put(real), telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(real), verdict));
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(request,
                verdict == telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FolderVerdict.OK
                        ? telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.DONE
                        : telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.REFUSED, 0, 0, 0));
        // the consent the next Start is judged under now names the set-up folder
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentConsentChanged(
                localAgentConsent()));
    }

    // ---- Option 2: a project from a starter template (Java-authoring first: owner, 2026-11-07) — starterProject decides,
    // these perform ----------------------------------------------------------------------------------------------------

    private <T> long starterPut(java.util.Map<Long, T> store, T value) {
        long ref = starterRefNext++;
        store.put(ref, value);
        while (store.size() > 16) store.remove(store.keySet().iterator().next());
        return ref;
    }

    private telamin.fluxtion.audit.analyser.analyser.template.Starters.Entry starterEntry(long entriesRef, String digest) {
        return StarterContext.byDigest(starterCatalogues.get(entriesRef), digest);
    }

    /**
     * The ONE catalogue read (ReadStarterCatalogueEffect, and the start page's S4/S7 flow): the catalogue and each entry's
     * template file, off the event thread, reported as {@code StarterCatalogueObserved} — what {@code context.starters}
     * renders. {@code then} gets the entries (null when unreachable).
     */
    private void readStarterCatalogue(long request,
            java.util.function.Consumer<java.util.List<telamin.fluxtion.audit.analyser.analyser.template.Starters.Entry>> then) {
        StarterSource source = starterSource;
        Background.run(() -> {
            var selection = source.catalogue();
            java.util.List<telamin.fluxtion.audit.analyser.analyser.template.Starters.Entry> read = new java.util.ArrayList<>();
            for (var e : selection.entries()) {
                TemplateClient.Template t;
                try {
                    t = source.template(e);
                } catch (RuntimeException unreadable) {
                    t = null;                                   // the entry stays listed; its authoring is not known
                }
                read.add(telamin.fluxtion.audit.analyser.analyser.template.Starters.of(e, t));
            }
            // owner, 2026-11-07: every list the analyser shows — the picker, the start page's names, context.starters —
            // in ONE order: the Java-authoring starter first, the other recommended ones next, then the rest
            return telamin.fluxtion.audit.analyser.analyser.template.Starters.ordered(read);
        }, entries -> {
            long ref = starterPut(starterCatalogues, entries);
            java.util.List<telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterFacts> facts =
                    new java.util.ArrayList<>();
            for (var x : entries) {
                facts.add(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterFacts(
                        telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(x.id()), x.authoring(),
                        x.host(), x.mode(), x.keyNeed(), x.recommended()));
            }
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterCatalogueObserved(
                    request, true, ref, facts));
            if (then != null) then.accept(entries);
        }, err -> {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterCatalogueObserved(
                    request, false, 0, java.util.List.of()));
            if (then != null) then.accept(null);
        });
    }

    /** ChooseStarterEffect: the menu's picker over what was read; the choice is a fact. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result chooseStarter(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ChooseStarterEffect e) {
        SwingUtilities.invokeLater(() -> {
            var entries = starterCatalogues.get(e.entriesRef());
            TemplateCatalogue.Entry chosen = null;
            if (entries != null) {
                // the order read (Starters.ordered), kept: re-sorting by the catalogue alone could disagree with it
                var selection = TemplateCatalogue.selection(entries.stream()
                        .map(telamin.fluxtion.audit.analyser.analyser.template.Starters.Entry::catalogue).toList());
                chosen = TemplateProjectDialog.chooseTemplate(this, selection);
            }
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterChosen(e.request(),
                    chosen == null ? null : telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(
                            telamin.fluxtion.audit.analyser.analyser.template.Starters.idOf(chosen))));
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "choose");
    }

    /** ReadStarterDefaultsEffect: the template file, off the event thread. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result readStarterDefaults(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ReadStarterDefaultsEffect e) {
        var entry = starterEntry(e.entriesRef(), e.idDigest());
        StarterSource source = starterSource;
        Background.run(() -> {
            if (entry == null) throw new IllegalStateException("the starter is no longer in the catalogue the analyser read");
            return source.template(entry.catalogue());
        }, t -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterDefaultsObserved(
                0L, e.request(), true, starterPut(starterTemplates, t), t.authoring(), null)),
                err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterDefaultsObserved(
                        0L, e.request(), false, 0, null,
                        telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(rootMessage(err)))));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "defaults");
    }

    /** ConfigureStarterEffect: the menu's own form (names, folder, the guide links); the answer is a fact. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result configureStarter(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfigureStarterEffect e) {
        SwingUtilities.invokeLater(() -> {
            var entry = starterEntry(e.entriesRef(), e.idDigest());
            var template = starterTemplates.get(e.defaultsRef());
            TemplateProjectDialog.Choice choice = entry == null || template == null ? null
                    : TemplateProjectDialog.chooseDestination(this, entry.catalogue(), template.defaults());
            if (choice == null) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterConfigured(
                        e.request(), false, 0, 0, null, false));
                return;
            }
            String dir = choice.destination().toAbsolutePath().normalize().toString();
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterConfigured(e.request(),
                    true, starterPut(starterDownloads, choice.download()), factRefs.put(dir),
                    telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(dir), choice.referenceGuide()));
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "configure");
    }

    /** The review row's Choose…: the person's folder (never Claude's), reported as a fact; the row renders the check. */
    private void chooseStarterFolder(String proposalId, String itemId) {
        Path chosen = starterFolderChooser.get();
        String dir = chosen == null ? null : chosen.toString();
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterDestinationChosen(
                proposalId, itemId, dir == null ? 0 : factRefs.put(dir),
                dir == null ? null : telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(dir)));
    }

    /** The default chooser: an existing empty folder, or a new folder's name typed in it. Null when cancelled. */
    private Path chooseStarterFolderDialog() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Choose the new project's folder — empty, or a new name");
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setCurrentDirectory(new File(System.getProperty("user.home")));
        if (fc.showDialog(SwingUtilities.getWindowAncestor(localAgentPanel), "Choose") != JFileChooser.APPROVE_OPTION) return null;
        return fc.getSelectedFile().toPath();
    }

    /** ObserveStarterDirectoryEffect: what the folder is, observed now (it answers at once, so the row renders it). */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result observeStarterDirectory(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ObserveStarterDirectoryEffect e) {
        String text = factRefs.get(e.dirRef());
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterDirectoryObserved(e.opId(),
                e.request(), e.dirRef(), e.dirShown(), starterDirectoryVerdict(text == null ? null : Path.of(text)));
    }

    /** The folder's verdict word (see {@code StarterDirectoryObserved}); links resolved, nothing written. */
    static String starterDirectoryVerdict(Path dir) {
        if (dir == null || !dir.isAbsolute()) return "NOT_ABSOLUTE";
        Path at = dir.normalize();
        try {
            if (Files.exists(at)) {
                if (!Files.isDirectory(at)) return "NOT_A_DIRECTORY";
                Path real = at.toRealPath();
                if (telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.tier1(real,
                        telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.home()) != null) return "SECRET_FOLDER";
                try (var list = Files.list(real)) {
                    return list.findAny().isPresent() ? "NOT_EMPTY" : "EMPTY";
                }
            }
            Path parent = at.getParent();
            if (parent == null || !Files.isDirectory(parent)) return "NO_PARENT";
            Path real = parent.toRealPath().resolve(at.getFileName().toString());
            if (telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.tier1(real,
                    telamin.fluxtion.audit.analyser.analyser.config.SourceRootPolicy.home()) != null) return "SECRET_FOLDER";
            return "ABSENT";
        } catch (java.io.IOException ex) {
            return "NO_PARENT";
        }
    }

    /** The starter row, RENDERED from starterProject's state and the catalogue the analyser read. */
    private ProposalReviewDialog.StarterRow starterRow(String itemId) {
        var st = sessionSnapshot().starter();
        var entry = starterEntry(st.entriesRef(), st.idDigest());
        String facts = entry == null ? "" : telamin.fluxtion.audit.analyser.analyser.template.Starters.facts(
                entry.authoring(), entry.host(), entry.mode(), entry.keyNeed());
        return new ProposalReviewDialog.StarterRow(itemId, entry == null ? "(not in the catalogue read)" : entry.name(),
                facts, st.dirShown(), st.dirWords(), "READY".equals(st.phase()) && st.destinationReady(),
                starterSource.origin());
    }

    /**
     * DownloadStarterEffect — after the person's Apply (or the menu's Download and open) and never before: the scaffold
     * from the configured HTTPS origin, unpacked through the template archive's containment checks. Nothing is built or
     * run. With the menu's guide box ticked, the reference guide is added (never over a shipped one).
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result downloadStarter(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.DownloadStarterEffect e) {
        long request = e.request();
        TemplateClient.Download download;
        Path target;
        try {
            var entry = starterEntry(e.entriesRef(), e.idDigest());
            if (entry == null) throw new IllegalStateException("the starter is no longer in the catalogue the analyser read");
            download = e.namesRef() != 0 ? starterDownloads.get(e.namesRef()) : null;
            if (download == null) {
                var t = starterTemplates.get(e.defaultsRef());
                if (t == null) throw new IllegalStateException("the starter's defaults are no longer held");
                download = new TemplateClient.Download(entry.catalogue(),
                        orDefault(factRefs.get(e.artifactRef()), t.defaults().artifact()),
                        orDefault(factRefs.get(e.groupRef()), t.defaults().group()),
                        orDefault(factRefs.get(e.basePackageRef()), t.defaults().basePackage()));
            }
            String dir = factRefs.get(e.dirRef());
            if (dir == null) throw new IllegalStateException("the chosen folder is no longer held");
            target = Path.of(dir);
            // observed again now: a folder that filled up (or became a link) since it was chosen is refused
            String verdict = starterDirectoryVerdict(target);
            if (!verdict.equals("ABSENT") && !verdict.equals("EMPTY")) {
                throw new IllegalStateException("the chosen folder can no longer receive it (" + verdict + ")");
            }
        } catch (RuntimeException ex) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterInstallFailed(request,
                    telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(rootMessage(ex))));
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), request, "download");
        }
        StarterSource source = starterSource;
        TemplateClient.Download request0 = download;
        boolean guide = e.referenceGuide();
        status.setText("Downloading and checking " + download.template().name() + "…");
        java.util.concurrent.atomic.AtomicBoolean answered = new java.util.concurrent.atomic.AtomicBoolean();
        TemplateProjectDialog.Progress progress = TemplateProjectDialog.showProgress(this,
                "Downloading and safely unpacking " + download.template().name() + "…", () -> {
                    if (answered.compareAndSet(false, true)) {
                        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterInstallFailed(
                                request, "the download was cancelled"));
                    }
                });
        progress.attach(Background.run(() -> {
            byte[] zip = source.download(request0);
            try {
                return templateArchive.install(zip, target, request0.template().keyNeed());
            } catch (java.io.IOException ex) {
                throw new TemplateClient.Failure("could not install the starter: " + ex.getMessage(), ex);
            }
        }, installed -> {
            progress.finish();
            if (!answered.compareAndSet(false, true)) return;
            if (guide) {
                try {
                    ReferenceSet.create(installed.projectRoot(), NewProjectDiscovery.detectKind(installed.projectRoot()));
                } catch (java.io.IOException ignored) {
                    // the guide is an addition: its failure never undoes the starter
                }
            }
            String root = installed.projectRoot().toString();
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterInstalled(request,
                    factRefs.put(root), telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(root),
                    installed.profile() != null, starterPut(starterCommands, installed.commands())));
        }, err -> {
            progress.finish();
            if (!answered.compareAndSet(false, true)) return;
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterInstallFailed(request,
                    telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(rootMessage(err))));
        }));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), request, "download");
    }

    private static String orDefault(String given, String fallback) {
        return given == null || given.isBlank() ? fallback : given.strip();
    }

    /** VendorSkillsEffect: the jar's pinned skills into {@code .claude/skills}, never overwriting, off the event thread. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result vendorSkills(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.VendorSkillsEffect e) {
        String root = factRefs.get(e.rootRef());
        // the starter's first-run record, as the node named it (0: none, so add-a-node keeps its marker)
        var firstRun = e.commandsRef() == 0 ? null : starterCommands.get(e.commandsRef());
        var record = firstRun == null ? null
                : new telamin.fluxtion.audit.analyser.analyser.template.StarterSkills.FirstRun(firstRun, e.keyNeed());
        Background.run(() -> {
            if (root == null) throw new IllegalStateException("the project folder is no longer held");
            return new telamin.fluxtion.audit.analyser.analyser.template.StarterSkills().vendor(Path.of(root), e.authoring(),
                    e.host(), record);
        }, r -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.SkillsVendored(
                e.request(), r.written(), r.kept(), r.digests(), r.refusal() == null ? null
                : telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(r.refusal()))),
                err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.SkillsVendored(
                        e.request(), java.util.List.of(), java.util.List.of(), java.util.List.of(),
                        telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(rootMessage(err)))));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "skills");
    }

    /** RunDiscoveryEffect: day-two discovery in the new project — M73's offer, observed, with its digest. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result runStarterDiscovery(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RunDiscoveryEffect e) {
        String root = factRefs.get(e.rootRef());
        Background.run(() -> {
            if (root == null) throw new IllegalStateException("the project folder is no longer held");
            return NewProjectDiscovery.discover(Path.of(root));
        }, offer -> {
            Path dir = Path.of(root);
            var observed = CreateProjectObservation.offer(offer, dir);
            boolean profile = Files.exists(telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(dir));
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterDiscoveryObserved(
                    e.request(), observed.digest(), starterPut(starterOffers, offer), profile,
                    offer.sourceRoots().size(), offer.skills().candidates().size(), offer.graphs().candidates().size()));
        }, err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterInstallFailed(
                e.request(), telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(rootMessage(err)))));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "discovery");
    }

    /**
     * ReviewStarterProjectEffect: the ONE combined review, every row at No except the design folder's when the node
     * says so; the answers are a fact.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result reviewStarterProject(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ReviewStarterProjectEffect e) {
        SwingUtilities.invokeLater(() -> {
            String root = factRefs.get(e.rootRef());
            var offer = starterOffers.get(e.offerRef());
            if (root == null || offer == null) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterReviewAnswered(
                        e.request(), false, java.util.List.of(), java.util.List.of(), 0, null));
                return;
            }
            Path dir = Path.of(root);
            java.util.List<String> declared = new java.util.ArrayList<>();
            String processor = null;
            int runbooks = 0;
            if (e.profilePresent()) {
                java.util.Properties profile = new java.util.Properties();
                try (var in = Files.newBufferedReader(telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(dir))) {
                    profile.load(in);
                } catch (java.io.IOException | IllegalArgumentException unreadable) {
                    // shown as declaring nothing; opening it is still the project's own load, which says why it fails
                }
                int n = parseCount(profile.getProperty("sourceRoot.count"));
                for (int i = 0; i < n; i++) {
                    String r = profile.getProperty("sourceRoot." + i);
                    if (r != null) declared.add(r);
                }
                processor = profile.getProperty("selectedEventProcessor");
                runbooks = parseCount(profile.getProperty("runbook.count"));
            }
            java.util.List<String[]> skills = new java.util.ArrayList<>();
            for (var c : offer.skills().candidates()) skills.add(new String[]{c.path(), c.name()});
            java.util.List<String> graphs = new java.util.ArrayList<>();
            for (var g : offer.graphs().candidates()) graphs.add(offer.root().relativize(g.file()).toString());
            var data = new StarterReviewDialog.Data(
                    telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(root), e.profilePresent(), declared,
                    processor, runbooks, offer.sourceRoots().stream().map(p -> {
                        String rel = offer.root().relativize(p).toString().replace('\\', '/');
                        return rel.isEmpty() ? "." : rel;
                    }).toList(), skills, graphs, e.vendored(), starterDesignRoot(dir, declared, offer),
                    e.designDefaultYes());
            var answer = starterReviewAsk.apply(data);
            if (answer == null) answer = StarterReviewDialog.Answer.CLOSED;
            long graphRef = answer.graph() == null ? 0 : factRefs.put(dir.resolve(answer.graph()).normalize().toString());
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterReviewAnswered(
                    e.request(), answer.open(), answer.roots(), answer.skills(), graphRef,
                    CreateProjectObservation.offer(offer, dir).digest(), answer.designRoot()));
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "review");
    }

    /**
     * The Spring design's folder, relative to the project, when no root the review can put in force covers it (the
     * profile's declared roots, or discovery's) — so the design can be read only after this row's Yes. Null otherwise.
     */
    static String starterDesignRoot(Path dir, java.util.List<String> declared, NewProjectDiscovery.Offer offer) {
        Path design = starterDesignFile(dir);
        if (design == null) return null;
        Path folder = design.getParent();
        try {
            Path real = dir.toRealPath();
            java.util.List<Path> roots = new java.util.ArrayList<>();
            for (String r : declared) roots.add(real.resolve(r).normalize());
            if (declared.isEmpty() && offer != null) roots.addAll(offer.sourceRoots());
            for (Path r : roots) if (folder.startsWith(r)) return null;
            return real.relativize(folder).toString().replace('\\', '/');
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    private static int parseCount(String s) {
        try {
            return s == null ? 0 : Math.max(0, Math.min(1000, Integer.parseInt(s.strip())));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * OpenStarterProjectEffect: the person's own path — the starter's profile with OpenProjectRequested{EXPLICIT_SWITCH},
     * or M73's create with the review's selection — outside the dispatch; then the graph chosen; then what the machine
     * now says about Claude Code (its folder is the project's), so localAgentSession can offer its restart there.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result openStarterProject(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenStarterProjectEffect e) {
        SwingUtilities.invokeLater(() -> {
            // Enforce the NODE's revocation before entering the shared request funnel. A rejected late request
            // there would still be observed by unrelated request handlers (assistant turn, bundle, reopen offer).
            if (!session().processor().starterProject.permitsProjectOpen(e.request())) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterProjectOpened(
                        e.request(), false, "the starter continuation was cancelled"));
                return;
            }
            String root = factRefs.get(e.rootRef());
            boolean ok;
            String why = null;
            if (root == null) {
                ok = false;
                why = "the project folder is no longer held";
            } else {
                Path dir = CreateProjectObservation.realDir(Path.of(root));
                Path profile = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(dir);
                if (e.profilePresent()) {
                    ok = requestProject(profile, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.EXPLICIT_SWITCH,
                            "starter", true, null, e.request());
                } else {
                    var offer = starterOffers.get(e.offerRef());
                    var request = new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.CreateRequest(
                            CreateProjectObservation.facts(dir, offer, config), e.selection());
                    ok = requestProject(profile, telamin.fluxtion.audit.analyser.analyser.session.TransitionKind.CREATE,
                            "starter", true, request, e.request()) && sessionCreated != null;
                }
                if (!ok) why = sessionProblem == null ? "the project did not open" : sessionProblem;
                // the review's Yes: the design's folder through the person's own Sources add, so the design can open now
                String designFolder = ok && e.designRoot() ? starterDesignRoot(dir, java.util.List.of(), null) : null;
                if (designFolder != null) {
                    String refused = addSourceRootAsPerson(dir.resolve(designFolder));
                    if (refused != null) status.setText("The design's folder was not added: " + refused);
                }
                String graph = factRefs.get(e.graphRef());
                if (ok && graph != null) openGraphml(graph);
            }
            if (localAgentAdapter != null) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentConsentChanged(
                        localAgentConsent()));
            }
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterProjectOpened(
                    e.request(), ok, why == null ? null : telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(why)));
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "open");
    }

    /** OpenStarterDesignEffect: the project's Spring design (M66) through the person's Design open, at once. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result openStarterDesign(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenStarterDesignEffect e) {
        String root = factRefs.get(e.rootRef());
        // On the EDT openDesign returns only a loading acknowledgement. Run its blocking adapter off the EDT so
        // the fact describes the read/display result, not the existence of a file or acceptance of a request.
        Background.run(() -> {
            Path design = root == null ? null : starterDesignFile(Path.of(root));
            return design == null ? telamin.fluxtion.audit.analyser.analyser.llm.ActionResult.error("the starter has no Spring design")
                    : ((AppControlAdapter) actionControl).openDesign(design.toString(), new StarterDesignGuard(e.request()));
        }, result -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterDesignOpened(
                e.request(), result.ok(), result.ok() ? null
                : telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(result.error()))),
                error -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterDesignOpened(
                        e.request(), false, telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(rootMessage(error)))));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "design");
    }

    /**
     * The starter's Spring design: the file its {@code fluxtion-authoring.json} names ({@code xml}), inside the project,
     * else the first {@code .xml} under {@code src/main/fluxtion}; null for a starter that has none.
     */
    static Path starterDesignFile(Path root) {
        try {
            Path real = root.toRealPath();
            Path manifest = real.resolve("fluxtion-authoring.json");
            if (Files.isRegularFile(manifest, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(manifest) < 1_000_000) {
                Object parsed = telamin.fluxtion.audit.analyser.analyser.llm.Json.parse(Files.readString(manifest));
                if (parsed instanceof Map<?, ?> m && m.get("xml") instanceof String xml) {
                    Path p = real.resolve(xml).normalize();
                    if (p.startsWith(real) && Files.isRegularFile(p) && p.toRealPath().startsWith(real)) return p;
                }
            }
            Path designs = real.resolve("src/main/fluxtion");
            if (Files.isDirectory(designs)) {
                try (var walk = Files.walk(designs, 4)) {
                    return walk.filter(p -> p.toString().endsWith(".xml") && Files.isRegularFile(p)).sorted().findFirst()
                            .orElse(null);
                }
            }
        } catch (java.io.IOException | RuntimeException unreadable) {
            return null;
        }
        return null;
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result observeProjectOutputs(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ObserveProjectOutputsEffect e) {
        Path root = projectRoot();
        boolean matches = project.activeFile() != null && e.profilePath() != null
                && project.activeFile().toAbsolutePath().normalize().equals(Path.of(e.profilePath()).toAbsolutePath().normalize());
        long rootRef = 0;
        java.util.List<Long> dirs = new java.util.ArrayList<>();
        if (matches && root != null) {
            try {
                root = root.toRealPath(); rootRef = factRefs.put(root.toString());
                for (var environment : config.environments) if (environment.logDir() != null) {
                    Path dir = telamin.fluxtion.audit.analyser.analyser.config.Runbooks.resolve(root, environment.logDir());
                    if (dir != null) dirs.add(factRefs.put(dir.toString()));
                }
            } catch (java.io.IOException | RuntimeException unavailable) { rootRef = 0; }
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputsBasisObserved(
                e.opId(), e.watch(), e.projectGeneration(), rootRef, !matches || projectRootIsAnalyserOwned(), dirs);
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result watchProjectOutputs(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.WatchProjectOutputsEffect e) {
        if (projectOutputsTimer != null) projectOutputsTimer.stop();
        projectOutputsTimerWatch = e.watch(); projectOutputRefs.clear();
        String rootText = factRefs.get(e.rootRef());
        java.util.List<Path> dirs = e.logDirs().stream().map(factRefs::get).filter(java.util.Objects::nonNull).map(Path::of).toList();
        if (rootText != null) {
            Path root = Path.of(rootText);
            boolean[] scanning = {false};
            javax.swing.Timer timer = new javax.swing.Timer(e.pollMillis(), event -> {
                if (!session().processor().projectOutputs.permitsWatch(e.watch(), e.projectGeneration())) {
                    ((javax.swing.Timer) event.getSource()).stop(); return;
                }
                if (scanning[0]) return;
                scanning[0] = true;
                Path current = logLocalPath == null ? null : Path.of(logLocalPath);
                Background.run(() -> telamin.fluxtion.audit.analyser.analyser.project.ProjectOutputScanner.scan(root, dirs, current), scan -> {
                    scanning[0] = false;
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputsScanned(
                            e.watch(), e.projectGeneration(), System.currentTimeMillis(),
                            scan.files().stream().map(this::outputObservation).toList(), scan.complete(), e.basis()));
                }, failure -> {
                    scanning[0] = false;
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputsScanned(
                            e.watch(), e.projectGeneration(), System.currentTimeMillis(), java.util.List.of(), false, e.basis()));
                });
            });
            timer.setInitialDelay(0); timer.start(); projectOutputsTimer = timer;
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputsEffectStarted(e.opId(), e.watch(), "watch");
    }

    private telamin.fluxtion.audit.analyser.analyser.session.ProjectOutputsState.File outputObservation(
            telamin.fluxtion.audit.analyser.analyser.project.ProjectOutputScanner.Observed observation) {
        String path = observation.realPath().toString();
        Long ref = projectOutputRefs.get(path);
        if (ref == null || factRefs.get(ref) == null) {
            ref = factRefs.put(path); projectOutputRefs.put(path, ref);
            while (projectOutputRefs.size() > 256) projectOutputRefs.remove(projectOutputRefs.keySet().iterator().next());
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.ProjectOutputsState.File(observation.kind(), ref,
                telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(path),
                telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(path), observation.revision(),
                observation.logicalPath() == null ? null
                        : telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(observation.logicalPath()),
                observation.buildCopy());
    }

    private boolean outputStillMatches(telamin.fluxtion.audit.analyser.analyser.session.ProjectOutputsState.File expected) {
        if (expected == null || projectRoot() == null) return false;
        String path = factRefs.get(expected.pathRef());
        var now = path == null ? null : telamin.fluxtion.audit.analyser.analyser.project.ProjectOutputScanner.observeMetadata(
                Path.of(path), expected.kind(), projectRoot());
        // Metadata only: this runs on the EDT, and the scan already tied this metadata to its content digest (§3.5.1).
        return now != null && expected.pathKey().equals(telamin.fluxtion.audit.analyser.analyser.session.LocalAgentPosture.digest(now.realPath().toString()))
                && expected.revision().size() == now.revision().size()
                && expected.revision().modifiedNanos() == now.revision().modifiedNanos()
                && java.util.Objects.equals(expected.revision().fileKeyDigest(), now.revision().fileKeyDigest());
    }

    private OpenRequest.OutputOrigin hostedOutputOrigin(String path,
            telamin.fluxtion.audit.analyser.analyser.session.ProjectOutputsState.Kind kind) {
        var origin = ActionExecutor.hostedOpenOrigin();
        if (origin == null || origin.ticket() == 0 || projectRoot() == null
                || !session().processor().projectOutputs.permitsWatch(origin.watch(), origin.projectGeneration())) return null;
        try {
            var file = telamin.fluxtion.audit.analyser.analyser.project.ProjectOutputScanner.observe(Path.of(path), kind, projectRoot());
            return file == null ? null : new OpenRequest.OutputOrigin(origin.watch(), origin.projectGeneration(), 0,
                    origin.generation(), origin.ticket(), outputObservation(file));
        } catch (RuntimeException unavailable) { return null; }
    }

    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result openProjectOutput(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OpenProjectOutputEffect e) {
        SwingUtilities.invokeLater(() -> {
            if (!session().processor().projectOutputs.permitsOpen(e.watch(), e.offer(), e.projectGeneration())
                    || !outputStillMatches(e.file()) || e.graph() != null && !outputStillMatches(e.graph())) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputOpenObserved(
                        e.opId(), e.watch(), e.offer(), false, "SUPERSEDED")); return;
            }
            String path = factRefs.get(e.file().pathRef());
            if (e.file().kind() == telamin.fluxtion.audit.analyser.analyser.session.ProjectOutputsState.Kind.GRAPHML) {
                var result = actionControl.openGraphml(path);
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputOpenObserved(
                        e.opId(), e.watch(), e.offer(), result.ok(), result.ok() ? null : "OPEN_FAILED"));
            } else {
                var origin = new OpenRequest.OutputOrigin(e.watch(), e.projectGeneration(), e.offer(), 0, 0, e.file());
                requestOpenLog(path, null, new OpenRequest(false, null, OpenRequest.Launch.NONE, null, origin));
                if (e.graph() != null) actionControl.openGraphml(factRefs.get(e.graph().pathRef()));
            }
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectOutputsEffectStarted(e.opId(), e.watch(), "open");
    }

    /**
     * ArmStarterDraftEffect: the POINTER-ONLY draft for Claude Code — the project's folder name and the starter's id
     * (AskCatalogue.composeStarter) — placed, and Start armed by localAgentSession; nothing is sent until Send.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result armStarterDraft(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ArmStarterDraftEffect e) {
        if (!session().processor().starterProject.permitsDesign(e.request()))
            return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "draft:stale");
        String root = factRefs.get(e.rootRef());
        var entry = starterEntry(e.entriesRef(), e.idDigest());
        if (root != null && entry != null) {
            Path name = Path.of(root).getFileName();
            var d = telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.composeStarter(
                    name == null ? root : name.toString(), entry.id(), entry.authoring());
            long ref = localAgentStore.add(
                    telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentTranscript.Kind.USER, d.text());
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentDraftComposed(
                    ref, d.questionId(), null, 0, localAgentConsent(), "starter project"));
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "draft");
    }

    /** ShowStarterCommandsEffect: the menu's ending — the starter's own first-run commands, to copy, never run. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result showStarterCommands(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowStarterCommandsEffect e) {
        String root = factRefs.get(e.rootRef());
        var commands = starterCommands.get(e.commandsRef());
        if (root != null) {
            SwingUtilities.invokeLater(() -> TemplateProjectDialog.showCommands(this, Path.of(root),
                    commands == null ? java.util.List.of() : commands));
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StarterEffectStarted(e.opId(), e.request(), "commands");
    }

    // ---- M74 P2b: a project switch while Claude Code runs (the simplified Move) ---------------------------------------

    /** PR #171 review: the questions effects queue are shown one at a time, never one over another. */
    final ModalSequence modals = new ModalSequence();

    static final String SWITCH_STOP = "Stop, and get Start ready in the new project";
    static final String SWITCH_KEEP = "Keep it running here";
    static final String SWITCH_CANCEL = "Cancel";

    /** OfferLocalAgentSwitchEffect: the person's own switch was held; ask, outside the dispatch, and report the choice. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result offerLocalAgentSwitch(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.OfferLocalAgentSwitchEffect e) {
        modals.later(() -> {
            var choice = LocalAgentSwitchDialog.ask(this, e.currentName(), e.targetName());
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentSwitchChosen(
                    e.request(), choice));
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentEffectStarted(e.opId(), 0,
                "offerSwitch");
    }

    // ---- M74 P2b: a prompt pack's example entry -----------------------------------------------------------------------

    /** The entry's own Download button: the person's act, as a fact; the node decides every step from here. */
    private void downloadExample(int entryIndex) {
        long ref = sessionSnapshot().startPage().packRef();
        var pack = ref == 0 ? null : promptPacks.get(ref);
        if (pack == null || entryIndex < 0 || entryIndex >= pack.entries().size()) return;
        var entry = pack.entries().get(entryIndex);
        if (!entry.isExample()) return;
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleDownloadRequested(
                ++exampleRequest, ref, entryIndex, entry.example()));
    }

    /** ConfirmExampleDownloadEffect: the confirmation, outside the dispatch; the answer and the folder are a fact. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result confirmExample(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ConfirmExampleDownloadEffect e) {
        SwingUtilities.invokeLater(() -> {
            Path target;
            try {
                Path suggested = Path.of(System.getProperty("user.home"), e.source().repo() + "-" + e.source().shortCommit());
                target = exampleConfirm.ask(e.source(), e.thirdParty(), suggested);
            } catch (RuntimeException ex) {
                // review S7: a confirmation that throws still answers, or the node would wait in CONFIRMING for ever
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleDownloadConfirmed(
                        e.request(), true, 0, null, "CONFIRM_FAILED"));
                return;
            }
            if (target == null) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleDownloadConfirmed(
                        e.request(), false, 0, null, null));
                return;
            }
            // review PR #150 R6: the folder is judged AS TYPED — a relative name is refused (NOT_ABSOLUTE), never resolved
            // against the analyser's working directory, a place the person never saw
            Path abs = target.toAbsolutePath().normalize();
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleDownloadConfirmed(
                    e.request(), true, factRefs.put(abs.toString()),
                    telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(abs.toString()),
                    ExampleDownloadDialog.targetProblem(target.isAbsolute() ? target.normalize() : target)));
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleEffectStarted(e.opId(), e.request(), "confirm");
    }

    /** FetchExampleEffect: https, allowed hosts, pinned commit, capped — off the event thread; its digest is a fact. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result fetchExample(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.FetchExampleEffect e) {
        var parsed = telamin.fluxtion.audit.analyser.analyser.assistant.ExampleSource.parse(e.url(), null);
        var client = exampleClient;
        Background.run(() -> client.fetch(parsed.source(), e.maxBytes()), fetched -> {
            if (fetched.ok()) {
                long ref = exampleBytesRef.incrementAndGet();
                exampleBytes.put(ref, fetched.bytes());
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleFetched(
                        e.request(), true, ref, fetched.sha256(), fetched.bytes().length, null));
            } else {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleFetched(
                        e.request(), false, 0, null, 0,
                        telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(fetched.failure())));
            }
        }, err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleFetched(
                e.request(), false, 0, null, 0,
                telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(rootMessage(err)))));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleEffectStarted(e.opId(), e.request(), "fetch");
    }

    /** StartExampleClockEffect (review S7): a timer, nothing more — the node decides whether the deadline still matters. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result startExampleClock(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.StartExampleClockEffect e) {
        javax.swing.Timer t = new javax.swing.Timer((int) Math.min(Integer.MAX_VALUE, e.deadlineMs()), ev ->
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleDeadlinePassed(
                        e.request(), e.phase())));
        t.setRepeats(false);
        t.start();
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleEffectStarted(e.opId(),
                e.request(), "clock:" + e.phase());
    }

    /** UnpackExampleEffect: TemplateArchive's containment checks and caps, no executable bits — nothing built or run. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result unpackExample(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.UnpackExampleEffect e) {
        byte[] bytes = exampleBytes.get(e.bytesRef());
        String targetText = factRefs.get(e.targetRef());
        Path target = targetText == null ? null : Path.of(targetText);
        Background.run(() -> {
            if (bytes == null) throw new IllegalStateException("the downloaded archive is no longer held");
            if (target == null) throw new IllegalStateException("the chosen folder is no longer held");
            try {
                return telamin.fluxtion.audit.analyser.analyser.template.TemplateArchive.forExamples().install(bytes, target);
            } catch (java.io.IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
        }, installed -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleUnpacked(
                e.request(), true, factRefs.put(installed.projectRoot().toString()),
                telamin.fluxtion.audit.analyser.analyser.session.FactWords.shown(installed.projectRoot().toString()), null,
                installed.runnable())),
                err -> session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleUnpacked(
                        e.request(), false, 0, null,
                        telamin.fluxtion.audit.analyser.analyser.session.FactWords.withoutPaths(rootMessage(err)))));
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ExampleEffectStarted(e.opId(), e.request(), "unpack");
    }

    /** RunStartPageFlowEffect: the person's own flow — outside the dispatch, because it opens a chooser. */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result runStartPageFlow(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.RunStartPageFlowEffect e) {
        long request = e.request();
        switch (e.entryId()) {
            case "S2" -> SwingUtilities.invokeLater(() -> {
                if (sessionSnapshot().startPage().route() != telamin.fluxtion.audit.analyser.analyser.session.StartPageState.Route.NO_AI) {
                    status.setText(telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.text("S2.inAppWhy"));
                }
                chooseAndCreateProject();
            });
            case telamin.fluxtion.audit.analyser.analyser.session.node.StartPagePrompt.SETUP_FLOW ->
                    SwingUtilities.invokeLater(() -> chooseSetupDirectory(request));
            case "S3" -> SwingUtilities.invokeLater(() -> startPageBundleFlow(request));
            case "S4" -> {
                // r8 F10: the catalogue is fetched HERE, at the button, once — never on choose. Option 2: by the ONE
                // catalogue read, which also reports what it read to starterProject (so context.starters holds it)
                readStarterCatalogue(0, entries -> {
                    // owner, 2026-11-07: the names the draft offers are the picker's — recommended only unless ticked
                    long ref = entries == null ? 0 : startPageWord(String.join("\n",
                            telamin.fluxtion.audit.analyser.analyser.template.Starters.shown(entries,
                                            StarterListPreference.showAll()).stream()
                                    .map(telamin.fluxtion.audit.analyser.analyser.template.Starters.Entry::name).toList()));
                    session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(
                            request, telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.DONE, 0, 0, ref));
                });
            }
            case "S5" -> SwingUtilities.invokeLater(() -> startPageLogFlow(request));
            // the learning pathway: the sample DEMO project opens, and the lesson is drafted once its log has landed
            case "S8" -> SwingUtilities.invokeLater(() -> startPageTeachFlow(request));
            case telamin.fluxtion.audit.analyser.analyser.session.node.StartPagePrompt.TEACH_TOUR_FLOW ->
                    SwingUtilities.invokeLater(() -> openSampleProject(true));
            // robot re-walk #3: the "No log is open" line's opens — the question continues once a log has opened
            // an open that ends without a log is reported, so the line offers its actions again (the node decides)
            case telamin.fluxtion.audit.analyser.analyser.session.node.StartPageNoLogHint.SAMPLE_FLOW ->
                    SwingUtilities.invokeLater(() -> {
                        if (!openSampleProject(false, false)) noLogOpenEnded(request);
                    });
            case telamin.fluxtion.audit.analyser.analyser.session.node.StartPageNoLogHint.LOG_FLOW ->
                    SwingUtilities.invokeLater(() -> {
                        if (!chooseLogFile()) noLogOpenEnded(request);
                    });
            default -> { }
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageEffectStarted(e.opId(), request,
                "flow:" + e.entryId());
    }

    /**
     * S3 (r8 F3): the person's chooser, then the EXISTING verification. A bundle that does not verify is not opened and
     * nothing is written — Close only; a verified one opens through the existing path, with no extra question.
     */
    private void startPageBundleFlow(long request) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Open an evidence bundle someone sent you");
        chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Evidence bundles (*.fexp)", "fexp"));
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(request,
                    telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.CANCELLED, 0, 0, 0));
            return;
        }
        Path bundle = chooser.getSelectedFile().toPath();
        String refusal;
        try {
            var v = telamin.fluxtion.audit.analyser.bundle.EvidenceBundle.verify(bundle);
            refusal = v.ok() ? null : v.refusal();
        } catch (java.io.IOException ex) {
            refusal = "it could not be read (" + ex.getMessage() + ")";
        }
        if (refusal != null) {
            // r8 F3: the refusal stands — Close only, nothing written, nothing opened
            JOptionPane.showMessageDialog(this, UiText.inert("This bundle did not verify: " + refusal + ". It was not opened."),
                    "Open an evidence bundle", JOptionPane.WARNING_MESSAGE);
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(request,
                    telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.REFUSED, 0, 0, 0));
            return;
        }
        startFlowRequest = request;
        startFlowEntry = "S3";
        startFlowGeneration = sessionSnapshot().logGeneration();
        startFlowBundle = bundle.getFileName() == null ? bundle.toString() : bundle.getFileName().toString();
        loadExperiment(bundle);
    }

    /** S5: with no log open, the person's chooser and load first; the draft comes when the log has landed. */
    private void startPageLogFlow(long request) {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Choose the audit log to explain");
        if (config.logFile != null && !S3Source.isS3(config.logFile)) {
            fc.setCurrentDirectory(new File(config.logFile).getParentFile());
        }
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(request,
                    telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.CANCELLED, 0, 0, 0));
            return;
        }
        startFlowRequest = request;
        startFlowEntry = "S5";
        startFlowGeneration = sessionSnapshot().logGeneration();
        startFlowBundle = null;
        openFile(fc.getSelectedFile().toPath());
    }

    /** S8: the sample DEMO project opens; the draft comes when its log has landed (or nothing, if it did not open). */
    private void startPageTeachFlow(long request) {
        startFlowRequest = request;
        startFlowEntry = "S8";
        startFlowGeneration = sessionSnapshot().logGeneration();
        startFlowBundle = null;
        if (!openSampleProject(false, false)) {
            startFlowRequest = 0;
            session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(request,
                    telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.CANCELLED, 0, 0, 0));
        }
    }

    /** A flow's end, observed from the snapshot: a NEW log generation has landed (and, for S3, from the bundle). */
    private void checkStartFlow(telamin.fluxtion.audit.analyser.analyser.session.SessionSnapshot next) {
        if (startFlowRequest == 0 || next.pending() || !next.logOpen() || next.logGeneration() == startFlowGeneration) return;
        if ("S3".equals(startFlowEntry) && !next.bundle().fromBundle()) return;
        long request = startFlowRequest;
        long bundleRef = startFlowBundle == null ? 0 : startPageWord(startFlowBundle);
        startFlowRequest = 0;
        if ("S5".equals(startFlowEntry)) selectSideTab("Summary");
        session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageFlowDone(request,
                telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.FlowOutcome.DONE, next.logGeneration(),
                bundleRef, 0));
    }

    /**
     * ShowStartPageFallbackEffect: with nothing to answer, the entry's no-AI buttons. On the start page they render from
     * the node's state; over a workspace (a flow opened something), a small window offers the same buttons.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result showStartPageFallback(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ShowStartPageFallbackEffect e) {
        String entry = e.entryId();
        SwingUtilities.invokeLater(() -> {
            if (startPanel != null && startPanel.isShowing()) return;
            StartFallbackWindow.show(this, entry, startPanel.promptHost());
        });
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageEffectStarted(e.opId(), e.request(),
                "fallback:" + entry);
    }

    /**
     * ComposeStartPageDraftEffect: the draft composed AFTER its flow (r8 F9) by the catalogue, from the flow's results
     * and the person's box; the mode chosen when the node said the button chose it; the assistant popped out when no
     * workspace is open (OD-74.21); then the composed draft reported, for the node to place and arm.
     */
    private telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.Result composeStartPageDraft(
            telamin.fluxtion.audit.analyser.analyser.session.SessionEffects.ComposeStartPageDraftEffect e) {
        var ctx = askContext().build();
        String text = startPageWordText(e.textRef());
        String bundle = startPageWordText(e.bundleNameRef());
        String names = startPageWordText(e.templateNamesRef());
        long generation = e.logGeneration() != 0 ? e.logGeneration() : ctx.generation();
        var facts = new telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.StartFacts(ctx.logName(),
                ctx.logIdentity(), generation, bundle, bundle != null,
                names == null ? null : java.util.List.of(names.split("\n")), projectFolderName(), text);
        telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.Draft d;
        d = "NONE".equals(e.entryId()) ? telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.composeFreeText(facts)
                : telamin.fluxtion.audit.analyser.analyser.assistant.AskCatalogue.composeStart(e.entryId(), facts);
        if (d != null) {
            if (e.chooseMode()) {
                rememberMode(e.target());
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantModeChosen(
                        e.target(), "start page"));
            }
            if (e.popOut()) {
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantHostRequested(
                        false, "start page"));
            } else {
                syncRecordsCard();                       // over a workspace: return to it; the prime reveals the tab
            }
            String origin = "start page " + e.entryId();
            if (e.target() == telamin.fluxtion.audit.analyser.analyser.session.AssistantMode.LOCAL_AGENT) {
                long ref = localAgentStore.add(
                        telamin.fluxtion.audit.analyser.analyser.assistant.localagent.LocalAgentTranscript.Kind.USER, d.text());
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.LocalAgentDraftComposed(
                        ref, d.questionId(), d.logIdentity(), d.generation(), localAgentConsent(), origin));
            } else {
                long ref = assistantTranscript.add(
                        telamin.fluxtion.audit.analyser.analyser.assistant.AssistantTranscript.Kind.USER, d.text());
                session().post(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.AssistantDraftComposed(
                        ref, d.questionId(), d.logIdentity(), d.generation(), origin));
            }
            if (startPanel != null) startPanel.promptSent();
        }
        return new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.StartPageEffectStarted(e.opId(), e.request(),
                "compose:" + e.entryId());
    }
}
