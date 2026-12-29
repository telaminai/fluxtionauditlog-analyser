package telamin.fluxtion.audit.analyser.analyser.llm;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class AssistantDisclosureTest {
    @Test void evenFailedOrFinishedRecoveryDoesNotEchoUnopenedInputsOrErrors() {
        for (String state : new String[]{"offered", "unavailable", "finished", "dismissed"}) {
            var privateState = Map.<String,Object>of("state", state, "generation", 4L, "available", false,
                    "inputs", "DEMO-previous-project", "checks", "DEMO-previous-log",
                    "capturedBy", "DEMO-other-identity", "message", "Cannot read DEMO-private-path",
                    "futureDetail", "DEMO-private-note");
            var publicState = AssistantDisclosure.restoration(privateState);
            assertEquals(state, publicState.get("state"));
            assertEquals(4L, publicState.get("generation"));
            assertFalse(publicState.toString().contains("DEMO-"));
            assertTrue(privateState.containsKey("inputs"), "the human's offer is unchanged");
        }
    }
    @Test void partialRefusalsAreReportedWithoutInputNamesOrErrorDetails() {
        var checks = java.util.List.of(
                Map.of("path", "DEMO-private-log", "status", "unchanged"),
                Map.of("path", "DEMO-private-design", "status", "content changed"),
                Map.of("path", "DEMO-private-graph", "status", "Cannot read DEMO-private-folder"));
        var shown = AssistantDisclosure.restoration(Map.of("state", "finished", "checks", checks));
        assertEquals(java.util.List.of(Map.of("status", "unchanged"), Map.of("status", "content changed"),
                Map.of("status", "unavailable")), shown.get("checks"));
        assertFalse(shown.toString().contains("DEMO-private"));
    }

}
