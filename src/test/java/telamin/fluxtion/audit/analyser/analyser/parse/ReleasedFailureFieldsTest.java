package telamin.fluxtion.audit.analyser.analyser.parse;

import com.telamin.fluxtion.runtime.audit.EventLogManager;
import com.telamin.fluxtion.runtime.audit.EventLogControlEvent.LogLevel;
import com.telamin.fluxtion.runtime.time.Clock;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ReleasedFailureFieldsTest {
    @Test
    void releasedTextWriterFailureAndHealthyNextEventRemainDistinct() {
        List<String> text = new ArrayList<>();
        var manager = new EventLogManager(r -> text.add(r.toString())).tracingOn(LogLevel.INFO);
        manager.clock = new Clock(); manager.clock.init(); manager.init();
        Object node = new Object(); manager.nodeRegistered(node, "DEMO");
        Object event = new Object(); manager.eventReceived(event);
        manager.nodeInvoked(node, "DEMO", "onEvent", "OnEventHandler", event);
        manager.processingFailed(new IllegalStateException("DEMO private message"));
        manager.eventReceived(event);
        manager.nodeInvoked(node, "DEMO", "onEvent", "OnEventHandler", event);
        manager.processingComplete();
        assertEquals(2, text.size());
        var failed = RecordParser.parse(text.get(0), 0);
        assertEquals(Boolean.TRUE, failed.failed(), "B41: parse the writer's failed field structurally");
        assertEquals("java.lang.IllegalStateException", failed.failure());
        assertFalse(failed.rawText().contains("DEMO private message"));
        var next = RecordParser.parse(text.get(1), 0);
        assertNull(next.failed(), "absence means unknown, not inferred success");
        assertNull(next.failure());
    }

    @Test
    void quotedFailureClassIsDecodedButQuotedBooleanIsNotAClaim() {
        var r = RecordParser.parse("eventLogRecord:\n  textEncoding: QUOTED_SCALARS\n"
                + "  event: DEMO\n  failed: true\n  failure: \"com.acme.Failure\"\n", 0);
        assertEquals(Boolean.TRUE, r.failed());
        assertEquals("com.acme.Failure", r.failure());
        var textBoolean = RecordParser.parse("eventLogRecord:\n  event: DEMO\n  failed: \"true\"\n", 0);
        assertNull(textBoolean.failed());
    }

    @Test
    void legacyAndNodeValuesDoNotInventFailureMetadata() {
        var r = RecordParser.parse("eventLogRecord:\n  event: DEMO\n  nodeLogs:\n"
                + "    - demo: {failed: true, failure: com.acme.Failure}\n", 0);
        assertNull(r.failed()); assertNull(r.failure());
        assertEquals("true", r.nodeLogs().get(0).last("failed").rawValue());
        assertEquals("com.acme.Failure", r.nodeLogs().get(0).last("failure").rawValue());
    }
}
