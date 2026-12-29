package telamin.fluxtion.audit.analyser.analyser.spi.binary;

import com.telamin.fluxtion.runtime.audit.BinaryLogWriter;
import com.telamin.fluxtion.runtime.audit.EventLogManager;
import com.telamin.fluxtion.runtime.audit.EventLogControlEvent.LogLevel;
import com.telamin.fluxtion.runtime.audit.conformance.FlxaConformanceCorpus;
import com.telamin.fluxtion.runtime.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import telamin.fluxtion.audit.analyser.analyser.spi.SpiLogStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Released writer bytes, through the real reader, parser and tokenizer. No compiler or model. */
class ReleasedAuditCompatibilityTest {
    @Test
    void f27FailureIsARecordFactAndDoesNotLeakToTheNextRecord(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("DEMO-failed.flxa");
        Files.write(file, FlxaConformanceCorpus.committed("f27-failed-cycle"));
        var store = SpiLogStore.open(new BinaryAuditReader(), file);
        assertEquals(2, store.size());
        assertTrue(store.record(0).rawText().contains("  failed: true\n"),
                "B41: the wire failure must be a record fact, not only a node value");
        assertTrue(store.record(0).rawText().contains("  failure: java.lang.IllegalStateException\n"));
        assertFalse(store.record(0).rawText().contains("#tag10:"));
        assertFalse(store.record(0).rawText().contains("not written"), "exception messages are never logged");
        assertFalse(store.record(1).rawText().contains("  failed:"), "failure state resets for each record");
        assertEquals(2.5, store.record(1).nodeLogs().get(0).last("price").numeric().orElseThrow());
    }

    @Test
    void consecutiveCallsOnOneNodeKeepTheirMethodsAndOrder(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("DEMO-two-calls.flxa");
        Clock clock = new Clock(); clock.init();
        try (var out = Files.newOutputStream(file); var writer = new BinaryLogWriter(out)) {
            var manager = new EventLogManager(writer).binaryRecord(true).tracingOn(LogLevel.INFO);
            manager.clock = clock; manager.init();
            Object node = new Object(); manager.nodeRegistered(node, "DEMO");
            Object event = new Object(); manager.eventReceived(event);
            manager.nodeInvoked(node, "DEMO", "onEvent", "OnEventHandler", event);
            manager.nodeInvoked(node, "DEMO", "afterEvent", "AfterEvent", event);
            manager.processingComplete();
        }
        var store = SpiLogStore.open(new BinaryAuditReader(), file);
        assertEquals(1, store.size());
        var calls = store.record(0).nodeLogs();
        assertEquals(2, calls.size(), "B41: a second wire TRACE starts a distinct invocation");
        assertEquals(List.of("onEvent", "afterEvent"), calls.stream().map(n -> n.last("method").rawValue()).toList());
        assertEquals(List.of("OnEventHandler", "AfterEvent"), calls.stream().map(n -> n.last("annotation").rawValue()).toList());
        assertTrue(calls.stream().allMatch(n -> n.traced() && n.instanceId().equals("DEMO")));
    }
    @Test
    void oldRuntimeCallsKeepTheSameDistinctInvocationBoundaries(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("DEMO-old-two-calls.flxa");
        try (var bytes = getClass().getResourceAsStream("/audit-legacy-1.1.0/two-calls.flxa")) {
            assertNotNull(bytes);
            Files.copy(bytes, file);
        }
        var store = SpiLogStore.open(new BinaryAuditReader(), file);
        assertEquals(1, store.size());
        var calls = store.record(0).nodeLogs();
        assertEquals(2, calls.size(), "old TRACE boundaries also denote separate invocations");
        assertEquals(List.of("onEvent", "afterEvent"), calls.stream().map(n -> n.last("method").rawValue()).toList());
        assertTrue(calls.stream().allMatch(n -> n.traced() && n.instanceId().equals("DEMO")));
    }

}
