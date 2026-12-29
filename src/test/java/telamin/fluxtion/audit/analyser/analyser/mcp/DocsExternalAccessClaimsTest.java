package telamin.fluxtion.audit.analyser.analyser.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import telamin.fluxtion.audit.analyser.analyser.llm.VerbSchemas;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The docs audit's "Fix in M74" list (docs/handoff/docs-audit-2026-10-17.md §4), held statically: what the user guide,
 * the connection and install pages, the evidence-bundle pages, the in-app help and the CHANGELOG tell an external-MCP
 * user must match the code. Every claim here was wrong on the site at once — a switch with four names, 17 tools for 18,
 * four destructive verbs for six, a paraphrased bridge error, a console that "names the endpoint file" — and nothing
 * failed, because the only test of the docs pinned substrings that could not see any of it (rule 8).
 *
 * <p>Witnesses, one per claim: put back "seventeen in all", "Four are marked", "localhost REST transport", the old
 * bridge message ("REST transport disabled"), "click **Explain**" or "two headless commands" — each assertion names the file and the words.
 */
class DocsExternalAccessClaimsTest {

    @Test
    void assistantInstallDoesNotPromiseUnsupportedHostsOrUnconditionalChanges() throws Exception {
        String page = flat(read(SITE.resolve("start/set-up-with-an-assistant.md")));
        for (String wrong : List.of("Any assistant:", "it only reopens the window",
                "nothing is written to your Claude Code MCP configuration",
                "Setup does not edit your shell profile")) {
            assertFalse(page.contains(wrong), wrong);
        }
        for (String boundary : List.of("logs/audit-<processor>.yaml", "untouched export",
                "may refresh", "Installation may also add PATH", "private fields", "ok: true")) {
            assertTrue(page.contains(boundary), boundary);
        }
        assertTrue(page.contains("/plugin install fluxtion-analyser@telamin"));
        assertTrue(page.contains("/reload-plugins --force"));
        assertTrue(page.contains("Manual mode"));
        assertTrue(page.contains("needed for processor generation"));
        assertTrue(page.contains("Plugin declared"));
        assertTrue(page.contains("analyser-setup plan *"));
        assertTrue(page.contains("analyser-setup apply *"));
        assertFalse(page.contains("Shift+Tab"));
        assertFalse(Pattern.compile("`[0-9a-f]{7,40}`").matcher(page).find(), "no private commit IDs in the user guide");
        assertFalse(page.contains("**Timing target:**"));
        assertFalse(page.contains("four setup command approvals plus one native MCP approval"));
        assertFalse(page.contains("did not establish this timing target"));
        int ask = page.indexOf("## 1. Ask");
        int approve = page.indexOf("## 2. Approve");
        int restart = page.indexOf("## 3. Restart once and check");
        int installed = page.indexOf("## What is installed");
        assertTrue(ask >= 0 && ask < approve && approve < restart && restart < installed,
                "Ask, Approve and Restart precede What is installed");
        String restartStep = page.substring(restart, installed);
        assertTrue(restartStep.contains("/exit"), "Restart step names /exit");
        assertTrue(restartStep.contains("claude --continue"), "Restart step names claude --continue");
        assertFalse(page.contains("Publication pending"));
        assertFalse(page.contains("Requires the starter audit-export fix"));
        assertTrue(page.contains("/mcp reconnect plugin:fluxtion-analyser:fluxtion-analyser"));
    }

    @Test
    void mavenRecoveryRequiresExplicitRecoveryHint() throws Exception {
        String page = flat(read(SITE.resolve("start/set-up-with-an-assistant.md")));
        assertTrue(page.contains("only when the result says `recovery: \"maven_login\"`"));
        assertTrue(page.contains("Do not bypass service-switch refusals, environment overrides, CI restrictions or cancellations through Maven"));
        assertFalse(page.contains("or return `usage_error` or `service_error`"));
    }

    static final Path SITE = Path.of("docs/site");
    static final Path SRC = Path.of("src/main/java/telamin/fluxtion/audit/analyser/analyser");

    static String read(Path p) throws IOException {
        return Files.readString(p);
    }

    static String flat(String s) {
        return s.replaceAll("\\s+", " ");
    }

