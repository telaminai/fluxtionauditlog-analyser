package telamin.fluxtion.audit.analyser.analyser.llm;

import java.util.LinkedHashMap;
import java.util.Map;

/** Machine-local recovery history is not evidence the person has opened for the assistant. */
public final class AssistantDisclosure {
    private AssistantDisclosure() { }

    /** Allowlist: errors and future recovery fields can contain private paths or identities too. */
    public static Map<String, Object> restoration(Map<String, Object> recovery) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : new String[]{"state", "generation", "available"}) {
            if (recovery.containsKey(key)) out.put(key, recovery.get(key));
        }
        if (recovery.get("checks") instanceof java.util.List<?> checks) {
            out.put("checks", checks.stream().map(check -> {
                Object status = check instanceof Map<?, ?> row ? row.get("status") : null;
                String shown = "unchanged".equals(status) ? "unchanged"
                        : "content changed".equals(status) ? "content changed" : "unavailable";
                return Map.of("status", shown);
            }).toList());
        }
        out.put("message", "Recovery details stay on the person's start page. Opened inputs appear in context.");
        return out;
    }
}
