package com.copybot.engine.pipeline;

import com.copybot.engine.listing.GroupingPresetRegistry;
import com.copybot.exception.CopybotException;
import com.copybot.plugin.api.action.IOutAction;
import com.copybot.resources.ResourcesEngine;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * What a pipeline needs to be prepared (an input step: nothing to list otherwise) and to be executed
 * (an input step, and an output or a process step: analyse steps never do anything with the files).
 * A pipeline without output step but with a process step is valid: the process steps act themselves.
 * Messages are localized.
 */
public final class PipelineChecks {

    private PipelineChecks() {
    }

    /** The reason when the pipeline has no input step (absent or empty), empty otherwise. */
    public static Optional<String> missingInput(PipelineConfig config) {
        return isEmpty(config.inSteps())
                ? Optional.of(ResourcesEngine.getString("pipeline.no-input"))
                : Optional.empty();
    }

    /** The reason when the pipeline has neither output step nor process step, empty otherwise. */
    public static Optional<String> doesNothing(PipelineConfig config) {
        return config.outStep() == null && isEmpty(config.actionSteps())
                ? Optional.of(ResourcesEngine.getString("pipeline.does-nothing"))
                : Optional.empty();
    }

    /** The first reason why the pipeline cannot be executed (no input, then does nothing), empty when it can. */
    public static Optional<String> executionRefusal(PipelineConfig config) {
        return missingInput(config).or(() -> doesNothing(config));
    }

    /** @throws CopybotException pipeline.no-input when the pipeline has no input step */
    public static void requirePreparable(PipelineConfig config) {
        missingInput(config).ifPresent(message -> {
            throw CopybotException.of(message);
        });
    }

    /** @throws CopybotException pipeline.no-input or pipeline.does-nothing */
    public static void requireExecutable(PipelineConfig config) {
        executionRefusal(config).ifPresent(message -> {
            throw CopybotException.of(message);
        });
    }

    /**
     * The reason why the run-end list cannot be used, empty when it can: an entry whose "when" is empty or holds an
     * unknown value (an absent "when" is the default), or whose time limit is negative.
     */
    public static Optional<String> runEndRefusal(PipelineConfig config) {
        int index = 0;
        for (RunEndStepConfig entry : config.runEnd()) {
            index++;
            if (entry.timeoutSeconds() != null && entry.timeoutSeconds() < 0) {
                return Optional.of(ResourcesEngine.getString("run-end.timeout.negative", index, entry.action(),
                        String.valueOf(entry.timeoutSeconds())));
            }
            if (entry.when() == null) {
                continue;
            }
            if (entry.when().isEmpty()) {
                return Optional.of(ResourcesEngine.getString("run-end.when.empty", index, entry.action()));
            }
            for (String value : entry.when()) {
                if (RunEndStepConfig.outcome(value).isEmpty()) {
                    return Optional.of(ResourcesEngine.getString("run-end.when.unknown", index, entry.action(),
                            value));
                }
            }
        }
        return Optional.empty();
    }

    /** The most secondary outputs a pipeline can have (spec secondary-outputs §2). */
    public static final int MAX_SECONDARY_OUTPUTS = 8;

    /**
     * The reason why the secondary outputs cannot be used, empty when they can (or when there are none): more than
     * {@link #MAX_SECONDARY_OUTPUTS}, a missing or empty name, a name used twice (case ignored), a branch without out
     * step. A branch is told by its name, by its rank when it has none. The steps are resolved later, with the
     * expected types ({@link com.copybot.engine.StepResolver#secondary}).
     */
    public static Optional<String> secondaryOutputsRefusal(PipelineConfig config) {
        List<SecondaryOutputConfig> branches = config.secondaryOutputs();
        if (branches.size() > MAX_SECONDARY_OUTPUTS) {
            return Optional.of(ResourcesEngine.getString("secondary.too-many", MAX_SECONDARY_OUTPUTS, branches.size()));
        }
        Set<String> names = new HashSet<>();
        int index = 0;
        for (SecondaryOutputConfig branch : branches) {
            index++;
            if (branch.name() == null || branch.name().isBlank()) {
                return Optional.of(ResourcesEngine.getString("secondary.name.missing", index));
            }
            if (!names.add(branch.name().strip().toLowerCase(Locale.ROOT))) {
                return Optional.of(ResourcesEngine.getString("secondary.name.duplicate", index, branch.name()));
            }
            if (branch.outStep() == null) {
                return Optional.of(ResourcesEngine.getString("secondary.out.missing", branch.name()));
            }
        }
        return Optional.empty();
    }