    /** Every page a person reads: the site's Markdown (but not the stamped release notes), the in-app help, the README. */
    static Map<Path, String> pages() throws IOException {
        Map<Path, String> out = new LinkedHashMap<>();
        try (Stream<Path> tree = Files.walk(SITE)) {
            for (Path p : tree.filter(f -> f.toString().endsWith(".md")).sorted().toList()) {
                if (p.endsWith("release-notes.md") || p.toString().contains("/assets/")) continue;
                out.put(p, read(p));
            }
        }
        out.put(Path.of("src/main/resources/help/help.html"), read(Path.of("src/main/resources/help/help.html")));
        out.put(Path.of("README.md"), read(Path.of("README.md")));
        return out;
    }

    static List<String> offenders(String... phrases) throws IOException {
        List<String> found = new ArrayList<>();
        for (var e : pages().entrySet()) {
            String text = flat(e.getValue());
            for (String phrase : phrases) if (text.contains(phrase)) found.add(e.getKey() + ": \"" + phrase + "\"");
        }
        return found;
    }

    @Test
    @DisplayName("★ one name for the REST switch: the code's label, and none of the four old names, on any page")
    void oneSwitchName() throws Exception {
        assertTrue(read(SRC.resolve("ui/ConfigPanel.java")).contains("\"External MCP/REST access (for an AI client on this machine)\""));
        assertTrue(read(SRC.resolve("ui/MainFrame.java")).contains("new JCheckBoxMenuItem(\"External MCP/REST access\")"));
        assertEquals(List.of(), offenders("localhost REST transport", "local transport", "Local MCP / REST",
                "drive the UI over localhost", "Settings ▸ Assistant / LLM", "the REST transport is off"));
        String connect = flat(read(SITE.resolve("connect-an-llm.md")));
        assertTrue(connect.contains("Settings ▸ Assistant ▸ External MCP/REST access (for an AI client on this machine)"));
        assertTrue(connect.contains("AI ▸ External MCP/REST access"));
    }

    @Test
    @DisplayName("★ the tool count and list are VerbSchemas': every verb as analyser_<verb>, propose named hosted-only and never listed")
    void theToolsAreTheVerbs() throws Exception {
        Set<String> verbs = VerbSchemas.all().keySet();
        assertFalse(verbs.contains(VerbSchemas.PROPOSE), "propose is hosted-only");
        for (Path page : List.of(SITE.resolve("connect-an-llm.md"))) {   // the one /mcp listing (docs restructure, phase 2)
            String text = read(page);
            Matcher m = Pattern.compile("connected · (\\d+) tools\\n((?:\\s+analyser_[^\\n]*\\n)+)").matcher(text);
            assertTrue(m.find(), page + ": the /mcp listing");
            assertEquals(verbs.size(), Integer.parseInt(m.group(1)), page + ": the tool count");
            for (String verb : verbs) {
                assertTrue(Pattern.compile("\\banalyser_" + verb + "\\b").matcher(m.group(2)).find(),
                        page + ": the /mcp listing is missing analyser_" + verb);
            }
            assertFalse(m.group(2).contains("analyser_propose"), page + ": propose is never served to an external client");
            assertTrue(text.contains("`propose`"), page + " must say propose exists and is Claude Code in the tab's only");
        }
        assertTrue(flat(read(SITE.resolve("connect-an-llm.md"))).contains("eighteen in all"), "the prose count");
        assertEquals(18, verbs.size(), "the prose says eighteen: change it with the verb set");
        assertEquals(List.of(), offenders("seventeen in all", "17 tools", "17 including"));
        assertTrue(read(Path.of("docs/ONBOARDING.md")).contains("18 — through M69 `walk` and `import`"));
    }

    @Test
    @DisplayName("★ six destructive verbs, each named where the guide lists them; source is read-only")
    void theDestructiveVerbs() throws Exception {
        Set<String> destructive = McpTools.destructiveVerbs();
        assertEquals(6, destructive.size(), "the guide says six: change the words with the set");
        assertTrue(McpTools.READ_ONLY.contains("source"));
        String guide = flat(read(SITE.resolve("reference/verbs.md")));
        int at = guide.indexOf("Six are marked **destructive**");
        assertTrue(at >= 0, "the guide's count of destructive verbs");
        String sentence = guide.substring(at, guide.indexOf("never to an external client", at));
        for (String verb : destructive) assertTrue(sentence.contains("`" + verb + "`"), "the guide's list misses " + verb);
        assertTrue(guide.contains("`context`, `coverage` and `source` are marked read-only"));
        String connect = flat(read(SITE.resolve("connect-an-llm.md")));
        for (String verb : destructive) assertTrue(connect.contains("`" + verb + "`"), "connect-an-llm misses " + verb);
        assertEquals(List.of(), offenders("Four are marked **destructive**"));
    }

