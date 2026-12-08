package com.copybot.ui.model;

import com.copybot.engine.pipeline.ArchivesConfig;
import com.copybot.engine.pipeline.ConflictCheck;
import com.copybot.engine.pipeline.ExecutionMode;
import com.copybot.engine.pipeline.GroupingRuleConfig;
import com.copybot.engine.pipeline.MovedActionsMigration;
import com.copybot.engine.pipeline.PipelineChecks;
import com.copybot.engine.pipeline.PipelineConfig;
import com.copybot.engine.pipeline.PipelineYaml;
import com.copybot.engine.pipeline.RunEndMigration;
import com.copybot.engine.pipeline.RunEndStepConfig;
import com.copybot.engine.pipeline.SecondaryOutputConfig;
import com.copybot.engine.pipeline.StepType;
import com.copybot.engine.plugin.CatalogAction;
import com.copybot.exception.CopybotException;
import com.copybot.plugin.api.config.ConfigField;
import com.copybot.plugin.embedded.actions.FileReadAction;
import com.copybot.plugin.api.config.FieldKind;
import com.copybot.resources.ResourcesEngine;
import com.copybot.utils.JsonTexts;
import com.copybot.utils.GsonUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A pipeline file being edited (spec desktop-ui §3): its JSON tree, of which only the fields the editor
 * knows are rewritten; every other member (unknown fields, steps of a plugin not loaded, fields outside the
 * schema) is kept as is. Not thread-safe: used from the JavaFX thread.
 */
public final class PipelineDocument {

    /** The sections of a pipeline, in the order of the editor tree. */
    public enum Section {
        IN("inSteps", StepType.IN),
        ANALYZE("analyseSteps", StepType.ANALYZE),
        PROCESS("actionSteps", StepType.PROCESS),
        /** at most one step, the "outStep" object */
        OUT("outStep", StepType.OUT),
        /** the actions run once the copy is over (spec run-end), like the run, after the out step */
        RUN_END(RunEndMigration.RUN_END, StepType.RUN_END);

        private final String jsonName;
        private final StepType stepType;

        Section(String jsonName, StepType stepType) {
            this.jsonName = jsonName;
            this.stepType = stepType;
        }

        public String jsonName() {
            return jsonName;
        }

        public StepType stepType() {
            return stepType;
        }
    }

    /**
     * The resume modes, as written in the pipeline ("resume.mode"); "none" behaves like no resume block, so it is not
     * one more choice: no resume is {@code null}.
     */
    public static final List<String> RESUME_MODES = List.of("state", "destination", "stateThenDestination");

    /** The mode of a "resume" block without mode (see {@code ResumeConfig.effectiveMode}). */
    private static final String DEFAULT_RESUME_MODE = "stateThenDestination";

    /** The destination checks, as written ("resume.destinationCheck"), the default first (spec execution-mode §2). */
    public static final List<String> DESTINATION_CHECKS = List.of("lastFound", "everyFile");

    /** What counts as imported at the destination, as written ("resume.destinationMatch"), the default first. */
    public static final List<String> DESTINATION_MATCHES = List.of("directory", "file");

    /** The sections of a secondary output: its process steps and its out step (spec secondary-outputs §2). */
    public static final List<Section> BRANCH_SECTIONS = List.of(Section.PROCESS, Section.OUT);

    /**
     * Where a step is: at index of a section of the main pipeline (branch {@link #MAIN}), or at index of the process
     * steps or the out step of the secondary output at index {@code branch} (spec secondary-outputs §8).
     *
     * @throws IllegalArgumentException a branch below {@link #MAIN}, a section a branch does not have
     */
    public record StepAddress(int branch, Section section, int index) {

        /** The branch of the main pipeline. */
        public static final int MAIN = -1;

        public StepAddress {
            Objects.requireNonNull(section, "section");
            if (branch < MAIN || branch != MAIN && !BRANCH_SECTIONS.contains(section)) {
                throw new IllegalArgumentException("no " + section + " step in branch " + branch);
            }
        }

        /** A step of the main pipeline. */
        public static StepAddress main(Section section, int index) {
            return new StepAddress(MAIN, section, index);
        }

        /** A process step (PROCESS) or the out step (OUT) of the secondary output at index {@code branch}. */
        public static StepAddress branch(int branch, Section section, int index) {
            if (branch < 0) {
                throw new IllegalArgumentException("branch " + branch);
            }
            return new StepAddress(branch, section, index);
        }

        /** The step is in a secondary output. */
        public boolean inBranch() {
            return branch != MAIN;
        }
    }

    /** A required field left empty: the step at that address, the field path in its actionConfig. */
    public record Problem(StepAddress address, String fieldPath) {

        /** A problem of the step at index of a section of the main pipeline. */
        public Problem(Section section, int index, String fieldPath) {
            this(StepAddress.main(section, index), fieldPath);
        }

        public Section section() {
            return address.section();
        }

        public int index() {
            return address.index();
        }
    }

    /**
     * Something wrong with a secondary output as a whole (spec secondary-outputs §7, §8): the blocking ones are what
     * the engine refuses when it reads the pipeline.
     *
     * @param branch  the index of the branch; for {@link Kind#TOO_MANY}, the first one beyond the limit
     * @param message the localized sentence (the engine's for the blocking ones)
     */
    public record BranchProblem(int branch, Kind kind, String message) {

        public enum Kind {
            /** more than {@link PipelineChecks#MAX_SECONDARY_OUTPUTS} branches */
            TOO_MANY(true),
            /** no name, or a blank one */
            NAME_MISSING(true),
            /** the name of an earlier branch, case and surrounding spaces ignored */
            NAME_DUPLICATE(true),
            /** an "onError" that is neither "fail" nor "warn" */
            ON_ERROR_UNKNOWN(true),
            /** no out step */
            OUT_MISSING(true),
            /** a built-in file.write out step that deletes the source: ignored in a branch, the source is kept (§5) */
            SOURCE_KEPT(false);

            private final boolean blocking;

            Kind(boolean blocking) {
                this.blocking = blocking;
            }

            /** The pipeline cannot be saved: the engine would refuse it. Otherwise a warning. */
            public boolean blocking() {
                return blocking;
            }
        }
    }

    /** The "Advanced" fields of every step (spec desktop-ui §3), members of the step object itself. */
    public static final List<ConfigField> ADVANCED_FIELDS = List.of(
            advanced("maxConcurrency", FieldKind.INTEGER, null),
            advanced("resources", FieldKind.LIST, advanced("resources", FieldKind.STRING, null)),
            advanced("priority", FieldKind.INTEGER, null),
            advanced("version", FieldKind.STRING, null));

    /** The member of a run-end action that bounds its time, in seconds (absent: its default, 0: no limit). */
    private static final String TIMEOUT = "timeoutSeconds";

    /**
     * The "Advanced" fields of a run-end action: an entry of "runEnd" has no concurrency, resources nor priority (it
     * runs alone, after the copy), but a time limit.
     */
    private static final List<ConfigField> RUN_END_ADVANCED_FIELDS = List.of(
            advanced(TIMEOUT, FieldKind.INTEGER, null),
            advanced("version", FieldKind.STRING, null));

    /** The outcomes of a run a run-end action can run for ("when"), in the order the editor writes them. */
    public static final List<String> RUN_END_OUTCOMES = List.of(
            RunEndStepConfig.SUCCESS, RunEndStepConfig.ERROR, RunEndStepConfig.CANCELLED);

    private static final String WHEN = "when";

    private static final String SECONDARY_OUTPUTS = "secondaryOutputs";
    private static final String BRANCH_NAME = "name";
    private static final String ON_ERROR = "onError";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create();

    private static final String RESUME_CURSOR_SUFFIX = ".state.json";
    /** The files of the open and save choosers: the pipelines the engine reads (JSON, or YAML by extension). */
    public static final List<String> FILE_PATTERNS = List.of("*.json", "*.yaml", "*.yml");

    private final JsonObject root;
    private final boolean lenient;
    private final List<String> duplicateKeys;
    private boolean modified;

    private PipelineDocument(JsonObject root, boolean lenient, List<String> duplicateKeys) {
        this.root = root;
        this.lenient = lenient;
        this.duplicateKeys = List.copyOf(duplicateKeys);
    }

    /** A new pipeline: no step. */
    public static PipelineDocument empty() {
        return new PipelineDocument(new JsonObject(), false, List.of());
    }

    /**
     * A resume cursor written by the engine next to its pipeline ("sd-to-nas.state.json"), not a pipeline:
     * neither opened nor overwritten by the UI.
     */
    public static boolean isResumeCursor(Path path) {
        Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(RESUME_CURSOR_SUFFIX);
    }

    /**
     * The file a "Save as" writes to: ".json" appended when the name typed has no extension at all
     * ("sd-to-nas", ".pipeline", "foo."); any typed extension is kept ("foo.txt").
     */
    public static Path withDefaultExtension(Path path) {
        return withDefaultExtension(path, null);
    }