    private static final Set<String> RULE_TYPES = Set.of("sameBase", "doubleExtension", "folder", "regex");
    private static final Set<String> ROLES = Set.of("copy", "read", "ignore");
    private static final Set<String> LINKS = Set.of("base", "name");

    /**
     * The reason why the sourceCleanup block cannot be used, empty when it can (or when there is none): a "days"
     * absent or below 1, "allAfter.untilResumePoint: true" without a copy cursor (no resume, or mode none: "allAfter"
     * alone is accepted there, without bound), or "allAfter" with an output
     * whose fixed root is inside an input root, or contains it (the sorted copies would be deleted at the next run).
     * An unknown age is refused when the file is read ({@link com.copybot.engine.PipelineReader}).
     */
    public static Optional<String> sourceCleanupRefusal(PipelineConfig config) {
        return SourceCleanupChecks.refusal(config);
    }

    /**
     * What to tell the user about a usable sourceCleanup block, empty when there is nothing: archive entries are not
     * concerned, and "copiedAfter" deletes after a verification lighter than a read back.
     */
    public static List<String> sourceCleanupWarnings(PipelineConfig config) {
        return SourceCleanupChecks.warnings(config);
    }

    /**
     * The own out patterns of a run that write inside an input root (or contain it), with "allAfter" only: the same
     * rule as {@link #sourceCleanupRefusal} for the pipeline's outPatterns, read from the main output.
     *
     * @param config   the pipeline, null: none
     * @param patterns the own out patterns of the run
     */
    public static OwnPatternRoots ownPatternRoots(PipelineConfig config, java.util.Collection<String> patterns) {
        return SourceCleanupChecks.ownPatternRoots(config, patterns);
    }

    /** Whether the main output deletes the source of each file it copies at once ({@code "deleteSource": true}). */
    public static boolean outputDeletesSource(PipelineConfig config) {
        return config != null && SourceCleanupChecks.outputDeletesSource(config);
    }

    /** {@link #groupingRefusal(PipelineConfig, IOutAction, GroupingPresetRegistry)} with the current presets. */
    public static Optional<String> groupingRefusal(PipelineConfig config, IOutAction out) {
        return groupingRefusal(config, out, GroupingPresetRegistry.current());
    }

    /**
     * The reason why the grouping rules cannot be used, empty when they can (or when there are none): an invalid rule
     * (a preset not available in these presets, an unknown type, role or link, a regex that does not compile, a folder
     * that does not start with {base}), or COPY companions with an output that does not write them. No output
     * action: no refusal. The COPY companions are looked for after the presets are expanded.
     */
    public static Optional<String> groupingRefusal(PipelineConfig config, IOutAction out,
                                                   GroupingPresetRegistry presets) {
        GroupingConfig grouping = config.grouping();
        if (grouping == null || grouping.rules() == null) {
            return Optional.empty();
        }
        int index = 0;
        for (GroupingRuleConfig rule : grouping.rules()) {
            index++;
            Optional<String> invalid = rule != null && rule.preset() != null
                    ? presetRefusal(rule, index, presets) : ruleRefusal(rule, index);
            if (invalid.isPresent()) {
                return invalid;
            }
        }
        if (out == null || out.writesCompanions()) {
            return Optional.empty();
        }
        return presets.expand(grouping).stream().anyMatch(PipelineChecks::copiesCompanions)
                ? Optional.of(ResourcesEngine.getString("grouping.companions-unsupported", outName(config, out)))
                : Optional.empty();
    }

    /**
     * Why the cited preset cannot be used: unknown to the core, its plugin loaded but its presets could not be read,
     * its plugin absent, discarded for invalid rules, or unknown to its plugin.
     */
    private static Optional<String> presetRefusal(GroupingRuleConfig rule, int index, GroupingPresetRegistry presets) {
        if (presets.rules(rule).isPresent()) {
            return Optional.empty();
        }
        if (GroupingPresetRegistry.isCore(rule)) {
            return Optional.of(ResourcesEngine.getString("grouping.preset.unknown", index, rule.preset()));
        }
        String key = presets.hasFailed(rule.plugin()) ? "grouping.preset.plugin-failed"
                : !presets.hasPlugin(rule.plugin()) ? "grouping.preset.plugin-missing"
                : presets.isDiscarded(rule.plugin(), rule.preset()) ? "grouping.preset.plugin-invalid"
                : "grouping.preset.unknown-in-plugin";
        return Optional.of(ResourcesEngine.getString(key, index, rule.preset(), rule.plugin()));
    }