    @Test
    @DisplayName("★ the bridge's not-running message is quoted exactly as McpBridge says it")
    void theBridgeErrorIsQuotedVerbatim() throws Exception {
        for (String page : List.of("diagnose/troubleshooting.md")) {   // quoted in full once; elsewhere abridged
            assertTrue(flat(read(SITE.resolve(page))).contains(McpBridge.NOT_RUNNING), page + " must quote: "
                    + McpBridge.NOT_RUNNING);
        }
        assertTrue(McpBridge.NOT_RUNNING.startsWith("analyser not running, or External MCP/REST access is off — turn it on in Settings ▸ Assistant"),
                "the bridge names the switch as Settings does");
        // the message before the fix list's one-name rule, in full and in its short quoted form
        assertEquals(List.of(), offenders("REST transport disabled", "(REST on, no first-run dialog"));
    }

    @Test
    @DisplayName("★ automation reads the token from the endpoint file and checks its pid; the console shows 8 characters")
    void theTokenNote() throws Exception {
        String frame = read(SRC.resolve("ui/MainFrame.java"));
        assertTrue(frame.contains("actionToken.substring(0, Math.min(8, actionToken.length()))"), "the console's hint is 8 characters");
        assertTrue(read(SRC.resolve("net/RestEndpointFile.java")).contains("m.put(\"pid\""));
        for (String page : List.of("install.md", "connect-an-llm.md", "diagnose/rest-automation.md")) {
            String text = flat(read(SITE.resolve(page)));
            assertTrue(text.contains("~/.fluxtion-analyser/rest-endpoint"), page);
            assertTrue(text.contains("first 8 characters"), page + ": the console shows a hint, not the token");
            assertTrue(text.contains("mode 600"), page);
            assertTrue(text.contains("`pid`"), page + ": check pid before trusting the file");
        }
        assertEquals(List.of(), offenders("the console names the endpoint file", "and prints where the endpoint file is"));
    }

    @Test
    @DisplayName("★ external access while Claude Code runs in the tab: the refusals are quoted and the choice named")
    void externalAccessWhileClaudeCodeRuns() throws Exception {
        String connect = flat(read(SITE.resolve("connect-an-llm.md")));
        // the refusals are quoted where a person looks them up, the troubleshooting page (docs restructure, phase 2)
        String trouble = flat(read(SITE.resolve("diagnose/troubleshooting.md")));
        Class<?> server = Class.forName("telamin.fluxtion.audit.analyser.analyser.net.ActionServer");
        for (String name : List.of("EXTERNAL_OFF", "EXTERNAL_CLOSED_FOR_SESSION")) {
            var f = server.getDeclaredField(name);
            f.setAccessible(true);
            String words = (String) f.get(null);
            assertTrue(trouble.contains(words), "diagnose/troubleshooting must quote ActionServer." + name + ": " + words);
        }
        assertTrue(trouble.contains(telamin.fluxtion.audit.analyser.analyser.session.node.ActionListener.CLOSED_FOR_SESSION));
        assertTrue(trouble.contains(telamin.fluxtion.audit.analyser.analyser.session.node.ActionListener.HOSTED_ONLY));
        assertTrue(trouble.contains("## While Claude Code runs in the analyser"));
        assertTrue(connect.contains("(diagnose/troubleshooting.md#while-claude-code-runs-in-the-analyser)"),
                "the connect page points at the quotes");
        assertTrue(connect.contains("Close external access while this session runs"));
        assertTrue(connect.contains("## While Claude Code runs in the analyser"));
        assertTrue(connect.contains("[While Claude Code runs in the analyser](#while-claude-code-runs-in-the-analyser)"),
                "the troubleshooting points at the section");
    }

