package com.copybot.engine.pipeline;

import com.copybot.resources.ResourcesEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The own out patterns of a run (spec own-out-pattern) whose fixed root is inside an input root, or contains it, with
 * "allAfter" (spec delete-source-by-age §6): the refusal of the pipeline's outPatterns cannot see them, they are in the
 * state file. The cleanup keeps the files that have such a pattern and every source under such a root: the copies
 * would be listed by the next run, old and behind the cursor. Built by {@link PipelineChecks#ownPatternRoots}.
 */
public final class OwnPatternRoots {

    /** No own pattern writes inside an input. */
    public static final OwnPatternRoots NONE = new OwnPatternRoots(Map.of());

    /** The fixed root of an own pattern, and the input it overlaps, as shown. */
    record Root(SourceCleanupChecks.Place place, String input) {
    }

    private final Map<String, Root> inside;

    OwnPatternRoots(Map<String, Root> inside) {
        this.inside = Map.copyOf(inside);
    }

    /** Whether this own pattern writes inside an input (or above it). */
    public boolean isInsideInput(String pattern) {
        return pattern != null && inside.containsKey(pattern);
    }

    /**
     * Whether this source location ({@code CleanupRules.location}) is under the fixed root of one of these own
     * patterns: possibly a copy, never deleted.
     */
    public boolean covers(String location) {
        for (Root root : inside.values()) {
            if (root.place().holds(location)) {
                return true;
            }
        }
        return false;
    }

    /** One warning per own pattern written inside an input, empty when there is none. */
    public List<String> warnings() {
        List<String> warnings = new ArrayList<>();
        inside.forEach((pattern, root) -> warnings.add(ResourcesEngine.getString(
                "sourcecleanup.all-after.own-pattern-inside-input", pattern, root.input())));
        warnings.sort(null);
        return warnings;
    }
}