    /**
     * As {@link #withDefaultExtension(Path)}, the extension appended being the one of the current file when it is
     * YAML ("sd.yml": ".yml"), so a "Save as" keeps the format of the file opened; ".json" otherwise.
     */
    public static Path withDefaultExtension(Path path, Path current) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            return path;
        }
        String extension = ".json";
        if (current != null && PipelineYaml.isYaml(current)) {
            String currentName = current.getFileName().toString();
            extension = currentName.substring(currentName.lastIndexOf('.'));
        }
        return path.resolveSibling(name + extension);
    }

    /**
     * The file was read as non-strict JSON (comments, single quotes, unquoted names...), which the engine
     * accepts, or as YAML holding comments: saving rewrites it, its comments and layout are lost.
     */
    public boolean isLenient() {
        return lenient;
    }

    /**
     * The members written more than once in an object of the file ("inSteps[0].action"), in file order:
     * like the engine, the last value is the one read, and saving drops the others.
     */
    public List<String> duplicateKeys() {
        return duplicateKeys;
    }

    /**
     * A {@code .yaml} / {@code .yml} file is read as YAML, as the engine does ({@link PipelineYaml}), any other
     * as JSON.
     *
     * @throws CopybotException pipeline.not-found, pipeline.not-json / pipeline.not-yaml (also for a step that is
     *                          not an object)
     */
    public static PipelineDocument load(Path path) {
        if (!Files.isReadable(path)) {
            throw CopybotException.ofResource("pipeline.not-found", path);
        }
        boolean yaml = PipelineYaml.isYaml(path);
        try {
            String text = Files.readString(path);
            return yaml ? parseYaml(text) : parse(text);
        } catch (IOException | IllegalArgumentException e) {
            throw CopybotException.ofResource(e, yaml ? "pipeline.not-yaml" : "pipeline.not-json", path,
                    e.getMessage());
        }
    }

    /** @throws IllegalArgumentException not a JSON object, or a section that is not made of objects */
    public static PipelineDocument parse(String json) {
        JsonElement tree;
        try {
            tree = JsonParser.parseString(json);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        return of(tree, !JsonTexts.isStrictJson(json), JsonTexts.duplicateKeys(json));
    }

    /**
     * A pipeline written in YAML; lenient when it holds comments (a save loses them). A key written twice is
     * refused, so there is no duplicate key to report.
     *
     * @throws IllegalArgumentException invalid YAML, not a mapping, or a section that is not made of objects
     */
    public static PipelineDocument parseYaml(String yaml) {
        return of(PipelineYaml.read(yaml), PipelineYaml.hasComments(yaml), List.of());
    }

    private static PipelineDocument of(JsonElement tree, boolean lenient, List<String> duplicateKeys) {
        if (!tree.isJsonObject()) {
            throw new IllegalArgumentException(ResourcesEngine.getString("pipeline.document.not-object"));
        }
        JsonObject root = tree.getAsJsonObject();
        // the former "postProcess" block becomes the first run-end action, as the engine reads it: the same pipeline,
        // so the document is not marked modified (closing asks nothing), but the next save writes the new form
        RunEndMigration.migrate(root);
        // likewise, the steps of the ffmpeg actions written when they were in the plugin exec name the plugin ffmpeg
        MovedActionsMigration.migrate(root);
        for (Section section : Section.values()) {
            checkSteps(root, section, section.jsonName());
        }
        JsonElement branches = root.get(SECONDARY_OUTPUTS);
        if (branches != null && !branches.isJsonNull()) {
            if (!isArrayOfObjects(branches)) {
                throw new IllegalArgumentException(
                        ResourcesEngine.getString("pipeline.document.not-steps", SECONDARY_OUTPUTS));
            }
            JsonArray array = branches.getAsJsonArray();
            for (int i = 0; i < array.size(); i++) {
                for (Section section : BRANCH_SECTIONS) {
                    checkSteps(array.get(i).getAsJsonObject(), section,
                            SECONDARY_OUTPUTS + "[" + i + "]." + section.jsonName());
                }
            }
        }
        return new PipelineDocument(root, lenient, duplicateKeys);
    }

    /** @throws IllegalArgumentException the section of this object is not made of step objects ({@code label}) */
    private static void checkSteps(JsonObject container, Section section, String label) {
        JsonElement value = container.get(section.jsonName());
        boolean valid = value == null || value.isJsonNull()
                || (section == Section.OUT ? value.isJsonObject() : isArrayOfObjects(value));
        if (!valid) {
            throw new IllegalArgumentException(ResourcesEngine.getString("pipeline.document.not-steps", label));
        }
    }

    private static boolean isArrayOfObjects(JsonElement value) {
        if (!value.isJsonArray()) {
            return false;
        }
        for (JsonElement element : value.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                return false;
            }
        }
        return true;
    }

    /** Pretty-printed JSON, what {@link #save} writes to a JSON file (a YAML file gets the same tree in YAML). */
    public String toJson() {
        return GSON.toJson(root) + "\n";
    }

    /**
     * Writes the pipeline without ever overwriting the file in place: the content goes to a temp file of the
     * same directory, which then replaces the target (atomically when the file system can). On any failure the
     * temp file is deleted and the target is left as it was. On a POSIX file system the replaced file keeps
     * its permissions (a temp file is created owner-only).
     */
    public void save(Path path) throws IOException {
        save(path, temp -> { });
    }

    /** Test seam: {@code beforeMove} runs once the temp file is written, before it replaces the target. */
    void save(Path path, TempFileHook beforeMove) throws IOException {
        Path target = path.toAbsolutePath();
        Path temp = Files.createTempFile(target.getParent(), "pipeline-", ".tmp");
        try {
            keepPosixPermissions(target, temp);
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                // the format the engine will read this file as (a "Save as" may change it)
                String text = PipelineYaml.isYaml(target) ? PipelineYaml.write(root) : toJson();
                ByteBuffer content = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
                while (content.hasRemaining()) {
                    channel.write(content);
                }
                channel.force(true);
            }
            beforeMove.accept(temp);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        modified = false;
    }

    /** Gives the temp file the permissions of the file it replaces, when there is one on a POSIX file system. */
    private static void keepPosixPermissions(Path target, Path temp) throws IOException {
        if (!Files.exists(target) || !Files.getFileStore(temp).supportsFileAttributeView(PosixFileAttributeView.class)) {
            return;
        }
        Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(target));
    }

    @FunctionalInterface
    interface TempFileHook {
        void accept(Path temp) throws IOException;
    }

    /** Something was changed since the load or the last save. */
    public boolean isModified() {
        return modified;
    }

    // ---- pipeline ----

    /**
     * The effective resume mode: empty without "resume" block or with mode "none" (the same behaviour),
     * stateThenDestination for a block without mode.
     */
    public Optional<String> resumeMode() {
        JsonElement resume = root.get("resume");
        if (resume == null || !resume.isJsonObject()) {
            return Optional.empty();
        }
        JsonElement mode = resume.getAsJsonObject().get("mode");
        String effective = mode != null && mode.isJsonPrimitive() ? mode.getAsString() : DEFAULT_RESUME_MODE;
        return "none".equals(effective) ? Optional.empty() : Optional.of(effective);
    }

    /**
     * @param mode one of {@link #RESUME_MODES}, null for no resume: the block is removed, unless it holds
     *             other members (then its mode becomes "none")
     */
    public void setResumeMode(String mode) {
        if ("none".equals(mode)) {
            mode = null; // the same behaviour as no resume block
        }
        if (Objects.equals(mode, resumeMode().orElse(null))) {
            return;
        }
        JsonElement resume = root.get("resume");
        if (mode == null) {
            JsonObject block = resume.getAsJsonObject();
            JsonElement current = block.get("mode");
            if (block.size() > 1 && current != null && current.isJsonPrimitive() && "none".equals(current.getAsString())) {
                return; // already "no resume" with other members: nothing to change
            }
            block.remove("mode");
            if (block.isEmpty()) {
                root.remove("resume");
            } else {
                block.addProperty("mode", "none");
            }
            // allAfter stays (without bound now); untilResumePoint goes: true is refused without a copy cursor
            JsonObject allAfter = cleanupBlock("allAfter");
            if (allAfter != null) {
                allAfter.remove("untilResumePoint");
            }
        } else {
            if (!RESUME_MODES.contains(mode)) {
                throw new IllegalArgumentException(mode);
            }
            if (resume == null || !resume.isJsonObject()) {
                resume = new JsonObject();
                root.add("resume", resume);
            }
            resume.getAsJsonObject().addProperty("mode", mode);
        }
        modified = true;
    }

    /** "resume.destinationCheck" (spec execution-mode §2), the search from the end when absent or unknown. */
    public String destinationCheck() {
        return resumeOption("destinationCheck", DESTINATION_CHECKS);
    }

    /**
     * @param check one of {@link #DESTINATION_CHECKS}; the default (lastFound) removes the member
     * @throws IllegalStateException without resume block: writing one would turn the resume on
     */
    public void setDestinationCheck(String check) {
        setResumeOption("destinationCheck", DESTINATION_CHECKS, check);
    }

    /** "resume.destinationMatch" (spec execution-mode §2), the target directory when absent or unknown. */
    public String destinationMatch() {
        return resumeOption("destinationMatch", DESTINATION_MATCHES);
    }

    /**
     * @param match one of {@link #DESTINATION_MATCHES}; the default (directory) removes the member
     * @throws IllegalStateException without resume block
     */
    public void setDestinationMatch(String match) {
        setResumeOption("destinationMatch", DESTINATION_MATCHES, match);
    }

    private String resumeOption(String member, List<String> values) {
        JsonElement resume = root.get("resume");
        JsonElement value = resume != null && resume.isJsonObject() ? resume.getAsJsonObject().get(member) : null;
        String name = value != null && value.isJsonPrimitive() ? value.getAsString() : null;
        return name != null && values.contains(name) ? name : values.getFirst();
    }

    private void setResumeOption(String member, List<String> values, String value) {
        if (value == null || !values.contains(value)) {
            throw new IllegalArgumentException(value);
        }
        JsonElement resume = root.get("resume");
        if (resume == null || !resume.isJsonObject()) {
            throw new IllegalStateException("no resume block");
        }
        JsonObject block = resume.getAsJsonObject();
        if (value.equals(values.getFirst())) {
            if (block.remove(member) != null) {
                modified = true;
            }
            return;
        }
        if (value.equals(resumeOption(member, values)) && block.has(member)) {
            return;
        }
        block.addProperty(member, value);
        modified = true;
    }

    // ---- sourceCleanup (spec delete-source-by-age §4) ----

    /** What "sourceCleanup.copiedAfter.age" counts from, the default first. */
    public static final List<String> CLEANUP_AGES = List.of("file", "copy");

    /** "sourceCleanup.copiedAfter.days"; 0 (off) when absent or not a positive integer. */
    public int copiedAfterDays() {
        return cleanupDays("copiedAfter");
    }

    /** "sourceCleanup.copiedAfter.age": file (the default) when absent or unknown. */
    public String copiedAfterAge() {
        JsonObject block = cleanupBlock("copiedAfter");
        JsonElement age = block == null ? null : block.get("age");
        String name = age != null && age.isJsonPrimitive() ? age.getAsString() : null;
        return name != null && CLEANUP_AGES.contains(name) ? name : CLEANUP_AGES.getFirst();
    }

    /** "sourceCleanup.allAfter.days"; 0 (off) when absent or not a positive integer. */
    public int allAfterDays() {
        return cleanupDays("allAfter");
    }

    /**
     * "allAfter.untilResumePoint" means something only with a copy cursor: without resume, allAfter has no bound and
     * the engine refuses {@code true}.
     */
    public boolean untilResumePointAvailable() {
        return resumeMode().isPresent();
    }

    /**
     * The effective "sourceCleanup.allAfter.untilResumePoint" (spec delete-source-by-age §6): with a resume, true
     * unless it is {@code false}; without resume, false (no copy cursor to stop at).
     */
    public boolean allAfterUntilResumePoint() {
        if (!untilResumePointAvailable()) {
            return false;
        }
        JsonObject block = cleanupBlock("allAfter");
        JsonElement value = block == null ? null : block.get("untilResumePoint");
        return !(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
                && !value.getAsBoolean());
    }

    /**
     * Ticks or unticks "only up to the resume point": {@code false} is written, {@code true} (the default with a
     * resume) removes the member.
     *
     * @throws IllegalStateException allAfter off (nothing to bound), or true without resume (refused by the engine)
     */
    public void setAllAfterUntilResumePoint(boolean untilResumePoint) {
        JsonObject block = cleanupBlock("allAfter");
        if (block == null) {
            throw new IllegalStateException("allAfter off");
        }
        if (untilResumePoint && !untilResumePointAvailable()) {
            throw new IllegalStateException("no resume");
        }
        if (untilResumePoint == allAfterUntilResumePoint()) {
            return; // without resume, false is already the effective value: never written
        }
        if (untilResumePoint) {
            block.remove("untilResumePoint"); // the default
        } else {
            block.addProperty("untilResumePoint", false);
        }
        modified = true;
    }

    /**
     * Turns "copiedAfter" on or off. It replaces "deleteSource" of the main output, which is removed. The age is
     * written only when it is not the default; an emptied "sourceCleanup" block is removed.
     *
     * @param days 0 or less: off
     * @param age  one of {@link #CLEANUP_AGES}
     */
    public void setCopiedAfter(int days, String age) {
        if (age == null || !CLEANUP_AGES.contains(age)) {
            throw new IllegalArgumentException(age);
        }
        if (days <= 0) {
            removeCleanup("copiedAfter");
            return;
        }
        if (days == copiedAfterDays() && age.equals(copiedAfterAge())) {
            return;
        }
        JsonObject block = cleanupBlockCreate("copiedAfter");
        block.addProperty("days", days);
        if (age.equals(CLEANUP_AGES.getFirst())) {
            block.remove("age");
        } else {
            block.addProperty("age", age);
        }
        JsonElement out = root.get("outStep");
        if (out != null && out.isJsonObject()) {
            JsonElement config = out.getAsJsonObject().get("actionConfig");
            if (config != null && config.isJsonObject()) {
                config.getAsJsonObject().remove("deleteSource");
            }
        }
        modified = true;
    }

    /**
     * Turns "allAfter" on or off, with or without resume (without, it has no bound); its "untilResumePoint" stays
     * when the days change and goes with it.
     *
     * @param days 0: off
     */
    public void setAllAfter(int days) {
        if (days < 0) {
            throw new IllegalArgumentException(Integer.toString(days));
        }
        if (days == 0) {
            removeCleanup("allAfter");
            return;
        }
        if (days == allAfterDays()) {
            return;
        }
        cleanupBlockCreate("allAfter").addProperty("days", days);
        modified = true;
    }

    private int cleanupDays(String member) {
        JsonObject block = cleanupBlock(member);
        JsonElement days = block == null ? null : block.get("days");
        if (days == null || !days.isJsonPrimitive() || !days.getAsJsonPrimitive().isNumber()) {
            return 0;
        }
        double value = days.getAsDouble();
        return value >= 1 && value <= Integer.MAX_VALUE && value == Math.rint(value) ? (int) value : 0;
    }

    private JsonObject cleanupBlock(String member) {
        JsonElement cleanup = root.get("sourceCleanup");
        JsonElement block = cleanup != null && cleanup.isJsonObject() ? cleanup.getAsJsonObject().get(member) : null;
        return block != null && block.isJsonObject() ? block.getAsJsonObject() : null;
    }

    private JsonObject cleanupBlockCreate(String member) {
        JsonElement cleanup = root.get("sourceCleanup");
        if (cleanup == null || !cleanup.isJsonObject()) {
            cleanup = new JsonObject();
            root.add("sourceCleanup", cleanup);
        }
        JsonObject parent = cleanup.getAsJsonObject();
        JsonObject block = cleanupBlock(member);
        if (block == null) {
            block = new JsonObject();
            parent.add(member, block);
        }
        return block;
    }

    private void removeCleanup(String member) {
        JsonElement cleanup = root.get("sourceCleanup");
        if (cleanup == null || !cleanup.isJsonObject() || cleanup.getAsJsonObject().remove(member) == null) {
            return;
        }
        if (cleanup.getAsJsonObject().isEmpty()) {
            root.remove("sourceCleanup");
        }
        modified = true;
    }

    /** "execution" (spec execution-mode §1), plan when absent or unknown (the engine refuses an unknown one). */
    public ExecutionMode executionMode() {
        JsonElement value = root.get("execution");
        String name = value != null && value.isJsonPrimitive() ? value.getAsString() : null;
        for (ExecutionMode mode : ExecutionMode.values()) {
            if (mode.jsonName().equals(name)) {
                return mode;
            }
        }
        return ExecutionMode.PLAN;
    }

    /** Plan, the default, removes the member; the other modes are written. */
    public void setExecutionMode(ExecutionMode mode) {
        if (mode == ExecutionMode.PLAN) {
            if (root.remove("execution") != null) {
                modified = true;
            }
            return;
        }
        if (mode == executionMode()) {
            return;
        }
        root.addProperty("execution", mode.jsonName());
        modified = true;
    }

    /** "conflictCheck" (spec conflict-check §1), quick when absent or unknown (the engine refuses an unknown one). */
    public ConflictCheck conflictCheck() {
        JsonElement value = root.get("conflictCheck");
        String name = value != null && value.isJsonPrimitive() ? value.getAsString() : null;
        for (ConflictCheck check : ConflictCheck.values()) {
            if (check.jsonName().equals(name)) {
                return check;
            }
        }
        return ConflictCheck.QUICK;
    }

    /** Quick, the default, removes the member; the other levels are written. */
    public void setConflictCheck(ConflictCheck check) {
        if (check == ConflictCheck.QUICK) {
            if (root.remove("conflictCheck") != null) {
                modified = true;
            }
            return;
        }
        if (check == conflictCheck()) {
            return;
        }
        root.addProperty("conflictCheck", check.jsonName());
        modified = true;
    }

    /**
     * The "onMissingKey" of the out step's actionConfig, "error" when absent (as the file.write step): the consequence
     * the plan view's output pattern dialog shows (spec own-out-pattern §3).
     */
    public String outOnMissingKey() {
        JsonElement value = steps(Section.OUT).stream().findFirst()
                .map(step -> get(step, List.of("actionConfig", "onMissingKey"))).orElse(null);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "error";
    }

    // ---- run-end actions (spec run-end) ----

    /**
     * The outcomes a run-end action runs for ("when"), in the order of {@link #RUN_END_OUTCOMES}: those of the former
     * post-processing when absent; the unknown values are left out (the engine refuses them).
     */
    public List<String> runEndWhen(JsonObject step) {
        JsonElement when = step.get(WHEN);
        if (when == null || when.isJsonNull()) {
            return RunEndStepConfig.DEFAULT_WHEN;
        }
        List<String> values = stringList(when);
        return RUN_END_OUTCOMES.stream().filter(values::contains).toList();
    }

    /**
     * Writes the outcomes the action runs for, in the order of {@link #RUN_END_OUTCOMES}; the same ones as now rewrite
     * nothing.
     *
     * @throws IllegalArgumentException none, or an unknown one: nothing is written
     */
    public void setRunEndWhen(JsonObject step, Collection<String> outcomes) {
        if (outcomes.isEmpty() || !RUN_END_OUTCOMES.containsAll(outcomes)) {
            throw new IllegalArgumentException("run-end conditions " + outcomes);
        }
        List<String> ordered = RUN_END_OUTCOMES.stream().filter(outcomes::contains).toList();
        JsonArray when = new JsonArray();
        ordered.forEach(when::add);
        JsonElement current = step.get(WHEN);
        boolean same = current == null || current.isJsonNull()
                ? ordered.equals(RunEndStepConfig.DEFAULT_WHEN) // absent: those of the former post-processing
                : when.equals(current);
        if (same) {
            return;
        }
        step.add(WHEN, when);
        modified = true;
    }

    /** A "when" written in the file that the engine refuses: not a list, empty, or with an unknown value. */
    private static boolean invalidWhen(JsonObject step) {
        JsonElement when = step.get(WHEN);
        if (when == null || when.isJsonNull()) {
            return false;
        }
        if (!when.isJsonArray() || when.getAsJsonArray().isEmpty()) {
            return true;
        }
        for (JsonElement value : when.getAsJsonArray()) {
            if (!value.isJsonPrimitive() || !RUN_END_OUTCOMES.contains(value.getAsString())) {
                return true;
            }
        }
        return false;
    }

    // ---- grouping and archives (spec grouping-archives) ----

    /** The rules of the "grouping" block (each a preset or an own rule), live: empty when absent. */
    public List<JsonObject> groupingRules() {
        JsonArray rules = rulesArray();
        List<JsonObject> list = new ArrayList<>();
        if (rules != null) {
            rules.forEach(rule -> {
                if (rule.isJsonObject()) {
                    list.add(rule.getAsJsonObject());
                }
            });
        }
        return list;
    }

    private JsonArray rulesArray() {
        JsonElement block = root.get("grouping");
        JsonElement rules = block != null && block.isJsonObject() ? block.getAsJsonObject().get("rules") : null;
        return rules != null && rules.isJsonArray() ? rules.getAsJsonArray() : null;
    }

    /** Appends a rule, creating the block when absent. */
    public void addGroupingRule(JsonObject rule) {
        JsonArray rules = rulesArray();
        if (rules == null) {
            JsonObject block = new JsonObject();
            rules = new JsonArray();
            block.add("rules", rules);
            root.add("grouping", block);
        }
        rules.add(rule);
        modified = true;
    }

    /** Removes the rule at the index; the block goes with the last rule. */
    public void removeGroupingRule(int index) {
        JsonArray rules = rulesArray();
        if (rules == null || index < 0 || index >= rules.size()) {
            return;
        }
        rules.remove(index);
        if (rules.isEmpty()) {
            root.remove("grouping");
        }
        modified = true;
    }

    /** Moves the rule at {@code from} to the index {@code to} (the rules apply in order); out of range: nothing. */
    public void moveGroupingRule(int from, int to) {
        List<JsonElement> rules = new ArrayList<>();
        JsonArray array = rulesArray();
        if (array != null) {
            array.forEach(rules::add);
        }
        if (from == to || from < 0 || to < 0 || from >= rules.size() || to >= rules.size()) {
            return;
        }
        rules.add(to, rules.remove(from));
        JsonArray moved = new JsonArray();
        rules.forEach(moved::add);
        root.getAsJsonObject("grouping").add("rules", moved);
        modified = true;
    }

    /** The "archives" block; absent: nothing unfolded. */
    public ArchivesConfig archives() {
        JsonElement block = root.get("archives");
        if (block != null && block.isJsonObject()) {
            try {
                ArchivesConfig config = GsonUtil.getGson().fromJson(block, ArchivesConfig.class);
                if (config != null) {
                    return config;
                }
            } catch (JsonParseException | IllegalStateException e) {
                // a block the editor cannot read counts as absent
            }
        }
        return new ArchivesConfig(null, null, null, null, null);
    }

    /** Writes the block, or removes it when the archives are not unfolded; empty patterns are not written. */
    public void setArchives(ArchivesConfig archives) {
        if (archives == null || !archives.isUnfold()) {
            if (root.remove("archives") != null) {
                modified = true;
            }
            return;
        }
        JsonObject block = new JsonObject();
        block.addProperty("unfold", true);
        block.addProperty("nested", archives.isNested());
        block.addProperty("mergeFolder", archives.isMergeFolder());
        addPatterns(block, "include", archives.include());
        addPatterns(block, "exclude", archives.exclude());
        if (!block.equals(root.get("archives"))) {
            root.add("archives", block);
            modified = true;
        }
    }

    private static void addPatterns(JsonObject block, String name, List<String> patterns) {
        List<String> kept = patterns == null ? List.of()
                : patterns.stream().map(String::strip).filter(pattern -> !pattern.isEmpty()).toList();
        if (!kept.isEmpty()) {
            JsonArray array = new JsonArray();
            kept.forEach(array::add);
            block.add(name, array);
        }
    }

    /** The extensions the rules (the core presets and those of the catalog expanded) attach as companions. */
    private List<String> companionExtensions(StepCatalog catalog) {
        Set<String> extensions = new LinkedHashSet<>();
        for (GroupingRuleConfig rule : expandedRules(catalog)) {
            if (rule.companions() != null) {
                rule.companions().keySet().forEach(ext -> extensions.add(ext.toLowerCase(Locale.ROOT)));
            }
        }
        return List.copyOf(extensions);
    }

    private List<GroupingRuleConfig> expandedRules(StepCatalog catalog) {
        List<GroupingRuleConfig> rules = new ArrayList<>();
        for (JsonObject rule : groupingRules()) {
            try {
                rules.add(GsonUtil.getGson().fromJson(rule, GroupingRuleConfig.class));
            } catch (JsonParseException | IllegalStateException e) {
                // a hand-edited rule the editor cannot read: skipped, so the user can still open the form and fix it
            }
        }
        return catalog.expandGroupingRules(rules);
    }

    /**
     * The companion extensions of the rules that the include / exclude globs of a built-in file.read input step leave
     * out: the listing would never see those files, so they could not be attached. The presets of the plugins count
     * with their rules in the catalog (one of a missing plugin adds nothing).
     */
    public List<String> companionExtensionsExcludedByFileRead(StepCatalog catalog) {
        Set<String> excluded = new LinkedHashSet<>();
        for (JsonObject step : steps(Section.IN)) {
            if (isFileRead(step)) {
                for (String extension : companionExtensions(catalog)) {
                    if (!letsThrough(step, extension)) {
                        excluded.add(extension);
                    }
                }
            }
        }
        return List.copyOf(excluded);
    }

    /**
     * Lets the companion extensions through: adds them to the non-empty "include" of the file.read steps that leave
     * them out, and removes the "exclude" globs that target them.
     */
    public void allowCompanionExtensions(StepCatalog catalog) {
        for (JsonObject step : steps(Section.IN)) {
            JsonElement config = step.get("actionConfig");
            if (!isFileRead(step) || config == null || !config.isJsonObject()) {
                continue;
            }
            for (String extension : companionExtensions(catalog)) {
                if (!letsThrough(step, extension)) {
                    allow(config.getAsJsonObject(), extension);
                    modified = true;
                }
            }
        }
    }

    private static void allow(JsonObject config, String extension) {
        List<String> include = stringList(config.get("include"));
        if (!include.isEmpty() && !selected(include, List.of(), extension)) {
            // "**/" also matches at the first level (the engine adds that matcher); "*." would not go into folders
            config.getAsJsonArray("include").add("**/*." + extension);
        }
        JsonElement exclude = config.get("exclude");
        if (exclude != null && exclude.isJsonArray()) {
            JsonArray kept = new JsonArray();
            String own = "*." + extension;
            exclude.getAsJsonArray().forEach(glob -> {
                // only the globs that target exactly this extension go; any other one that happens to match stays
                String text = glob.isJsonPrimitive() ? glob.getAsString().toLowerCase(Locale.ROOT) : "";
                if (!text.equals(own) && !text.equals("**/" + own)) {
                    kept.add(glob);
                }
            });
            if (kept.isEmpty()) {
                config.remove("exclude");
            } else {
                config.add("exclude", kept);
            }
        }
    }

    /** Whether the include / exclude of the step let a file of this extension through. */
    private static boolean letsThrough(JsonObject step, String extension) {
        JsonElement config = step.get("actionConfig");
        if (config == null || !config.isJsonObject()) {
            return true;
        }
        return selected(stringList(config.getAsJsonObject().get("include")),
                stringList(config.getAsJsonObject().get("exclude")), extension);
    }

    /** The engine's selection of a file of this extension at the first level and in a folder (both must pass). */
    private static boolean selected(List<String> include, List<String> exclude, String extension) {
        for (Path probe : List.of(Path.of("file." + extension), Path.of("folder", "file." + extension))) {
            if (!include.isEmpty() && !matchesAny(include, probe) || matchesAny(exclude, probe)) {
                return false;
            }
        }
        return true;
    }

    /** Like the engine: case-insensitive globs on the relative path, "**&#47;x" also matching x at the first level. */
    private static boolean matchesAny(List<String> globs, Path probe) {
        for (String glob : globs) {
            String pattern = glob.toLowerCase(Locale.ROOT);
            try {
                if (FileSystems.getDefault().getPathMatcher("glob:" + pattern).matches(probe)
                        || pattern.startsWith("**/")
                        && FileSystems.getDefault().getPathMatcher("glob:" + pattern.substring(3)).matches(probe)) {
                    return true;
                }
            } catch (IllegalArgumentException e) {
                // a glob the listing refuses: it matches nothing here
            }
        }
        return false;
    }

    private static List<String> stringList(JsonElement element) {
        List<String> list = new ArrayList<>();
        if (element != null && element.isJsonArray()) {
            element.getAsJsonArray().forEach(item -> {
                if (item.isJsonPrimitive()) {
                    list.add(item.getAsString());
                }
            });
        }
        return list;
    }

    /** Whether a rule (a preset's included) is of the folder type while a file.read input does not go into folders. */
    public boolean folderRuleWithNonRecursiveFileRead(StepCatalog catalog) {
        return expandedRules(catalog).stream().anyMatch(rule -> "folder".equals(rule.type()))
                && steps(Section.IN).stream().anyMatch(step -> isFileRead(step) && isNonRecursive(step));
    }

    private static boolean isNonRecursive(JsonObject step) {
        JsonElement recursive = get(step, List.of("actionConfig", "recursive"));
        return recursive != null && recursive.isJsonPrimitive() && recursive.getAsJsonPrimitive().isBoolean()
                && !recursive.getAsBoolean();
    }

    /**
     * The warning of streaming with grouping rules (spec execution-mode §3): the files processed folder by folder,
     * or, with an input that does not signal its folders, the run in the automatic mode should that input not signal
     * them. An input signals its folders when it is the built-in file.read or when its action says so in the catalog
     * ({@link CatalogAction#signalsFolders()}: sftp.read, ftp.read...); one the catalog does not know (its plugin
     * missing) may not. Empty when not streaming or without rule.
     */
    public Optional<StreamingNote> streamingGroupingWarning(StepCatalog catalog) {
        if (executionMode() != ExecutionMode.STREAMING || groupingRules().isEmpty()) {
            return Optional.empty();
        }
        List<String> others = steps(Section.IN).stream()
                .filter(step -> !isFileRead(step)
                        && !catalog.find(Section.IN, step).map(CatalogAction::signalsFolders).orElse(false))
                .map(PipelineDocument::actionName).toList();
        return Optional.of(others.isEmpty()
                ? new StreamingNote(ResourcesEngine.getString("editor.grouping.warning.streaming-by-folder"), false)
                : new StreamingNote(ResourcesEngine.getString("editor.grouping.warning.streaming-fallback",
                        String.join(", ", others)), true));
    }

    /**
     * The text of {@link #streamingGroupingWarning}.
     *
     * @param fallback a warning (the run may fall back to the automatic mode), otherwise an information
     */
    public record StreamingNote(String text, boolean fallback) {
    }

    private static String actionName(JsonObject step) {
        JsonElement action = step.get("action");
        return action != null && action.isJsonPrimitive() ? action.getAsString() : "?";
    }

    private static boolean isFileRead(JsonObject step) {
        return isEmbeddedAction(step, FILE_READ);
    }

    /** The step runs this action of the built-in plugin ("plugin" absent, blank or "embedded"). */
    private static boolean isEmbeddedAction(JsonObject step, String code) {
        JsonElement action = step.get("action");
        JsonElement plugin = step.get("plugin");
        boolean embedded = plugin == null || plugin.isJsonNull()
                || plugin.isJsonPrimitive() && (plugin.getAsString().isBlank() || CatalogAction.EMBEDDED_PLUGIN.equals(plugin.getAsString()));
        return embedded && action != null && action.isJsonPrimitive() && code.equals(action.getAsString());
    }

    // ---- sampling (spec pattern-helper §5) ----

    /** The JSON of the input steps, "" when absent: the sample is listed again when it changes. */
    public String samplingInJson() {
        return json(root.get(Section.IN.jsonName()));
    }

    /** The JSON of the analysis and action steps: the sample is analysed again when it changes. */
    public String samplingProcessingJson() {
        JsonObject processing = new JsonObject();
        processing.add(Section.ANALYZE.jsonName(), root.get(Section.ANALYZE.jsonName()));
        processing.add(Section.PROCESS.jsonName(), root.get(Section.PROCESS.jsonName()));
        return json(processing);
    }

    /**
     * The document read as the engine reads a pipeline, for the sampler. Read from a copy: Gson hands the
     * "actionConfig" elements over as they are, and the sampler reads them on another thread while the document
     * keeps being edited.
     *
     * @throws IllegalArgumentException the engine cannot read it (the message says why)
     */
    public PipelineConfig samplingConfig() {
        try {
            return GsonUtil.getGson().fromJson(root.deepCopy(), PipelineConfig.class);
        } catch (JsonParseException | IllegalStateException | NumberFormatException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    // ---- steps ----

    /** The step objects of the section of the main pipeline, in order (live: changing one changes the document). */
    public List<JsonObject> steps(Section section) {
        return steps(StepAddress.MAIN, section);
    }

    /**
     * The step objects of the section of a branch ({@link StepAddress#MAIN} or a secondary output), in order, live.
     *
     * @throws IllegalArgumentException a section the branch does not have
     * @throws IndexOutOfBoundsException no such secondary output
     */
    public List<JsonObject> steps(int branch, Section section) {
        JsonElement value = container(branch, section).get(section.jsonName());
        if (value == null || value.isJsonNull()) {
            return List.of();
        }
        if (section == Section.OUT) {
            return List.of(value.getAsJsonObject());
        }
        List<JsonObject> steps = new ArrayList<>();
        value.getAsJsonArray().forEach(element -> steps.add(element.getAsJsonObject()));
        return steps;
    }

    /**
     * The step at that address (live).
     *
     * @throws IndexOutOfBoundsException no such branch or step
     */
    public JsonObject step(StepAddress address) {
        return steps(address.branch(), address.section()).get(address.index());
    }

    /**
     * The address of every step, in the order of the editor tree: the main sections, the secondary outputs (their
     * process steps then their out step) right after the output, the run-end actions last.
     */
    public List<StepAddress> stepAddresses() {
        List<StepAddress> addresses = new ArrayList<>();
        for (Section section : Section.values()) {
            addAddresses(StepAddress.MAIN, section, addresses);
            if (section == Section.OUT) {
                for (int branch = 0; branch < branchCount(); branch++) {
                    for (Section own : BRANCH_SECTIONS) {
                        addAddresses(branch, own, addresses);
                    }
                }
            }
        }
        return addresses;
    }

    private void addAddresses(int branch, Section section, List<StepAddress> addresses) {
        int size = steps(branch, section).size();
        for (int i = 0; i < size; i++) {
            addresses.add(new StepAddress(branch, section, i));
        }
    }

    /** The object that holds the section of the branch: the pipeline itself, or the secondary output. */
    private JsonObject container(int branch, Section section) {
        if (branch == StepAddress.MAIN) {
            return root;
        }
        if (!BRANCH_SECTIONS.contains(section)) {
            throw new IllegalArgumentException("no " + section + " step in a secondary output");
        }
        return branch(branch);
    }

    /** What a saved pipeline lacks to be useful: not blocking, the save only warns (same rules as the engine). */
    public enum Gap {
        /** no input step: there is nothing to list */
        NO_INPUT("pipeline.no-input"),
        /** neither output nor process step (analyse steps never count): nothing is done with the files */
        DOES_NOTHING("pipeline.does-nothing");

        private final String messageKey;

        Gap(String messageKey) {
            this.messageKey = messageKey;
        }

        /** The localized sentence, the one the engine gives when it refuses such a pipeline. */
        public String message() {
            return ResourcesEngine.getString(messageKey);
        }
    }

    /** The parts missing from the pipeline, empty when it is complete. */
    public List<Gap> gaps() {
        List<Gap> gaps = new ArrayList<>();
        if (steps(Section.IN).isEmpty()) {
            gaps.add(Gap.NO_INPUT);
        }
        if (steps(Section.OUT).isEmpty() && steps(Section.PROCESS).isEmpty()) {
            gaps.add(Gap.DOES_NOTHING);
        }
        return gaps;
    }

    /** The output holds at most one step (spec desktop-ui §3). */
    public boolean canAdd(Section section) {
        return canAdd(StepAddress.MAIN, section);
    }

    /** The output of a branch holds at most one step. */
    public boolean canAdd(int branch, Section section) {
        return section != Section.OUT || steps(branch, Section.OUT).isEmpty();
    }

    /**
     * Adds a step of this action at the end of the section: "plugin" (left out for an embedded action),
     * "action" and an empty "actionConfig".
     *
     * @throws IllegalStateException the output already has a step
     */
    public JsonObject addStep(Section section, CatalogAction action) {
        return addStep(StepAddress.MAIN, section, action);
    }

    /**
     * Like {@link #addStep(Section, CatalogAction)}, in a branch: a process step or the out step of a secondary output.
     *
     * @throws IllegalArgumentException a section the branch does not have
     */
    public JsonObject addStep(int branch, Section section, CatalogAction action) {
        if (!canAdd(branch, section)) {
            throw new IllegalStateException("the output already has a step");
        }
        JsonObject container = container(branch, section);
        JsonObject step = new JsonObject();
        if (!action.isEmbedded()) {
            step.addProperty("plugin", action.pluginName());
        }
        step.addProperty("action", action.actionCode());
        step.add("actionConfig", new JsonObject());
        if (section == Section.OUT) {
            container.add(section.jsonName(), step);
        } else {
            JsonElement value = container.get(section.jsonName());
            if (value == null || value.isJsonNull()) {
                value = new JsonArray();
                container.add(section.jsonName(), value);
            }
            value.getAsJsonArray().add(step);
        }
        modified = true;
        return step;
    }

    /** The output step never moves; a list step moves within its list. */
    public boolean canMove(Section section, int index, int delta) {
        return canMove(StepAddress.main(section, index), delta);
    }

    /** Like {@link #canMove(Section, int, int)}, in any branch: a step never leaves its list. */
    public boolean canMove(StepAddress address, int delta) {
        int size = steps(address.branch(), address.section()).size();
        int index = address.index();
        int target = index + delta;
        return address.section() != Section.OUT && index >= 0 && index < size && target >= 0 && target < size;
    }

    /** Moves the step by delta places (-1: up, +1: down); no effect when it cannot move. */
    public void moveStep(Section section, int index, int delta) {
        moveStep(StepAddress.main(section, index), delta);
    }

    /** Like {@link #moveStep(Section, int, int)}, in any branch. */
    public void moveStep(StepAddress address, int delta) {
        if (delta == 0 || !canMove(address, delta)) {
            return;
        }
        JsonObject container = container(address.branch(), address.section());
        String member = address.section().jsonName();
        JsonArray array = container.getAsJsonArray(member);
        JsonElement step = array.remove(address.index());
        List<JsonElement> elements = new ArrayList<>(array.asList());
        elements.add(address.index() + delta, step);
        JsonArray moved = new JsonArray();
        elements.forEach(moved::add);
        container.add(member, moved); // same key: keeps its place among the members
        modified = true;
    }

    /** An emptied list stays in the file; the output step is removed with its "outStep" member. */
    public void removeStep(Section section, int index) {
        removeStep(StepAddress.main(section, index));
    }

    /** Like {@link #removeStep(Section, int)}, in any branch: removing the out step of a branch leaves it without. */
    public void removeStep(StepAddress address) {
        int index = address.index();
        if (index < 0 || index >= steps(address.branch(), address.section()).size()) {
            throw new IndexOutOfBoundsException(index);
        }
        JsonObject container = container(address.branch(), address.section());
        if (address.section() == Section.OUT) {
            container.remove(address.section().jsonName());
        } else {
            container.getAsJsonArray(address.section().jsonName()).remove(index);
        }
        modified = true;
    }

    // ---- secondary outputs (spec secondary-outputs §2, §8) ----

    /** The secondary outputs, 0 when there are none. */
    public int branchCount() {
        JsonArray branches = branchArray();
        return branches == null ? 0 : branches.size();
    }

    private JsonArray branchArray() {
        JsonElement value = root.get(SECONDARY_OUTPUTS);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : null;
    }

    /** @throws IndexOutOfBoundsException no such secondary output */
    private JsonObject branch(int index) {
        JsonArray branches = branchArray();
        if (branches == null || index < 0 || index >= branches.size()) {
            throw new IndexOutOfBoundsException(index);
        }
        return branches.get(index).getAsJsonObject();
    }

    /** The name of the secondary output, stripped; "" when it has none. */
    public String branchName(int index) {
        JsonElement name = branch(index).get(BRANCH_NAME);
        return name != null && name.isJsonPrimitive() ? name.getAsString().strip() : "";
    }

    /** Renames the secondary output (stripped): blank removes the name (a problem), the same name rewrites nothing. */
    public void setBranchName(int index, String name) {
        JsonObject branch = branch(index);
        String stripped = name == null ? "" : name.strip();
        if (stripped.equals(branchName(index)) && (!stripped.isEmpty() || !branch.has(BRANCH_NAME))) {
            return;
        }
        if (stripped.isEmpty()) {
            branch.remove(BRANCH_NAME);
        } else {
            branch.addProperty(BRANCH_NAME, stripped);
        }
        modified = true;
    }

    /** What an error of the secondary output does: fail when absent (or unknown: a {@link BranchProblem}). */
    public SecondaryOutputConfig.OnError onError(int index) {
        JsonElement value = branch(index).get(ON_ERROR);
        return value != null && value.isJsonPrimitive() && "warn".equals(value.getAsString())
                ? SecondaryOutputConfig.OnError.WARN : SecondaryOutputConfig.OnError.FAIL;
    }

    /** Fail, the default, removes the member; warn is written. The same value as now rewrites nothing. */
    public void setOnError(int index, SecondaryOutputConfig.OnError onError) {
        JsonObject branch = branch(index);
        JsonElement current = branch.get(ON_ERROR);
        String name = onError.name().toLowerCase(Locale.ROOT);
        if (current == null && onError == SecondaryOutputConfig.OnError.FAIL
                || current != null && current.isJsonPrimitive() && name.equals(current.getAsString())) {
            return;
        }
        if (onError == SecondaryOutputConfig.OnError.FAIL) {
            branch.remove(ON_ERROR);
        } else {
            branch.addProperty(ON_ERROR, name);
        }
        modified = true;
    }

    /** At most {@link PipelineChecks#MAX_SECONDARY_OUTPUTS} secondary outputs. */
    public boolean canAddBranch() {
        return branchCount() < PipelineChecks.MAX_SECONDARY_OUTPUTS;
    }

    /**
     * Adds a secondary output at the end, with this name (stripped) and nothing else: no step yet, fail on error.
     *
     * @return its index
     * @throws IllegalStateException there are already {@link PipelineChecks#MAX_SECONDARY_OUTPUTS}
     */
    public int addBranch(String name) {
        if (!canAddBranch()) {
            throw new IllegalStateException("already " + PipelineChecks.MAX_SECONDARY_OUTPUTS + " secondary outputs");
        }
        JsonArray branches = branchArray();
        if (branches == null) {
            branches = new JsonArray();
            root.add(SECONDARY_OUTPUTS, branches);
        }
        JsonObject branch = new JsonObject();
        String stripped = name == null ? "" : name.strip();
        if (!stripped.isEmpty()) {
            branch.addProperty(BRANCH_NAME, stripped);
        }
        branches.add(branch);
        modified = true;
        return branches.size() - 1;
    }

    /** Removes the secondary output with its steps; the member goes with the last one (the pipeline as before). */
    public void removeBranch(int index) {
        branch(index);
        JsonArray branches = branchArray();
        branches.remove(index);
        if (branches.isEmpty()) {
            root.remove(SECONDARY_OUTPUTS);
        }
        modified = true;
    }

    /** A secondary output moves within the list (they run in order). */
    public boolean canMoveBranch(int index, int delta) {
        int size = branchCount();
        int target = index + delta;
        return index >= 0 && index < size && target >= 0 && target < size;
    }

    /** Moves the secondary output by delta places (-1: up, +1: down); no effect when it cannot move. */
    public void moveBranch(int index, int delta) {
        if (delta == 0 || !canMoveBranch(index, delta)) {
            return;
        }
        List<JsonElement> branches = new ArrayList<>(branchArray().asList());
        branches.add(index + delta, branches.remove(index));
        JsonArray moved = new JsonArray();
        branches.forEach(moved::add);
        root.add(SECONDARY_OUTPUTS, moved); // same key: keeps its place among the members
        modified = true;
    }

    /**
     * What is wrong with the secondary outputs as a whole, in order: the engine's refusals (blocking) and the
     * file.write outputs that would delete the source (a warning). The problems of their steps are in {@link #validate}.
     */
    public List<BranchProblem> branchProblems() {
        List<BranchProblem> problems = new ArrayList<>();
        int count = branchCount();
        int max = PipelineChecks.MAX_SECONDARY_OUTPUTS;
        if (count > max) {
            problems.add(new BranchProblem(max, BranchProblem.Kind.TOO_MANY,
                    ResourcesEngine.getString("secondary.too-many", max, count)));
        }
        Set<String> names = new HashSet<>();
        for (int i = 0; i < count; i++) {
            String name = branchName(i);
            String label = name.isEmpty() ? "#" + (i + 1) : name;
            String quoted = name.isEmpty() ? label : "\"" + name + "\""; // as the engine tells it for onError
            String quotedLabel = name.isEmpty() ? label : ResourcesEngine.getString("editor.secondary.quoted", name);
            if (name.isEmpty()) {
                problems.add(new BranchProblem(i, BranchProblem.Kind.NAME_MISSING,
                        ResourcesEngine.getString("secondary.name.missing", i + 1)));
            } else if (!names.add(name.toLowerCase(Locale.ROOT))) {
                problems.add(new BranchProblem(i, BranchProblem.Kind.NAME_DUPLICATE,
                        ResourcesEngine.getString("secondary.name.duplicate", i + 1, name)));
            }
            JsonElement onError = branch(i).get(ON_ERROR);
            if (onError != null && !onError.isJsonNull() && !isKnownOnError(onError)) {
                problems.add(new BranchProblem(i, BranchProblem.Kind.ON_ERROR_UNKNOWN,
                        ResourcesEngine.getString("secondary.on-error.unknown", quoted,
                                onError.isJsonPrimitive() ? onError.getAsString() : onError.toString())));
            }
            List<JsonObject> out = steps(i, Section.OUT);
            if (out.isEmpty()) {
                problems.add(new BranchProblem(i, BranchProblem.Kind.OUT_MISSING,
                        ResourcesEngine.getString("secondary.out.missing", label)));
            } else if (deletesSource(out.getFirst())) {
                problems.add(new BranchProblem(i, BranchProblem.Kind.SOURCE_KEPT,
                        ResourcesEngine.getString("editor.secondary.source-kept", quotedLabel)));
            }
        }
        return problems;
    }

    /** Like the engine: a string, "fail" or "warn". */
    private static boolean isKnownOnError(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                && ("fail".equals(value.getAsString()) || "warn".equals(value.getAsString()));
    }

    /** A built-in file.write step, or a write of the remote plugin, whose "deleteSource" is on. */
    private static boolean deletesSource(JsonObject step) {
        JsonElement deleteSource = get(step, List.of("actionConfig", "deleteSource"));
        return (isEmbeddedAction(step, FILE_WRITE) || isPluginAction(step, REMOTE_PLUGIN, REMOTE_WRITES))
                && deleteSource != null && deleteSource.isJsonPrimitive() && deleteSource.getAsBoolean();
    }

    /** The step runs one of these actions of this plugin. */
    private static boolean isPluginAction(JsonObject step, String pluginName, Set<String> codes) {
        JsonElement plugin = step.get("plugin");
        JsonElement action = step.get("action");
        return plugin != null && plugin.isJsonPrimitive() && pluginName.equals(plugin.getAsString())
                && action != null && action.isJsonPrimitive() && codes.contains(action.getAsString());
    }

    // ---- exclusions ("always ignore" in the plan view) ----

    private static final String FILE_READ = "file.read";
    private static final String FILE_WRITE = "file.write";
    /** The remote plugin, whose writes honour "deleteSource" as file.write does (a kept source is never deleted). */
    private static final String REMOTE_PLUGIN = "com.copybot.plugin.remote";
    private static final Set<String> REMOTE_WRITES = Set.of("sftp.write", "ftp.write", "s3.write");

    /**
     * What {@link #exclude} did.
     *
     * @param added     the globs added, in order (a glob already there is not added again)
     * @param uncovered the files no file.read step of the pipeline lists: nothing could exclude them
     */
    public record Exclusion(List<String> added, List<Path> uncovered) {
    }

    /**
     * Excludes these files for good: each one is added to the "exclude" globs of every file.read input step that
     * lists it (a file under its "path", at the first level only when "recursive" is false), as the glob that
     * matches this file alone ({@link FileReadAction#excludeGlob}).
     */
    public Exclusion exclude(Collection<Path> files) {
        List<String> added = new ArrayList<>();
        List<Path> uncovered = new ArrayList<>();
        for (Path file : files) {
            Path absolute = file.toAbsolutePath().normalize();
            boolean covered = false;
            for (JsonObject step : steps(Section.IN)) {
                Optional<Path> relative = listedBy(step, absolute);
                if (relative.isPresent()) {
                    covered = true;
                    String glob = FileReadAction.excludeGlob(relative.get());
                    if (addExclude(step, glob)) {
                        added.add(glob);
                    }
                }
            }
            if (!covered) {
                uncovered.add(file);
            }
        }
        return new Exclusion(List.copyOf(added), List.copyOf(uncovered));
    }

    /** The file relative to the "path" of this step when it is a file.read step that lists it, empty otherwise. */
    private static Optional<Path> listedBy(JsonObject step, Path file) {
        JsonElement path = get(step, List.of("actionConfig", "path"));
        if (!isFileRead(step) || path == null || !path.isJsonPrimitive() || path.getAsString().isBlank()) {
            return Optional.empty();
        }
        Path root;
        try {
            root = Path.of(path.getAsString()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return Optional.empty();
        }
        if (!file.startsWith(root) || file.equals(root)) {
            return Optional.empty();
        }
        Path relative = root.relativize(file);
        JsonElement recursive = get(step, List.of("actionConfig", "recursive"));
        boolean firstLevelOnly = recursive != null && recursive.isJsonPrimitive()
                && recursive.getAsJsonPrimitive().isBoolean() && !recursive.getAsBoolean();
        return firstLevelOnly && relative.getNameCount() > 1 ? Optional.empty() : Optional.of(relative);
    }

    /** Adds the glob to the step's "exclude" list (created when absent); false when it is already there. */
    private boolean addExclude(JsonObject step, String glob) {
        JsonObject config = step.getAsJsonObject("actionConfig");
        JsonElement exclude = config.get("exclude");
        if (exclude == null || !exclude.isJsonArray()) {
            exclude = new JsonArray();
            config.add("exclude", exclude);
        }
        for (JsonElement existing : exclude.getAsJsonArray()) {
            if (existing.isJsonPrimitive() && existing.getAsString().equalsIgnoreCase(glob)) {
                return false; // the globs are case-insensitive
            }
        }
        exclude.getAsJsonArray().add(glob);
        modified = true;
        return true;
    }

    // ---- fields ----

    /** An advanced field: labels in the UI bundle, "editor.advanced.&lt;name&gt;" and ".description". */
    private static ConfigField advanced(String name, FieldKind kind, ConfigField element) {
        return new ConfigField(name, name, kind, false, null, Set.of(),
                "editor.advanced." + name, "editor.advanced." + name + ".description", List.of(), List.of(), element);
    }

    /** The text of a schema field of the step's actionConfig: "" when absent, one line per list element. */
    public String configText(JsonObject step, ConfigField field) {
        return text(get(step, configPath(field)), field);
    }

    /**
     * Sets a schema field of the step's actionConfig from its text: blank removes it (and the objects it
     * leaves empty inside actionConfig); the same value as now rewrites nothing.
     *
     * @throws IllegalArgumentException not a number, not a boolean, a record or a list of records
     */
    public void setConfigText(JsonObject step, ConfigField field, String text) {
        setText(step, configPath(field), field, text, false);
    }

    /** The text of one of the {@link #ADVANCED_FIELDS} of the step. */
    public String advancedText(JsonObject step, ConfigField field) {
        return text(get(step, List.of(field.name())), field);
    }

    /**
     * Like {@link #setConfigText}; an integer stays within the int range (an Integer of PipelineStepConfig).
     *
     * @throws IllegalArgumentException also for a negative time limit (the engine refuses it)
     */
    public void setAdvancedText(JsonObject step, ConfigField field, String text) {
        if (TIMEOUT.equals(field.name()) && text != null && !text.isBlank()) {
            JsonElement value = valueOf(field, text, true); // a number, or the exception of one that is not
            if (value.getAsBigDecimal().signum() < 0) {
                throw new IllegalArgumentException(text);
            }
        }
        setText(step, List.of(field.name()), field, text, true);
    }

    /** The "Advanced" fields of a step of the section: {@link #ADVANCED_FIELDS}, but a time limit for a run-end action. */
    public static List<ConfigField> advancedFields(Section section) {
        return section == Section.RUN_END ? RUN_END_ADVANCED_FIELDS : ADVANCED_FIELDS;
    }

    /** The "Advanced" fields of the step at that address: a step of a secondary output has those of its section. */
    public static List<ConfigField> advancedFields(StepAddress address) {
        return advancedFields(address.section());
    }

    /** The JSON value of a schema field of the step's actionConfig, null when absent. */
    public JsonElement configValue(JsonObject step, ConfigField field) {
        return get(step, configPath(field));
    }

    /** Pretty JSON of any element (a step, a list of records...), for a read-only display; "" for null. */
    public static String json(JsonElement element) {
        return element == null ? "" : GSON.toJson(element);
    }

    private static List<String> configPath(ConfigField field) {
        List<String> path = new ArrayList<>();
        path.add("actionConfig");
        path.addAll(List.of(field.path().split("\\.")));
        return path;
    }

    private static JsonElement get(JsonObject base, List<String> path) {
        JsonElement current = base;
        for (String member : path) {
            if (current == null || !current.isJsonObject()) {
                return null;
            }
            current = current.getAsJsonObject().get(member);
        }
        return current == null || current.isJsonNull() ? null : current;
    }

    private static String text(JsonElement value, ConfigField field) {
        if (value == null) {
            return "";
        }
        if (field.kind() == FieldKind.LIST && value.isJsonArray()) {
            List<String> lines = new ArrayList<>();
            for (JsonElement element : value.getAsJsonArray()) {
                lines.add(element.isJsonPrimitive() ? element.getAsString() : element.toString());
            }
            return String.join("\n", lines);
        }
        return value.isJsonPrimitive() ? value.getAsString() : value.toString();
    }

    private void setText(JsonObject base, List<String> path, ConfigField field, String text, boolean intRange) {
        String input = text == null ? "" : text;
        if (normalized(field, input).equals(normalized(field, text(get(base, path), field)))) {
            return; // the text shown, untouched: not even parsed (a value invalid in the file stays as is)
        }
        JsonElement value = valueOf(field, input, intRange);
        if (text(value, field).equals(text(get(base, path), field))) {
            return; // same value: nothing is rewritten ("8" stays 8, a list keeps its layout)
        }
        if (value == null) {
            remove(base, path);
        } else {
            JsonObject parent = base;
            for (String member : path.subList(0, path.size() - 1)) {
                JsonElement child = parent.get(member);
                if (child == null || !child.isJsonObject()) {
                    child = new JsonObject();
                    parent.add(member, child);
                }
                parent = child.getAsJsonObject();
            }
            parent.add(path.getLast(), value);
        }
        modified = true;
    }

    /** Removes the member and the objects it leaves empty, never the base nor its first level ("actionConfig"). */
    private static void remove(JsonObject base, List<String> path) {
        List<JsonObject> parents = new ArrayList<>();
        JsonObject parent = base;
        for (String member : path.subList(0, path.size() - 1)) {
            JsonElement child = parent.get(member);
            if (child == null || !child.isJsonObject()) {
                return;
            }
            parents.add(parent);
            parent = child.getAsJsonObject();
        }
        parent.remove(path.getLast());
        for (int i = parents.size() - 1; i >= 1 && parent.isEmpty(); i--) {
            parents.get(i).remove(path.get(i));
            parent = parents.get(i);
        }
    }

    /** A text as {@link #valueOf} reads it: stripped; for a list, its non-blank lines stripped. */
    private static String normalized(ConfigField field, String text) {
        if (field.kind() == FieldKind.LIST) {
            return String.join("\n", text.lines().map(String::strip).filter(line -> !line.isEmpty()).toList());
        }
        return text.strip();
    }

    /**
     * The JSON value of a text, null for a blank one. An integer is within the long range: the schema does
     * not tell an int component from a long one (the engine refuses an int out of range when it loads the
     * configuration); within the int range when {@code intRange}.
     */
    private static JsonElement valueOf(ConfigField field, String text, boolean intRange) {
        if (field.kind() == FieldKind.LIST) {
            if (field.elementSchema() == null || field.elementSchema().kind() == FieldKind.RECORD
                    || field.elementSchema().kind() == FieldKind.LIST) {
                throw new IllegalArgumentException(field.path() + " cannot be edited as text");
            }
            JsonArray array = new JsonArray();
            for (String line : text.split("\\R")) {
                if (!line.isBlank()) {
                    array.add(valueOf(field.elementSchema(), line.strip(), intRange));
                }
            }
            return array.isEmpty() ? null : array;
        }
        String value = text.strip();
        if (value.isEmpty()) {
            return null;
        }
        return switch (field.kind()) {
            case BOOLEAN -> switch (value.toLowerCase(Locale.ROOT)) {
                case "true" -> new JsonPrimitive(true);
                case "false" -> new JsonPrimitive(false);
                default -> throw new IllegalArgumentException(value);
            };
            case INTEGER -> { // "8" or "8.0"
                try {
                    BigDecimal number = new BigDecimal(value);
                    yield new JsonPrimitive(intRange ? number.intValueExact() : number.longValueExact());
                } catch (NumberFormatException | ArithmeticException e) {
                    throw new IllegalArgumentException(value, e);
                }
            }
            case DECIMAL -> {
                try {
                    yield new JsonPrimitive(new BigDecimal(value));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(value, e);
                }
            }
            case RECORD, LIST -> throw new IllegalArgumentException(field.path() + " cannot be edited as text");
            case STRING, PATH, ENUM -> new JsonPrimitive(value);
        };
    }

    // ---- validation ----

    /**
     * The required fields left empty (spec desktop-ui §3), for the steps whose action is loaded: a required
     * field of a record counts only when the record is present. A step without action is a problem too
     * (field path "action"), and so are the conditions of a run-end action the engine refuses (field path "when").
     * The steps of the secondary outputs too, in the order of {@link #stepAddresses}; what is wrong with a secondary
     * output as a whole is in {@link #branchProblems}.
     */
    public List<Problem> validate(StepCatalog catalog) {
        List<Problem> problems = new ArrayList<>();
        for (StepAddress address : stepAddresses()) {
            JsonObject step = step(address);
            JsonElement action = step.get("action");
            if (action == null || !action.isJsonPrimitive() || action.getAsString().isBlank()) {
                problems.add(new Problem(address, "action"));
                continue;
            }
            catalog.find(address.section(), step).flatMap(CatalogAction::configSchema).ifPresent(schema ->
                    checkRequired(step, schema.fields(), address, problems));
            if (address.section() == Section.RUN_END && invalidWhen(step)) {
                problems.add(new Problem(address, WHEN));
            }
        }
        return problems;
    }

    /** A reference to a secret not defined on this machine: the step at that address, the secret's name. */
    public record UnknownSecret(StepAddress address, String name) {

        /** A secret of the step at index of a section of the main pipeline. */
        public UnknownSecret(Section section, int index, String name) {
            this(StepAddress.main(section, index), name);
        }

        public Section section() {
            return address.section();
        }

        public int index() {
            return address.index();
        }
    }

    /**
     * The secrets the action configurations refer to ({@code ${secret:name}} in any text value) that are not among
     * these names: not blocking (a pipeline may be shared with a machine where they are defined), the save only warns.
     * The steps of the secondary outputs too.
     */
    public List<UnknownSecret> unknownSecrets(Collection<String> definedNames) {
        List<UnknownSecret> unknown = new ArrayList<>();
        for (StepAddress address : stepAddresses()) {
            Set<String> names = new LinkedHashSet<>();
            collectSecretNames(step(address).get("actionConfig"), names);
            for (String name : names) {
                if (!definedNames.contains(name)) {
                    unknown.add(new UnknownSecret(address, name));
                }
            }
        }
        return unknown;
    }

    private static void collectSecretNames(JsonElement element, Set<String> names) {
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonObject()) {
            element.getAsJsonObject().entrySet().forEach(member -> collectSecretNames(member.getValue(), names));
        } else if (element.isJsonArray()) {
            element.getAsJsonArray().forEach(item -> collectSecretNames(item, names));
        } else if (element.getAsJsonPrimitive().isString()) {
            names.addAll(SecretField.secretNames(element.getAsString()));
        }
    }

    private static void checkRequired(JsonObject step, List<ConfigField> fields, StepAddress address,
                                      List<Problem> problems) {
        for (ConfigField field : fields) {
            JsonElement value = get(step, configPath(field));
            boolean empty = value == null || (value.isJsonPrimitive() && value.getAsString().isBlank())
                    || (value.isJsonArray() && value.getAsJsonArray().isEmpty());
            if (field.required() && empty) {
                problems.add(new Problem(address, field.path()));
            }
            if (field.kind() == FieldKind.RECORD && value != null && value.isJsonObject()) {
                checkRequired(step, field.children(), address, problems);
            }
        }
    }
}