    /**
     * Why the own rule (no preset) at this position cannot be used, empty when it can: a plugin given (a plugin
     * brings presets only), an unknown type, role or link, an empty companion extension, a regex that does not
     * compile, a folder that does not start with {base}. The rules of a plugin preset pass the same checks.
     */
    public static Optional<String> ruleRefusal(GroupingRuleConfig rule, int index) {
        if (rule == null) {
            return Optional.of(ResourcesEngine.getString("grouping.rule.type-unknown", index, null));
        }
        if (rule.plugin() != null && !rule.plugin().isBlank()) { // a plugin brings presets, not own rules
            return Optional.of(ResourcesEngine.getString("grouping.rule.plugin-without-preset", index, rule.plugin()));
        }
        if (rule.type() == null || !RULE_TYPES.contains(rule.type())) {
            return Optional.of(ResourcesEngine.getString("grouping.rule.type-unknown", index, rule.type()));
        }
        if (isUnknown(ROLES, rule.role())) {
            return Optional.of(ResourcesEngine.getString("grouping.rule.value-unknown", index, "role", rule.role()));
        }
        if (isUnknown(LINKS, rule.link())) {
            return Optional.of(ResourcesEngine.getString("grouping.rule.value-unknown", index, "link", rule.link()));
        }
        if (rule.companions() != null) {
            for (String extension : rule.companions().keySet()) {
                if (extension == null || extension.isBlank()) {
                    return Optional.of(ResourcesEngine.getString("grouping.rule.companion-blank", index));
                }
            }
            for (String role : rule.companions().values()) {
                if (role == null || isUnknown(ROLES, role)) {
                    return Optional.of(ResourcesEngine.getString("grouping.rule.value-unknown", index, "companions",
                            role));
                }
            }
        }
        if ("folder".equals(rule.type())
                && (rule.folder() == null || !rule.folder().startsWith("{base}"))) {
            return Optional.of(ResourcesEngine.getString("grouping.rule.folder-invalid", index, rule.folder(),
                    "{base}"));
        }
        if ("regex".equals(rule.type())) {
            String main = rule.main() == null || rule.main().size() != 1 ? null : rule.main().get(0);
            int groups;
            try {
                groups = Pattern.compile(main).matcher("").groupCount();
            } catch (PatternSyntaxException | NullPointerException e) {
                return Optional.of(ResourcesEngine.getString("grouping.rule.regex-invalid", index, main));
            }
            if (!isValidCompanion(rule.companion(), groups)) {
                return Optional.of(ResourcesEngine.getString("grouping.rule.regex-invalid", index, rule.companion()));
            }
        }
        return Optional.empty();
    }

    /**
     * A companion expression is given, refers only to groups of the main expression, and compiles once its
     * references are replaced (as the listing does, with an empty text here).
     */
    private static boolean isValidCompanion(String template, int groups) {
        if (template == null || template.isEmpty()) {
            return false;
        }
        boolean[] missingGroup = {false};
        String regex = GroupingRuleConfig.companionRegex(template, group -> {
            missingGroup[0] |= group > groups;
            return "";
        });
        if (missingGroup[0]) {
            return false;
        }
        try {
            Pattern.compile(regex);
            return true;
        } catch (PatternSyntaxException e) {
            return false;
        }
    }

    /** A given value must be one of the allowed ones (an absent value is the default). */
    private static boolean isUnknown(Set<String> allowed, String value) {
        return value != null && !allowed.contains(value);
    }

    /** Whether the (expanded) rule writes its companions next to the main file. */
    private static boolean copiesCompanions(GroupingRuleConfig rule) {
        return switch (rule.type()) {
            case "sameBase", "doubleExtension" -> rule.companions() != null
                    && rule.companions().containsValue("copy");
            default -> rule.role() == null || "copy".equals(rule.role());
        };
    }

    private static String outName(PipelineConfig config, IOutAction out) {
        return config.outStep() == null ? out.getClass().getSimpleName() : config.outStep().getDisplayName();
    }

    private static boolean isEmpty(List<?> steps) {
        return steps == null || steps.isEmpty();
    }
}
