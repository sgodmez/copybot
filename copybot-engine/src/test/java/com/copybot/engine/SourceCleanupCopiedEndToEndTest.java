package com.copybot.engine;

import com.copybot.engine.ControlFakes.FakeAction;
import com.copybot.engine.cleanup.CleanupCounts;
import com.copybot.engine.cleanup.PendingDeletions;
import com.copybot.engine.pipeline.CleanupAge;
import com.copybot.engine.pipeline.ItemStatus;
import com.copybot.engine.pipeline.PipelineConfig;
import com.copybot.engine.pipeline.PipelineStatus;
import com.copybot.engine.pipeline.SourceCleanupConfig;
import com.copybot.engine.pipeline.WorkItemExecution;
import com.copybot.engine.resume.ResumeContext;
import com.copybot.engine.resume.ResumeMode;
import com.copybot.engine.resume.ResumeStateStore;
import com.copybot.plugin.api.action.IInAction;
import com.copybot.plugin.api.action.IOutAction;
import com.copybot.plugin.api.action.IProcessAction;
import com.copybot.plugin.api.action.IRunEndAction;
import com.copybot.plugin.api.action.RunEndContext;
import com.copybot.plugin.api.action.RunOutcome;
import com.copybot.plugin.api.action.RunReport;
import com.copybot.plugin.api.action.WorkItem;
import com.copybot.plugin.api.action.WriteContext;
import com.copybot.plugin.api.action.WriteResult;
import com.copybot.resources.ResourcesEngine;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "copiedAfter" in the engine (spec delete-source-by-age §5, §6): the mark before the main output, the pending list,
 * the deletion pass at the end of a copy run. Real file.read -> file.write pipelines on temporary folders; the ages
 * come from the modification dates of the files, or from a pending list written by hand with an old copy day.
 */
public class SourceCleanupCopiedEndToEndTest {

    private static final Path CONFIG = Path.of("./src/test/resources/com/copybot/engine/config.json");

    @TempDir
    Path tempDir;

    Path card;
    Path nas;
    final LocalDate today = LocalDate.now(ZoneId.systemDefault());

    @BeforeAll
    static void loadPlugins() {
        CopybotEngine.create(Optional.of(CONFIG)).close();
    }

    @BeforeEach
    void folders() throws IOException {
        card = Files.createDirectories(tempDir.resolve("card"));
        nas = tempDir.resolve("nas");
    }

    // ---- helpers ----