    @Test
    @DisplayName("★ M77-4 (OD-77.12): Connect an AI client is behind Set up AI ▸ More options…, as the code puts it")
    void whereConnectLives() throws Exception {
        String config = read(SRC.resolve("ui/ConfigPanel.java"));
        assertTrue(config.contains("group(\"Every assistant — the bridge, files and projects\")"));
        assertFalse(config.contains("new JButton(\"Connect an AI client…\")"), "★ no second door in Settings");
        assertFalse(config.contains("McpSetupDialog.show("), "Settings does not open the client dialog");
        assertFalse(read(SRC.resolve("ui/StartPanel.java")).contains("McpSetupDialog"), "nor the start page");
        String frame = read(SRC.resolve("ui/MainFrame.java"));
        assertEquals(1, frame.split("McpSetupDialog\\.show\\(", -1).length - 1,
                "★ one door in the frame: Screen 2b's More options… (OpenClientSetupEffect's performer)");
        assertFalse(frame.contains("new JMenuItem(\"Connect an AI client…\")"), "the AI menu's item is Set up AI…");
        for (String page : List.of("connect-an-llm.md", "faq.md", "diagnose/troubleshooting.md", "diagnose/index.md")) {
            String text = flat(read(SITE.resolve(page)));
            assertTrue(text.contains("AI ▸ Set up AI…"), page);
            assertTrue(text.contains("More options…"), page + " says where the client dialog went");
            assertFalse(text.contains("AI ▸ Connect an AI client…"), page + " names a menu item that is gone");
            assertFalse(text.contains("Every assistant ▸ Connect an AI client…"), page + " names a button that is gone");
        }
    }

    @Test
    @DisplayName("★ Ask, not Explain, wherever a page says what to click — the site, the in-app help and the README")
    void askNotExplain() throws Exception {
        assertEquals(List.of(), offenders("click **Explain**", "*Explain* prompt", "<b>Explain</b>", "Explain with LLM",
                "Toolbar shortcuts are unchanged", "hit **Explain**", "Diff / Explain / Flag", "every *Explain*"));
        assertTrue(read(Path.of("src/main/resources/help/help.html")).contains("<b>Ask</b>"));
    }

    @Test
    @DisplayName("★ bundle capture needs file exchange; the reader has three commands")
    void theBundlePages() throws Exception {
        assertTrue(flat(read(SITE.resolve("evidence-bundles/sending.md"))).contains("refused unless *Allow assistant file exchange* is on"));
        assertTrue(read(SITE.resolve("evidence-bundles/reference.md")).contains("read by three headless commands"));
        assertEquals(List.of(), offenders("two headless commands", "the two commands"));
    }

    @Test
    @DisplayName("★ the CHANGELOG's [Unreleased] describes the shipped header, not the mode selector it replaced")
    void theChangelogReadsCoherently() throws Exception {
        String log = read(Path.of("CHANGELOG.md"));
        // These lines describe what 1.36.0 shipped. Each release stamps [Unreleased] into a new dated section, so a
        // window of "the first versioned section" moves on every release (it broke after 1.36.0 and again after
        // 1.37.0, whose stamp commit CI never runs on). Read from [Unreleased] through the end of the 1.36.0 section,
        // found by name, so later stamps cannot move it.
        int at = log.indexOf("## [Unreleased]");
        int shipped = log.indexOf("\n## [1.36.0]", at + 1);
        assertTrue(shipped > 0, "CHANGELOG has a 1.36.0 section");
        int afterShipped = log.indexOf("\n## [", shipped + 1);
        if (afterShipped < 0) afterShipped = log.length();
        String unreleased = flat(log.substring(at, afterShipped));
        for (String gone : List.of("Choose **Claude Code** at the top of the Assistant tab", "analyser-assistant posture",
                "Or choose directly", "its switch is shown, disabled", "Profile…", "Claude Code · your plan",
                "In-app · API key", "the questions need in-process actions",
                // integration 2026-10-18: M77-4 retired the profile cards before they shipped; the notes say what ships
                "**Assistant: <profile> ▾**", "opens four cards in the panel", "The Safe analysis card's promise",
                "from the profile cards asks", "The profile cards, the assistant's limits line")) {
            assertFalse(unreleased.contains(gone), "CHANGELOG [Unreleased] still says: " + gone);
        }
        assertTrue(unreleased.contains("**Assistant ▾ is a quick switch.**"), "the header control as it ships");
        assertTrue(unreleased.contains("They are set up in **Set up AI…** and switched with the assistant header's mode chip"));
        assertTrue(unreleased.contains("*Turn on External MCP/REST access…*, formerly *Enable local transport…*"));
    }
}
