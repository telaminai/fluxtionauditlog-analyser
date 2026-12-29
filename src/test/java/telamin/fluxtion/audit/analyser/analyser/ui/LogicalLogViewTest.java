package telamin.fluxtion.audit.analyser.analyser.ui;

import telamin.fluxtion.audit.analyser.analyser.model.LogRecord;
import telamin.fluxtion.audit.analyser.analyser.parse.HeapLogStore;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Logical node-log view (M22.12). Only the <b>layout</b> is tested — colouring is Swing and headless
 * CI cannot see it — but layout is the part that matters beyond looks: the block offsets are what map a
 * click back to a node and what the step cursor highlights, so an off-by-one here sends the user to the
 * wrong source file rather than merely looking wrong.
 */
class LogicalLogViewTest {

    private static List<LogRecord> fixture(String name) throws IOException {
        try (InputStream in = LogicalLogViewTest.class.getResourceAsStream("/topology/" + name)) {
            assertNotNull(in, name + " missing");
            HeapLogStore store = new HeapLogStore(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            List<LogRecord> out = new ArrayList<>();
            for (int i = 0; i < store.size(); i++) out.add(store.record(i));
            return out;
        }
    }

    private static List<LogRecord> parse(String yaml) {
        HeapLogStore store = new HeapLogStore(yaml);
        List<LogRecord> out = new ArrayList<>();
        for (int i = 0; i < store.size(); i++) out.add(store.record(i));
        return out;
    }

    @Test
    void releasedBinaryFailureIsVisibleInTheLogicalView(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("DEMO-failed.flxa");
        java.nio.file.Files.write(file,
                com.telamin.fluxtion.runtime.audit.conformance.FlxaConformanceCorpus.committed("f27-failed-cycle"));
        var store = telamin.fluxtion.audit.analyser.analyser.spi.SpiLogStore.open(
                new telamin.fluxtion.audit.analyser.analyser.spi.binary.BinaryAuditReader(), file);
        var layout = LogicalLogView.layout(List.of(store.record(0), store.record(1)));
        String failed = layout.text().substring(0, layout.recordStarts().get(1));
        String next = layout.text().substring(layout.recordStarts().get(1));
        assertTrue(failed.contains("  failed: true\n  failure: java.lang.IllegalStateException\n"),
                "B41: a failed event must show its exception class on the Logical tab too");
        assertFalse(next.contains("failed:"), "the next record has no failure claim");
        assertFalse(next.contains("IllegalStateException"));
    }

    @Test
    void failureMetadataIsLiteralAndAbsenceDoesNotClaimSuccess() {
        var explicit = LogRecord.builder().event("DEMO").failed(false)
                .failure("<html>DEMO\nother").build();
        String text = LogicalLogView.layout(List.of(explicit)).text();
        assertTrue(text.contains("  failed: false\n"));
        assertTrue(text.contains("\\n"), "foreign line breaks are escaped, not a forged node row");
        assertFalse(text.contains("\nother"));
        String unknown = LogicalLogView.layout(List.of(LogRecord.builder().event("DEMO").build())).text();
        assertFalse(unknown.contains("failed:"));
        assertFalse(unknown.contains("success"));
    }

    @Test
    void everyNodeGetsABlockAndEveryValueItsOwnLine() throws IOException {
        List<LogRecord> records = fixture("demo-quote-audit.yaml");
        LogicalLogView.Layout layout = LogicalLogView.layout(records);

        int nodeLogs = records.stream().mapToInt(r -> r.nodeLogs().size()).sum();
        assertEquals(nodeLogs, layout.blocks().size(), "one block per nodeLogs row, repeats included");
        assertEquals(records.size(), layout.recordStarts().size());

        // the raw form puts a node's whole state on one line; the logical form breaks it out
        assertTrue(layout.text().contains("  priceListener\n      symbol: DEMO-A\n      mid: "),
                "values sit under the node that logged them:\n" + layout.text().substring(0, 200));
    }

    @Test
    void aBlockCoversItsOwnValuesAndNotTheNextNodes() {
        LogicalLogView.Layout layout = LogicalLogView.layout(parse("""
                ---
                eventLogRecord:
                    logTime: 1
                    event: E
                    nodeLogs:
                        - alpha: { a: 1, b: 2}
                        - beta: { c: 3}
                """));
        assertEquals(2, layout.blocks().size());
        LogicalLogView.Block alpha = layout.blocks().get(0);
        LogicalLogView.Block beta = layout.blocks().get(1);

        assertEquals("alpha", layout.blockAt(alpha.start()).instanceId());
        assertEquals("alpha", layout.blockAt(alpha.end() - 1).instanceId(),
                "the last value line still belongs to alpha");
        assertEquals("beta", layout.blockAt(beta.start()).instanceId());
        assertEquals(alpha.end(), beta.start(), "blocks abut — no gap for a click to fall into");
    }

    @Test
    void theHeaderRangeIsJustTheNodeName() {
        LogicalLogView.Layout layout = LogicalLogView.layout(parse("""
                ---
                eventLogRecord:
                    logTime: 1
                    event: E
                    nodeLogs:
                        - alpha: { a: 1}
                """));
        LogicalLogView.Block b = layout.blocks().get(0);
        assertEquals("  alpha", layout.text().substring(b.headerStart(), b.headerEnd()),
                "what the step cursor selects is the node line, not its values");
    }

    @Test
    void aNodeLoggingTwiceGetsTwoBlocksAddressableByOccurrence() {
        LogicalLogView.Layout layout = LogicalLogView.layout(parse("""
                ---
                eventLogRecord:
                    logTime: 1
                    event: E
                    nodeLogs:
                        - worker: { pass: 1}
                        - worker: { pass: 2}
                """));
        assertEquals(2, layout.blocks().size());
        LogicalLogView.Block first = layout.block("worker", 0);
        LogicalLogView.Block second = layout.block("worker", 1);
        assertNotNull(first);
        assertNotNull(second);
        assertNotEquals(first.start(), second.start(),
                "stepping onto the second firing must not highlight the first");
        assertNull(layout.block("worker", 2));
    }

    @Test
    void theMethodComesFromTheTracedKeyWhenThereIsOne() throws IOException {
        // traced records carry method per node — that is the method to open, not a guess from the first key
        LogicalLogView.Layout layout = LogicalLogView.layout(fixture("demo-quote-audit-traced.yaml"));
        assertTrue(layout.blocks().stream().anyMatch(b -> b.method() != null && !b.method().isBlank()));

        LogicalLogView.Layout sparse = LogicalLogView.layout(parse("""
                ---
                eventLogRecord:
                    logTime: 1
                    event: E
                    nodeLogs:
                        - alpha: { method: onThing, thread: main}
                """));
        assertEquals("onThing", sparse.blocks().get(0).method());
    }

    @Test
    void frameworkKeysAreMarkedButNotDropped() {
        // they are the marker that says the record is traced — hiding them would hide the regime
        assertTrue(LogicalLogView.isFrameworkKey("thread"));
        assertTrue(LogicalLogView.isFrameworkKey("method"));
        assertTrue(LogicalLogView.isFrameworkKey("annotation"),
                "Fluxtion 1.1.1 tracing names the dispatching annotation after method; it is framework data");
        assertFalse(LogicalLogView.isFrameworkKey("mid"));

        LogicalLogView.Layout layout = LogicalLogView.layout(parse("""
                ---
                eventLogRecord:
                    logTime: 1
                    event: E
                    nodeLogs:
                        - alpha: { method: onThing, mid: 2.5}
                """));
        assertTrue(layout.text().contains("method: onThing"), "muted, still present");
        assertTrue(layout.text().contains("mid: 2.5"));
    }

    @Test
    void onlyTheLeadingTraceRunIsMuted_aNodesOwnKeySpelledTheSameIsNot() {
        // Review of PR 127: muting by spelling muted a node's own `annotation` (and a lone `thread`).
        LogicalLogView.Layout layout = LogicalLogView.layout(parse("""
                ---
                eventLogRecord:
                    logTime: 1
                    event: E
                    nodeLogs:
                        - reviewer: { thread: main, method: onTrigger, annotation: OnTrigger, annotation: approved}
                        - lone: { annotation: draft, thread: mine}
                """));
        String text = layout.text();
        java.util.function.Function<String, Integer> line = l -> {
            int at = text.indexOf("      " + l + "\n");
            assertTrue(at >= 0, l + " in " + text);
            return at;
        };
        assertTrue(layout.traceLines().contains(line.apply("thread: main")));
        assertTrue(layout.traceLines().contains(line.apply("method: onTrigger")));
        assertTrue(layout.traceLines().contains(line.apply("annotation: OnTrigger")));
        assertFalse(layout.traceLines().contains(line.apply("annotation: approved")), "after the run: the node's own");
        assertFalse(layout.traceLines().contains(line.apply("annotation: draft")), "a lone annotation is business");
        assertFalse(layout.traceLines().contains(line.apply("thread: mine")), "a lone thread is business");
        assertEquals(3, layout.traceLines().size());
        assertEquals("onTrigger", layout.blocks().get(0).method(), "the block opens the traced method, not a later key");
    }

    @Test
    void aWireTraceMarkerMakesPositionAuthoritativeInAnyGrammar() {
        // delta review of PR 127: a traced binary log writes the same run after its TRACE marker, and was left
        // unmuted once muting stopped being by spelling
        String yaml = """
                ---
                eventLogRecord:
                    logTime: 1
                    event: E
                    nodeLogs:
                        - risk: { @invoked: true, thread: main, method: onEvent, value: 7}
                """;
        HeapLogStore store = new HeapLogStore(yaml);
        LogRecord quoted = telamin.fluxtion.audit.analyser.analyser.parse.RecordParser.parse(store.rawText(0),
                store.index().snapshot().offset(0),
                telamin.fluxtion.audit.analyser.analyser.spi.AuditLogReader.TextEncoding.QUOTED_SCALARS);
        assertTrue(quoted.nodeLogs().get(0).traced(), "fixture: the marker is read");
        LogicalLogView.Layout layout = LogicalLogView.layout(List.of(quoted));
        String text = layout.text();
        assertTrue(layout.traceLines().contains(text.indexOf("      method: onEvent")), text);
        assertFalse(layout.traceLines().contains(text.indexOf("      value: 7")), text);
    }

    @Test
    void aCycleWhereNothingLoggedSaysSoRatherThanRenderingBlank() {
        LogicalLogView.Layout layout = LogicalLogView.layout(parse("""
                ---
                eventLogRecord:
                    logTime: 1
                    event: QuietEvent
                """));
        assertTrue(layout.text().contains("no node logged in this cycle"),
                "silence is a finding in this app, not an empty panel");
        assertTrue(layout.blocks().isEmpty());
    }

    @Test
    void anEmptySelectionIsEmptyRatherThanThrowing() {
        LogicalLogView.Layout layout = LogicalLogView.layout(List.of());
        assertEquals("", layout.text());
        assertTrue(layout.blocks().isEmpty());
        assertNull(layout.blockAt(0));
        assertNull(layout.block("anything", 0));
    }

    @Test
    void aMultiLineSignatureStaysInsideItsBlock() {
        // the compiler emits "@Override\npublic void suspendQuoting(String arg0)" — a raw newline would
        // break the indent-driven styling and put a stray line at column 0
        LogicalLogView.Layout layout = LogicalLogView.layout(parse("""
                ---
                eventLogRecord:
                    logTime: 1
                    event: ExportFunctionAuditEvent
                    eventToString: "@Override\\npublic void suspendQuoting(String arg0)"
                    nodeLogs:
                        - quotePublisher: { suspended: true}
                """));
        for (String line : layout.text().split("\n")) {
            if (line.contains("suspendQuoting")) {
                assertTrue(line.startsWith("  "), "continuation lines stay indented: '" + line + "'");
            }
        }
    }

    /** Round 10: keyless evidence is shown by the reader's marker, never as the literal {@code null}. */
    @Test
    void aKeylessEntryIsShownAsTheUnkeyedMarker_notTheWordNull() {
        var record = new LogRecord.Builder().logTime(1L)
                .nodeLogsCount(1)
                .nodeLogsSupplier(() -> List.of(new telamin.fluxtion.audit.analyser.analyser.model.NodeLog("n",
                        List.of(new telamin.fluxtion.audit.analyser.analyser.model.KV(null, "42", false),
                                new telamin.fluxtion.audit.analyser.analyser.model.KV("null", "99", false)),
                        false)))
                .build();
        String text = LogicalLogView.layout(List.of(record)).text();
        assertTrue(text.contains("      @unkeyed: 42\n"), text);
        assertTrue(text.contains("      null: 99\n"), "the business key spelled null keeps its name:\n" + text);
        assertEquals(1, text.split("null: ", -1).length - 1, "only the named entry prints 'null':\n" + text);
    }
}