    private Path photo(String name, int daysAgo) throws IOException {
        Path file = Files.writeString(card.resolve(name), name);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(daysAgo, ChronoUnit.DAYS)));
        return file;
    }

    private static String json(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    private Path pipeline(String age, String extra) throws IOException {
        return pipeline(age, extra, "\"inSteps\": [ { \"action\": \"file.read\", \"actionConfig\": { \"path\": \""
                + json(card) + "\" } } ],");
    }

    private Path pipeline(String age, String extra, String inSteps) throws IOException {
        String ageField = age == null ? "" : ", \"age\": \"" + age + "\"";
        return Files.writeString(tempDir.resolve("sd.json"), """
                {
                  %s
                  "outStep": { "action": "file.write", "actionConfig": { "outPattern": "%s/{name}" } },
                  "resume": { "mode": "state" },
                  "sourceCleanup": { "copiedAfter": { "days": 30%s } }%s
                }
                """.formatted(inSteps, json(nas), ageField, extra));
    }

    private Path pendingFile() {
        return PendingDeletions.forPipeline(tempDir.resolve("sd.json"));
    }

    private static String location(Path file) {
        return file.toAbsolutePath().normalize().toString();
    }

    /** A line of the pending list for this file as it is now, copied on that day. */
    private static String line(LocalDate copied, Path file) throws IOException {
        return copied + "\t" + Files.getLastModifiedTime(file).toInstant() + "\t" + Files.size(file) + "\t"
                + location(file) + "\n";
    }

    private List<String> pendingLines() throws IOException {
        return Files.exists(pendingFile()) ? Files.readAllLines(pendingFile(), StandardCharsets.UTF_8) : List.of();
    }

    /** The executor CopybotEngine.run builds for this pipeline file. */
    private static MainExecutor executor(Path pipeline) {
        PipelineConfig config = PipelineReader.read(pipeline);
        ResumeContext resume = config.resumeMode() == ResumeMode.NONE ? null
                : new ResumeContext(config.resumeMode(), ResumeStateStore.forPipeline(pipeline));
        MainExecutor exec = new MainExecutor(config, null, ControlFakes.registry(Map.of("disk:*", 1000)), resume,
                pipeline);
        exec.setOutPatternStore(ResumeStateStore.forPipeline(pipeline));
        return exec;
    }

    private static MainExecutor run(Path pipeline) {
        MainExecutor exec = executor(pipeline);
        exec.run();
        return exec;
    }

    // ---- tests ----

    @Test
    public void recentCopiedFileIsKeptAndListed() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);

        MainExecutor exec = run(pipeline(null, ""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertTrue(Files.exists(nas.resolve("IMG_01.JPG")), "copied");
        assertTrue(Files.exists(photo), "not old enough: kept");
        assertEquals(List.of(line(today, photo).strip()), pendingLines());
        assertEquals(new CleanupCounts(0, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void oldFileCopiedTodayIsDeletedAtRunEnd() throws IOException {
        Path photo = photo("IMG_01.JPG", 40);
        Path recent = photo("IMG_02.JPG", 2);

        MainExecutor exec = run(pipeline("file", ""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertTrue(Files.exists(nas.resolve("IMG_01.JPG")), "copied first");
        assertFalse(Files.exists(photo), "old enough by its date: deleted in the pass of the same run");
        assertTrue(Files.exists(recent));
        assertEquals(List.of(line(today, recent).strip()), pendingLines(), "the deleted file's line is removed");
        assertEquals(new CleanupCounts(1, 0, 0), exec.getState().getCleanupCounts());
        WorkItemExecution item = exec.getState().getWorkItems().stream()
                .filter(e -> e.getWorkItem().getNameDisplay().equals("IMG_01.JPG")).findFirst().orElseThrow();
        assertTrue(item.isSourceDeletedByCleanup());
    }

    @Test
    public void pendingLineDeletedWhenOldEnoughByCopyDay() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        Files.writeString(pendingFile(), line(today.minusDays(31), photo));

        MainExecutor exec = run(pipeline("copy", ""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertFalse(Files.exists(photo), "copied 31 days ago: deleted");
        assertFalse(Files.exists(pendingFile()), "an empty list deletes the file");
        assertEquals(new CleanupCounts(1, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void pendingLineKeptWhenNotOldEnough() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        String line = line(today.minusDays(29), photo);
        Files.writeString(pendingFile(), line);

        MainExecutor exec = run(pipeline("copy", ""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertTrue(Files.exists(photo));
        assertEquals(List.of(line.strip()), pendingLines(), "the first copy day stays");
    }

    @Test
    public void vanishedSourceDropsLine() throws IOException {
        Path gone = photo("GONE.JPG", 40);
        String goneLine = line(today.minusDays(31), gone);
        Files.delete(gone); // deleted by hand between two runs
        Path photo = photo("IMG_01.JPG", 1);
        Files.writeString(pendingFile(), goneLine);

        MainExecutor exec = run(pipeline("copy", ""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertEquals(List.of(line(today, photo).strip()), pendingLines());
        assertEquals(new CleanupCounts(0, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void anotherFileAtTheSamePlaceDropsLineWithoutDeleting() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        String line = today.minusDays(31) + "\t" + Instant.parse("2020-01-01T00:00:00Z") + "\t"
                + Files.size(photo) + "\t" + location(photo) + "\n";
        Files.writeString(pendingFile(), line);

        MainExecutor exec = run(pipeline("copy", ""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertTrue(Files.exists(photo), "another file (counter reset): never deleted");
        // the old line is dropped, the copy of this run is listed: today's day
        assertEquals(List.of(line(today, photo).strip()), pendingLines());
    }

    @Test
    public void listingFailureKeepsPendingAndDeletesNothing() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        Path other = photo("IMG_02.JPG", 1);
        // the second line is not listed: it would be removed after a complete listing
        String lines = line(today.minusDays(31), photo) + today.minusDays(31) + "\t2020-01-01T00:00:00Z\t5\t"
                + location(tempDir.resolve("unplugged").resolve("x.jpg")) + "\n";
        Files.writeString(pendingFile(), lines);
        Path missing = tempDir.resolve("unplugged");
        String inSteps = "\"inSteps\": [ { \"action\": \"file.read\", \"actionConfig\": { \"path\": \"" + json(card)
                + "\" } }, { \"action\": \"file.read\", \"actionConfig\": { \"path\": \"" + json(missing)
                + "\" } } ],";

        MainExecutor exec = run(pipeline("copy", "", inSteps));

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertTrue(Files.exists(photo), "no deletion after a listing failure");
        assertTrue(Files.exists(other));
        assertEquals(lines, Files.readString(pendingFile()), "the list is left as it was");
    }

    @Test
    public void listingFailureListsTheCopiesButDeletesAndRemovesNothing() throws IOException {
        Path photo = photo("IMG_01.JPG", 40);
        // a line of the listed folder whose file is gone: removed by a complete pass, kept after a listing failure
        String goneLine = today.minusDays(31) + "\t2020-01-01T00:00:00Z\t5\t" + location(card.resolve("GONE.JPG"));
        Files.writeString(pendingFile(), goneLine + "\n");
        String inSteps = "\"inSteps\": [ { \"action\": \"file.read\", \"actionConfig\": { \"path\": \"" + json(card)
                + "\" } }, { \"action\": \"file.read\", \"actionConfig\": { \"path\": \""
                + json(tempDir.resolve("unplugged")) + "\" } } ],";
        Path pipeline = Files.writeString(pipeline("file", "", inSteps),
                Files.readString(tempDir.resolve("sd.json")).replace("\"resume\": { \"mode\": \"state\" },", ""));

        MainExecutor exec = run(pipeline);

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertTrue(Files.exists(nas.resolve("IMG_01.JPG")), "the other input copied");
        assertTrue(Files.exists(photo), "no deletion after a listing failure, even old enough");
        assertEquals(List.of(goneLine, line(today, photo).strip()), pendingLines(),
                "the proven copy is listed, no line removed");
        assertEquals(new CleanupCounts(0, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void aLineOfAFolderNotListedInThisRunIsKept() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        // the input pointed elsewhere for one run: the lines of the other folder wait for it
        Path otherCard = Files.createDirectories(tempDir.resolve("other card"));
        String otherLine = today.minusDays(31) + "\t2020-01-01T00:00:00Z\t5\t" + location(otherCard.resolve("A.JPG"));
        Files.writeString(pendingFile(), otherLine + "\n");

        MainExecutor exec = run(pipeline("copy", ""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertEquals(List.of(otherLine, line(today, photo).strip()), pendingLines());
    }

    @Test
    public void theLinesOfAnotherDeviceAreKept() throws IOException {
        Instant old = Instant.now().minus(40, ChronoUnit.DAYS);
        Path pending = tempDir.resolve("p.pending.tsv");
        String otherDevice = today.minusDays(31) + "\t2020-01-01T00:00:00Z\t3\tmtp://other/DCIM/IMG_09.JPG";
        String goneHere = today.minusDays(31) + "\t2020-01-01T00:00:00Z\t3\tmtp://dev/DCIM/IMG_09.JPG";
        Files.writeString(pending, otherDevice + "\n" + goneHere + "\n");
        MainExecutor exec = ControlFakes.singlePhase(new RemoteIn(old, name -> { }, "IMG_01.JPG"),
                new FakeOut((item, context) -> WriteResult.written(null)), // writes without requesting
                ControlFakes.registry(Map.of("disk:*", 1000)));
        exec.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(30, null), null), pending);

        exec.run();

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertEquals(List.of(otherDevice), readLines(pending),
                "the device not plugged keeps its line, the file gone from the listed folder loses its one");
    }

    @Test
    public void aSourceThatCannotBeDeletedKeepsItsLine() throws IOException {
        Instant old = Instant.now().minus(40, ChronoUnit.DAYS);
        Path pending = tempDir.resolve("p.pending.tsv");
        String line = today.minusDays(31) + "\t" + old.plus(Duration.ofDays(1)) + "\t3\tmtp://dev/DCIM/IMG_01.JPG";
        Files.writeString(pending, line + "\n");
        RemoteIn in = new RemoteIn(old, null, "IMG_01.JPG"); // no deleter
        MainExecutor exec = ControlFakes.singlePhase(in, new FakeOut((item, context) -> WriteResult.written(null)),
                ControlFakes.registry(Map.of("disk:*", 1000)));
        exec.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(30, CleanupAge.COPY),
                null), pending);

        exec.run();

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertEquals(List.of(line), readLines(pending), "kept silently, with its line");
        assertEquals(new CleanupCounts(0, 0, 0), exec.getState().getCleanupCounts());
        assertEquals(List.of(), exec.getState().getWarnings());
    }

    @Test
    public void copiedOneRunDeletedALaterRunWhenSkippedByTheCursor() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        Path pipeline = pipeline("copy", "");

        MainExecutor first = run(pipeline);

        assertEquals(PipelineStatus.SUCCESS, first.getState().getStatus(), String.valueOf(first.getState().getFailure()));
        assertTrue(Files.exists(photo));
        assertEquals(List.of(line(today, photo).strip()), pendingLines());

        Files.writeString(pendingFile(), line(today.minusDays(31), photo)); // a month goes by
        MainExecutor second = run(pipeline);

        assertEquals(PipelineStatus.SUCCESS, second.getState().getStatus(),
                String.valueOf(second.getState().getFailure()));
        WorkItemExecution item = second.getState().getWorkItems().iterator().next();
        assertTrue(item.isSkippedByResumePoint(), "not copied again: before the cursor");
        assertFalse(Files.exists(photo), "deleted by the pass of the later run");
        assertFalse(Files.exists(pendingFile()));
        assertEquals(new CleanupCounts(1, 0, 0), second.getState().getCleanupCounts());
    }

    @Test
    public void anItemInErrorKeepsItsSourceAndLine() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        String line = line(today.minusDays(31), photo);
        Files.writeString(pendingFile(), line);
        Files.createDirectories(nas);
        Files.writeString(nas.resolve("IMG_01.JPG"), "another photo");
        Path pipeline = Files.writeString(tempDir.resolve("sd.json"), Files.readString(pipeline("copy", ""))
                .replace("\"outPattern\": \"" + json(nas) + "/{name}\"",
                        "\"outPattern\": \"" + json(nas) + "/{name}\", \"onConflict\": { \"ifDifferent\": \"error\" }"));

        MainExecutor exec = run(pipeline);

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertEquals(ItemStatus.ERROR, exec.getState().getWorkItems().iterator().next().getStatus());
        assertTrue(Files.exists(photo), "an item in error in this run: never deleted");
        assertEquals(List.of(line.strip()), pendingLines());
    }

    @Test
    public void cancelBeforeThePassDeletesNothingButListsTheCopies() {
        Instant old = Instant.now().minus(40, ChronoUnit.DAYS);
        List<String> deleted = new CopyOnWriteArrayList<>();
        MainExecutor[] holder = new MainExecutor[1];
        MainExecutor exec = ControlFakes.singlePhase(new RemoteIn(old, deleted::add, "IMG_01.JPG"),
                new FakeOut((item, context) -> {
                    item.requestSourceDeletion();
                    holder[0].cancel(); // during the copy, before the pass
                    return WriteResult.written(null);
                }), ControlFakes.registry(Map.of("disk:*", 1000)));
        holder[0] = exec;
        Path pending = tempDir.resolve("p.pending.tsv");
        exec.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(30, null), null), pending);

        exec.run();

        assertEquals(PipelineStatus.CANCELLED, exec.getState().getStatus());
        assertEquals(List.of(), deleted, "no pass after a cancel");
        assertEquals(List.of(today + "\t" + old.plus(Duration.ofDays(1)) + "\t3\tmtp://dev/DCIM/IMG_01.JPG"),
                readLines(pending), "the copy of this run is listed");
    }

    @Test
    public void deleteFailureKeepsLineAndWarns() throws IOException {
        Path photo = photo("IMG_01.JPG", 40);
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        if (windows) {
            Files.setAttribute(photo, "dos:readonly", true);
        } else {
            Files.setPosixFilePermissions(card, PosixFilePermissions.fromString("r-xr-xr-x"));
        }
        try {
            MainExecutor exec = run(pipeline("file", ""));

            assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(),
                    String.valueOf(exec.getState().getFailure()));
            assertTrue(Files.exists(photo));
            assertEquals(List.of(line(today, photo).strip()), pendingLines(), "the line stays: retried next run");
            assertEquals(new CleanupCounts(0, 0, 1), exec.getState().getCleanupCounts());
            String prefix = ResourcesEngine.getString("cleanup.delete.failed", location(photo), "\u0000")
                    .split("\u0000")[0];
            assertTrue(exec.getState().getWarnings().stream().anyMatch(w -> w.startsWith(prefix)),
                    String.valueOf(exec.getState().getWarnings()));
        } finally {
            if (windows) {
                Files.setAttribute(photo, "dos:readonly", false);
            } else {
                Files.setPosixFilePermissions(card, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        }
    }

    @Test
    public void groupCompanionsDeletedTogether() throws IOException {
        Path main = photo("IMG_01.JPG", 40);
        Path xmp = photo("IMG_01.xmp", 40);
        String grouping = ", \"grouping\": { \"rules\": [ { \"type\": \"sameBase\", \"main\": [\"jpg\"],"
                + " \"companions\": { \"xmp\": \"copy\" } } ] }";

        MainExecutor exec = run(pipeline("file", grouping));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertTrue(Files.exists(nas.resolve("IMG_01.JPG")));
        assertTrue(Files.exists(nas.resolve("IMG_01.xmp")));
        assertFalse(Files.exists(main));
        assertFalse(Files.exists(xmp), "the COPY companion is deleted with its main file");
        assertFalse(Files.exists(pendingFile()));
        assertEquals(new CleanupCounts(2, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void recentGroupIsListedWithItsCompanions() throws IOException {
        Path main = photo("IMG_01.JPG", 1);
        Path xmp = photo("IMG_01.xmp", 1);
        String grouping = ", \"grouping\": { \"rules\": [ { \"type\": \"sameBase\", \"main\": [\"jpg\"],"
                + " \"companions\": { \"xmp\": \"copy\" } } ] }";

        MainExecutor exec = run(pipeline("file", grouping));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertEquals(List.of(line(today, main).strip(), line(today, xmp).strip()), pendingLines());
    }

    @Test
    public void secondaryOutputNeverAddsPendingLines() throws IOException {
        Path photo = photo("IMG_01.JPG", 40);
        Files.createDirectories(nas);
        Files.writeString(nas.resolve("IMG_01.JPG"), "another photo"); // the main output skips it (conflict)
        Path copies = tempDir.resolve("copies");
        Path pipeline = Files.writeString(tempDir.resolve("sd.json"), """
                {
                  "inSteps": [ { "action": "file.read", "actionConfig": { "path": "%s" } } ],
                  "outStep": { "action": "file.write", "actionConfig": { "outPattern": "%s/{name}",
                      "onConflict": { "ifDifferent": "skip" } } },
                  "secondaryOutputs": [ { "name": "Copies", "outStep": { "action": "file.write",
                      "actionConfig": { "outPattern": "%s/{name}", "deleteSource": true } } } ],
                  "resume": { "mode": "state" },
                  "sourceCleanup": { "copiedAfter": { "days": 30 } }
                }
                """.formatted(json(card), json(nas), json(copies)));

        MainExecutor exec = run(pipeline);

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertTrue(Files.exists(copies.resolve("IMG_01.JPG")), "the secondary output wrote it");
        assertTrue(Files.exists(photo), "never deleted: the main output did not copy it");
        assertEquals(List.of(), pendingLines());
    }

    @Test
    public void dryRunDeletesNothingButPlansCopied() throws Exception {
        Path old = photo("IMG_01.JPG", 1);
        Path recent = photo("IMG_02.JPG", 1);
        String lines = line(today.minusDays(31), old) + line(today.minusDays(3), recent);
        Files.writeString(pendingFile(), lines);
        Path pipeline = pipeline("copy", "");

        try (CopybotEngine engine = CopybotEngine.create(Optional.of(CONFIG))) {
            Plan plan = engine.prepare(pipeline, null);

            assertEquals(PipelineStatus.PREPARED, plan.getState().getStatus(),
                    String.valueOf(plan.getState().getFailure()));
            Map<String, WorkItemExecution.CleanupPlanned> planned = new java.util.HashMap<>();
            plan.getOrderedItems().forEach(e -> planned.put(e.getWorkItem().getNameDisplay(), e.getCleanupPlanned()));
            assertEquals(Map.of("IMG_01.JPG", WorkItemExecution.CleanupPlanned.COPIED,
                    "IMG_02.JPG", WorkItemExecution.CleanupPlanned.NONE), planned);
            plan.discard();
        }
        assertTrue(Files.exists(old), "a plan deletes nothing");
        assertFalse(Files.exists(nas));
        assertEquals(lines, Files.readString(pendingFile()), "a plan writes no list");
    }

    @Test
    public void anInvalidListFailsThePreparation() throws IOException {
        photo("IMG_01.JPG", 1);
        Files.writeString(pendingFile(), "not a line\n");

        MainExecutor exec = run(pipeline("copy", ""));

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertTrue(exec.getState().isPreparationFailed());
        assertFalse(Files.exists(nas), "nothing copied");
    }

    @Test
    public void cancelDuringPassWritesList() {
        Instant old = Instant.now().minus(40, ChronoUnit.DAYS);
        List<String> deleted = new CopyOnWriteArrayList<>();
        MainExecutor[] holder = new MainExecutor[1];
        RemoteIn in = new RemoteIn(old, name -> {
            deleted.add(name);
            if (deleted.size() == 1) {
                holder[0].cancel(); // a cancel during the pass, after the first deletion
            }
        });
        MainExecutor exec = ControlFakes.singlePhase(in, new RequestingOut(),
                ControlFakes.registry(Map.of("disk:*", 1000)));
        holder[0] = exec;
        Path pending = tempDir.resolve("p.pending.tsv");
        exec.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(30, null), null), pending);

        exec.run();

        assertEquals(PipelineStatus.CANCELLED, exec.getState().getStatus());
        assertEquals(List.of("IMG_01.JPG"), deleted, "the pass stops at the cancel");
        assertEquals(List.of(today + "\t" + old.plus(Duration.ofDays(2)) + "\t3\tmtp://dev/DCIM/IMG_02.JPG"),
                readLines(pending), "the list is written: the deleted file's line removed, the other one kept");
        assertEquals(new CleanupCounts(1, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void countersPublishedInOutputs() throws IOException {
        photo("IMG_01.JPG", 40);
        MainExecutor exec = executor(pipeline("file", ""));
        List<RunReport> reports = new CopyOnWriteArrayList<>();
        exec.setRunEnd(List.of(new RunEnd.Entry("report", new ReportAction(reports), EnumSet.allOf(RunOutcome.class),
                Duration.ofSeconds(30))));

        exec.run();

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertEquals(Map.of("sourceCleanup.copiedDeleted", "1", "sourceCleanup.allDeleted", "0",
                "sourceCleanup.failed", "0"), reports.getFirst().outputs());
    }

    @Test
    public void noCountersWithoutSourceCleanup() throws IOException {
        photo("IMG_01.JPG", 40);
        Path pipeline = Files.writeString(tempDir.resolve("sd.json"), """
                {
                  "inSteps": [ { "action": "file.read", "actionConfig": { "path": "%s" } } ],
                  "outStep": { "action": "file.write", "actionConfig": { "outPattern": "%s/{name}" } },
                  "resume": { "mode": "state" }
                }
                """.formatted(json(card), json(nas)));
        MainExecutor exec = executor(pipeline);
        List<RunReport> reports = new CopyOnWriteArrayList<>();
        exec.setRunEnd(List.of(new RunEnd.Entry("report", new ReportAction(reports), EnumSet.allOf(RunOutcome.class),
                Duration.ofSeconds(30))));

        exec.run();

        assertEquals(Map.of(), reports.getFirst().outputs());
        assertTrue(Files.exists(card.resolve("IMG_01.JPG")));
        assertFalse(Files.exists(pendingFile()));
    }

    @Test
    public void aThirdPartyOutputWithoutSupportKeepsEverything() throws IOException {
        Path photo = photo("IMG_01.JPG", 40);
        IOutAction moving = new FakeOut((item, context) -> {
            if (!item.isSourceKept()) { // the IOutAction contract: never delete a source kept
                try {
                    Files.delete(item.getLocalLocation());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            return WriteResult.written(Path.of("nas", item.getNameDisplay()));
        });
        MainExecutor exec = ControlFakes.singlePhase(new FileIn(photo), moving,
                ControlFakes.registry(Map.of("disk:*", 1000)));
        Path pending = tempDir.resolve("p.pending.tsv");
        exec.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(30, null), null), pending);

        exec.run();

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertTrue(Files.exists(photo), "marked source kept: the output deletes nothing");
        assertFalse(Files.exists(pending), "nothing requested: nothing listed");
    }

    @Test
    public void aSourceWithAFailedForkIsNeverListed() throws IOException {
        Path photo = photo("IMG_01.JPG", 40);
        IProcessAction twoProducts = new FakeProcess(item -> {
            WorkItem second = item.copyForDryRun();
            second.getMetadatas().raw().put("product", "second");
            return List.of(item, second);
        });
        IOutAction failsTheSecond = new FakeOut((item, context) -> {
            if ("second".equals(item.getMetadatas().raw().get("product"))) {
                throw new IllegalStateException("disk full");
            }
            item.requestSourceDeletion(); // the first one is written: requested, shared by the two products
            return WriteResult.written(Path.of("nas", item.getNameDisplay()));
        });
        MainExecutor exec = new MainExecutor(
                List.of(new com.copybot.engine.pipeline.PipelineStep<>(null, new FileIn(photo), ControlFakes.emptyConfig())),
                List.of(new com.copybot.engine.pipeline.PipelineStep<>(null, twoProducts, ControlFakes.emptyConfig()),
                        new com.copybot.engine.pipeline.PipelineStep<>(null, failsTheSecond, ControlFakes.emptyConfig())),
                true, null, ControlFakes.registry(Map.of("disk:*", 1000)));
        Path pending = tempDir.resolve("p.pending.tsv");
        exec.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(30, null), null), pending);

        exec.run();

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertTrue(Files.exists(photo), "one product failed: the source is kept");
        assertFalse(Files.exists(pending), "and never listed");
    }

    @Test
    public void aSourceListedTwiceWithOneInErrorKeepsItsSourceAndLine() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        Path pending = tempDir.resolve("p.pending.tsv");
        String line = line(today.minusDays(31), photo);
        Files.writeString(pending, line);
        java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
        IOutAction secondFails = new FakeOut((item, context) -> {
            if (writes.incrementAndGet() == 2) {
                throw new IllegalStateException("disk full");
            }
            return WriteResult.written(null);
        });
        MainExecutor exec = new MainExecutor(
                List.of(new com.copybot.engine.pipeline.PipelineStep<>(null, new FileIn(photo, photo),
                        ControlFakes.emptyConfig())),
                List.of(new com.copybot.engine.pipeline.PipelineStep<>(null, secondFails, ControlFakes.emptyConfig())),
                true, null, ControlFakes.registry(Map.of("disk:*", 1000)));
        exec.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(30, CleanupAge.COPY), null),
                pending);

        exec.run();

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertEquals(2, exec.getState().getWorkItems().size());
        assertTrue(Files.exists(photo), "one execution of the source in error: kept, whichever is visited");
        assertEquals(List.of(line.strip()), readLines(pending), "its line is kept");
        assertEquals(new CleanupCounts(0, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void aLocationWithALineBreakIsKeptWithAWarning() {
        Instant old = Instant.now().minus(40, ChronoUnit.DAYS);
        List<String> deleted = new CopyOnWriteArrayList<>();
        MainExecutor exec = ControlFakes.singlePhase(new RemoteIn(old, deleted::add, "IMG_01\n.JPG"),
                new RequestingOut(), ControlFakes.registry(Map.of("disk:*", 1000)));
        Path pending = tempDir.resolve("p.pending.tsv");
        exec.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(30, null), null), pending);

        exec.run();

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), String.valueOf(exec.getState().getFailure()));
        assertEquals(List.of(), deleted);
        assertFalse(Files.exists(pending));
        assertEquals(List.of(ResourcesEngine.getString("cleanup.location.unsupported", "mtp://dev/DCIM/IMG_01\n.JPG")),
                exec.getState().getWarnings());
    }

    private static List<String> readLines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    // ---- fakes ----

    /**
     * Lists IMG_01.JPG, IMG_02.JPG (or the names given) on a device, 3 bytes each, dated old + 1 day, old + 2 days...;
     * deletable.
     */
    static final class RemoteIn extends FakeAction implements IInAction {
        final Instant old;
        final Consumer<String> onDelete;
        final List<String> names;

        RemoteIn(Instant old, Consumer<String> onDelete, String... names) {
            this.old = old;
            this.onDelete = onDelete;
            this.names = names.length == 0 ? List.of("IMG_01.JPG", "IMG_02.JPG") : List.of(names);
        }

        @Override
        public void listFiles(Consumer<WorkItem> consumer) {
            for (int i = 1; i <= names.size(); i++) {
                String name = names.get(i - 1);
                consumer.accept(WorkItem.remote(name, "mtp://dev/DCIM", "mtp://dev/DCIM/" + name, 3,
                        old.plus(Duration.ofDays(i)), () -> new ByteArrayInputStream(new byte[3]),
                        onDelete == null ? null : () -> onDelete.accept(name)));
            }
        }
    }

    /** Lists these local files, with their size and date as file.read gives them. */
    static final class FileIn extends FakeAction implements IInAction {
        final List<Path> files;

        FileIn(Path... files) {
            this.files = List.of(files);
        }

        @Override
        public void listFiles(Consumer<WorkItem> consumer) {
            for (Path file : files) {
                try {
                    WorkItem item = new WorkItem(file);
                    item.getMetadatas().setSize(Files.size(file));
                    item.getMetadatas().setTime(com.copybot.plugin.api.action.WorkItemMetadata.LAST_MODIFIED,
                            Files.getLastModifiedTime(file).toInstant());
                    consumer.accept(item);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        }
    }

    static final class FakeOut extends FakeAction implements IOutAction {
        final java.util.function.BiFunction<WorkItem, WriteContext, WriteResult> body;

        FakeOut(java.util.function.BiFunction<WorkItem, WriteContext, WriteResult> body) {
            this.body = body;
        }

        @Override
        public WriteResult write(WorkItem item, WriteContext context) {
            return body.apply(item, context);
        }
    }

    static final class FakeProcess extends FakeAction implements IProcessAction {
        final java.util.function.Function<WorkItem, List<WorkItem>> body;

        FakeProcess(java.util.function.Function<WorkItem, List<WorkItem>> body) {
            this.body = body;
        }

        @Override
        public List<WorkItem> doProcess(WorkItem item) {
            return body.apply(item);
        }
    }

    /** An out action that knows the deferred mark: it requests the deletion of what it writes. */
    static final class RequestingOut extends FakeAction implements IOutAction {
        @Override
        public WriteResult write(WorkItem item, WriteContext context) {
            item.requestSourceDeletion();
            return WriteResult.written(null);
        }
    }

    static final class ReportAction extends FakeAction implements IRunEndAction {
        final List<RunReport> reports;

        ReportAction(List<RunReport> reports) {
            this.reports = reports;
        }

        @Override
        public void runEnded(RunReport report, RunEndContext context) {
            reports.add(report);
        }
    }
}
