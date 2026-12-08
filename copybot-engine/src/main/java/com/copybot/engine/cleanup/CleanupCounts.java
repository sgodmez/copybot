package com.copybot.engine.cleanup;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the source cleanup did at the end of a run (spec delete-source-by-age §8).
 *
 * @param copiedDeleted the sources deleted by "copiedAfter"
 * @param allDeleted    the sources deleted by "allAfter"
 * @param failed        the deletions that failed (kept, tried again next run)
 */
public record CleanupCounts(int copiedDeleted, int allDeleted, int failed) {

    public static final CleanupCounts NONE = new CleanupCounts(0, 0, 0);

    /** The counters as the run report's outputs give them to the end-of-run actions, always in this order. */
    public Map<String, String> outputs() {
        Map<String, String> outputs = new LinkedHashMap<>();
        outputs.put("sourceCleanup.copiedDeleted", String.valueOf(copiedDeleted));
        outputs.put("sourceCleanup.allDeleted", String.valueOf(allDeleted));
        outputs.put("sourceCleanup.failed", String.valueOf(failed));
        return Collections.unmodifiableMap(outputs);
    }
}
