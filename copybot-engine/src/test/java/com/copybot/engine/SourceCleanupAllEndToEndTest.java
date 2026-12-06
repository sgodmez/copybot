package com.copybot.engine;

import com.copybot.engine.SourceCleanupCopiedEndToEndTest.FakeOut;
import com.copybot.engine.SourceCleanupCopiedEndToEndTest.FakeProcess;
import com.copybot.engine.SourceCleanupCopiedEndToEndTest.FileIn;
import com.copybot.engine.cleanup.CleanupCounts;
import com.copybot.engine.cleanup.PendingDeletions;
import com.copybot.engine.pipeline.ItemStatus;
import com.copybot.engine.pipeline.PipelineConfig;
import com.copybot.engine.pipeline.PipelineStatus;
import com.copybot.engine.pipeline.PipelineStep;
import com.copybot.engine.pipeline.SourceCleanupConfig;
import com.copybot.engine.pipeline.WorkItemExecution;
import com.copybot.engine.resume.ItemKey;
import com.copybot.engine.resume.ResumeContext;
import com.copybot.engine.resume.ResumeMode;
import com.copybot.engine.resume.ResumePoint;
import com.copybot.engine.resume.ResumeStateStore;
import com.copybot.plugin.api.action.WriteResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "allAfter" in the engine (spec delete-source-by-age §6, §7): every listed source older than N days that the copy
 * cursor has passed is deleted at the end of a copy run. Real files on disk, aged by their modification dates; the
 * cursor is the one the run writes (or the one of the state file).
 */
public class SourceCleanupAllEndToEndTest {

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
        age(file, daysAgo);
        return file;
    }

    private static void age(Path file, int daysAgo) throws IOException {
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(daysAgo, ChronoUnit.DAYS)));
    }

    private static ItemKey key(Path file) throws IOException {
        return new ItemKey(Files.getLastModifiedTime(file).toInstant(), file.getFileName().toString());
    }

    private static String json(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    /** file.read card -> file.write nas, resume state, the given sourceCleanup block and extra top-level fields. */
    private Path pipeline(String cleanup, String extra) throws IOException {
        return pipeline(cleanup, extra, "");
    }

    private Path pipeline(String cleanup, String extra, String top) throws IOException {
        return Files.writeString(tempDir.resolve("sd.json"), """
                {
                  "inSteps": [ { "action": "file.read", "actionConfig": { "path": "%s" } } ],
                  "outStep": { "action": "file.write", "actionConfig": { "outPattern": "%s/{name}"%s } },
                  "resume": { "mode": "state" },%s
                  "sourceCleanup": %s
                }
                """.formatted(json(card), json(nas), extra, top, cleanup));
    }

    private Path pipeline(String extraWrite) throws IOException {
        return pipeline("{ \"allAfter\": { \"days\": 30 } }", extraWrite);
    }

    private static final String ERROR_IF_DIFFERENT = ", \"onConflict\": { \"ifDifferent\": \"error\" }";

    private ResumeStateStore store() {
        return ResumeStateStore.forPipeline(tempDir.resolve("sd.json"));
    }

    private Path pendingFile() {
        return PendingDeletions.forPipeline(tempDir.resolve("sd.json"));
    }

    private List<String> pendingLines() throws IOException {
        return Files.exists(pendingFile()) ? Files.readAllLines(pendingFile(), StandardCharsets.UTF_8) : List.of();
    }

    private static String line(LocalDate copied, Path file) throws IOException {
        return copied + "\t" + Files.getLastModifiedTime(file).toInstant() + "\t" + Files.size(file) + "\t"
                + file.toAbsolutePath().normalize() + "\n";
    }

    /** A different file already at the destination: its copy fails with ifDifferent error. */
    private void differentAtTheDestination(String name) throws IOException {
        Files.createDirectories(nas);
        Files.writeString(nas.resolve(name), "another photo");
    }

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

    private static WorkItemExecution item(MainExecutor exec, String name) {
        return exec.getState().getWorkItems().stream()
                .filter(e -> !e.isFork() && e.getListedItem().getNameDisplay().equals(name)).findFirst().orElseThrow();
    }

    private static String failure(MainExecutor exec) {
        return String.valueOf(exec.getState().getFailure());
    }

    // ---- tests ----

    @Test
    public void allAfterDeletesOldFilesBehindCursor() throws IOException {
        Path photo = photo("IMG_01.JPG", 1);
        Path pipeline = pipeline("");

        MainExecutor first = run(pipeline);

        assertEquals(PipelineStatus.SUCCESS, first.getState().getStatus(), failure(first));
        assertTrue(Files.exists(nas.resolve("IMG_01.JPG")), "copied");
        assertTrue(Files.exists(photo), "not old enough: kept");
        assertEquals(new CleanupCounts(0, 0, 0), first.getState().getCleanupCounts());

        age(photo, 40); // forty days go by
        Path recent = photo("IMG_02.JPG", 2);
        MainExecutor second = run(pipeline);

        assertEquals(PipelineStatus.SUCCESS, second.getState().getStatus(), failure(second));
        assertTrue(item(second, "IMG_01.JPG").isSkippedByResumePoint(), "before the cursor: not copied again");
        assertFalse(Files.exists(photo), "older than 30 days, behind the cursor: deleted");
        assertTrue(item(second, "IMG_01.JPG").isSourceDeletedByCleanup());
        assertTrue(Files.exists(nas.resolve("IMG_01.JPG")), "its copy stays");
        assertTrue(Files.exists(recent), "copied in this run but recent: kept");
        assertEquals(new CleanupCounts(0, 1, 0), second.getState().getCleanupCounts());
        assertFalse(Files.exists(pendingFile()), "allAfter alone writes no list");
    }

    @Test
    public void allAfterNeverPassesCopyCursor() throws IOException {
        Path a = photo("IMG_01.JPG", 50);
        Path b = photo("IMG_02.JPG", 45);
        Path c = photo("IMG_03.JPG", 40); // after the cursor, fails: the cursor stops before it
        Path d = photo("IMG_04.JPG", 35); // after the cursor, copied, old: still after the cursor
        Path pipeline = pipeline(ERROR_IF_DIFFERENT);
        ItemKey cursor = key(b);
        store().writeCursor(cursor);
        differentAtTheDestination("IMG_03.JPG");

        MainExecutor exec = run(pipeline);

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertEquals(ItemStatus.ERROR, item(exec, "IMG_03.JPG").getStatus());
        assertEquals(ItemStatus.DONE, item(exec, "IMG_04.JPG").getStatus());
        assertFalse(Files.exists(a), "behind the cursor");
        assertFalse(Files.exists(b), "at the cursor");
        assertTrue(Files.exists(c));
        assertTrue(Files.exists(d), "old and copied, but the copy cursor has not passed it");
        assertTrue(Files.exists(nas.resolve("IMG_04.JPG")));
        assertEquals(Optional.of(cursor), store().readCursor(), "the cursor did not move");
        assertEquals(new CleanupCounts(0, 2, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void allAfterSkipsErrors() throws IOException {
        Path a = photo("IMG_01.JPG", 50);
        Path b = photo("IMG_02.JPG", 40);
        Files.createDirectories(nas);
        Files.writeString(nas.resolve("IMG_01.JPG"), "IMG_01.JPG"); // identical: skipped by the output
        differentAtTheDestination("IMG_02.JPG");
        Path pipeline = pipeline(ERROR_IF_DIFFERENT);
        store().writeCursor(key(b));
        MainExecutor exec = executor(pipeline);
        exec.chooseResumePoint(ResumePoint.all()); // copied again: both before the cursor

        exec.run();

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertEquals(ItemStatus.ERROR, item(exec, "IMG_02.JPG").getStatus());
        assertFalse(Files.exists(a), "found identical, before the cursor: deleted");
        assertTrue(Files.exists(b), "in error in this run: never deleted");
        assertEquals(new CleanupCounts(0, 1, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void allAfterDeletesIgnoredAndFiltered() throws Exception {
        Path ignored = photo("IMG_01.JPG", 50);
        Path copied = photo("IMG_02.JPG", 45);
        Path filtered = photo("IMG_03.JPG", 40);
        Path recent = photo("IMG_04.JPG", 2);
        ResumeStateStore store = ResumeStateStore.forPipeline(tempDir.resolve("fake.json"));
        MainExecutor exec = new MainExecutor(
                List.of(new PipelineStep<>(null, new FileIn(ignored, copied, filtered, recent),
                        ControlFakes.emptyConfig())),
                List.of(new PipelineStep<>(null, new ControlFakes.NoopAnalyze(), ControlFakes.emptyConfig()),
                        new PipelineStep<>(null, new FakeProcess(
                                item -> item.getNameDisplay().equals("IMG_03.JPG") ? List.of() : List.of(item)),
                                ControlFakes.emptyConfig()),
                        new PipelineStep<>(null, new FakeOut((item, context) -> WriteResult.written(null)),
                                ControlFakes.emptyConfig())),
                1, false, null, ControlFakes.registry(Map.of("disk:*", 1000)),
                new ResumeContext(ResumeMode.STATE, store));
        exec.setSourceCleanup(new SourceCleanupConfig(null, new SourceCleanupConfig.AllAfter(30)), null);

        exec.prepare();
        assertEquals(PipelineStatus.PREPARED, exec.getState().getStatus(), failure(exec));
        exec.setIgnored(List.of(item(exec, "IMG_01.JPG")), true, null);
        exec.execute(null);

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), failure(exec));
        assertEquals(WorkItemExecution.Ending.FILTERED, item(exec, "IMG_03.JPG").getEnding());
        assertFalse(Files.exists(ignored), "ignored by the user, passed by the cursor: deleted");
        assertFalse(Files.exists(copied));
        assertFalse(Files.exists(filtered), "filtered out, passed by the cursor: deleted");
        assertTrue(Files.exists(recent), "recent: kept");
        assertEquals(Optional.of(key(recent)), store.readCursor());
        assertEquals(new CleanupCounts(0, 3, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void allAfterSkipsEpochDates() throws IOException {
        Path undated = Files.writeString(card.resolve("IMG_00.JPG"), "IMG_00.JPG");
        Files.setLastModifiedTime(undated, FileTime.from(Instant.EPOCH));
        Path old = photo("IMG_01.JPG", 40);

        MainExecutor exec = run(pipeline(""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), failure(exec));
        assertTrue(Files.exists(nas.resolve("IMG_00.JPG")), "copied");
        assertTrue(Files.exists(undated), "dated at the epoch: no date, never deleted");
        assertFalse(Files.exists(old), "copied in this run, then deleted: older than 30 days, behind the cursor");
        assertEquals(new CleanupCounts(0, 1, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void allAfterAndCopiedAfterTogether() throws IOException {
        Path listed = photo("IMG_00.JPG", 65);
        Files.writeString(pendingFile(), line(today.minusDays(31), listed)); // copied a month ago
        Path veryOld = photo("IMG_01.JPG", 70);
        Path old = photo("IMG_02.JPG", 40);
        Path pipeline = pipeline(
                "{ \"copiedAfter\": { \"days\": 30, \"age\": \"copy\" }, \"allAfter\": { \"days\": 60 } }", "");

        MainExecutor exec = run(pipeline);

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), failure(exec));
        assertFalse(Files.exists(listed), "copied 31 days ago: deleted by copiedAfter first");
        assertFalse(Files.exists(veryOld), "copied today, older than 60 days: deleted by allAfter");
        assertTrue(Files.exists(old), "copied today, 40 days old: kept by both");
        assertEquals(List.of(line(today, old).strip()), pendingLines(),
                "the line of the source allAfter deleted is removed");
        assertEquals(new CleanupCounts(1, 1, 0), exec.getState().getCleanupCounts(),
                "a source deleted by copiedAfter is not deleted again by allAfter");
    }

    @Test
    public void saveCursorUsesSameLimit() throws IOException {
        Path a = photo("IMG_01.JPG", 50);
        Path b = photo("IMG_02.JPG", 45); // fails: the cursor written is IMG_01's
        Path c = photo("IMG_03.JPG", 40);
        differentAtTheDestination("IMG_02.JPG");
        ItemKey first = key(a);
        Path pipeline = pipeline("{ \"allAfter\": { \"days\": 30 } }", ERROR_IF_DIFFERENT,
                " \"execution\": \"streaming\",");
        MainExecutor exec = executor(pipeline);

        exec.stream();

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertEquals(Optional.of(first), store().readCursor(), "the cursor written");
        assertFalse(Files.exists(a), "the limit is the cursor written: deleted");
        assertTrue(Files.exists(b));
        assertTrue(Files.exists(c), "after the cursor written: kept");
        assertEquals(new CleanupCounts(0, 1, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void listingFailureOfAStreamingRunDeletesNothing() throws IOException {
        Path old = photo("IMG_01.JPG", 50);
        store().writeCursor(key(old));
        Path pipeline = Files.writeString(tempDir.resolve("sd.json"), """
                {
                  "inSteps": [ { "action": "file.read", "actionConfig": { "path": "%s" } },
                               { "action": "file.read", "actionConfig": { "path": "%s" } } ],
                  "outStep": { "action": "file.write", "actionConfig": { "outPattern": "%s/{name}" } },
                  "resume": { "mode": "state" },
                  "execution": "streaming",
                  "sourceCleanup": { "allAfter": { "days": 30 } }
                }
                """.formatted(json(card), json(tempDir.resolve("missing")), json(nas)));
        MainExecutor exec = executor(pipeline);

        exec.stream();

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertTrue(Files.exists(old), "no cleanup after a listing failure");
        assertEquals(Optional.of(key(old)), store().readCursor());
        assertEquals(new CleanupCounts(0, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void noCursorNoCleanup() throws IOException {
        Path old = photo("IMG_01.JPG", 50);
        differentAtTheDestination("IMG_01.JPG");

        MainExecutor exec = run(pipeline(ERROR_IF_DIFFERENT));

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertEquals(Optional.empty(), store().readCursor());
        assertTrue(Files.exists(old), "no cursor at all: nothing passed");
    }

    @Test
    public void aSourceWrittenInThisRunIsNeverDeleted() throws IOException {
        Path old = photo("IMG_01.JPG", 50);
        MainExecutor exec = new MainExecutor(
                List.of(new PipelineStep<>(null, new FileIn(old), ControlFakes.emptyConfig())),
                List.of(new PipelineStep<>(null, new ControlFakes.NoopAnalyze(), ControlFakes.emptyConfig()),
                        new PipelineStep<>(null, new FakeOut((item, context) -> WriteResult.written(old)),
                                ControlFakes.emptyConfig())),
                1, false, null, ControlFakes.registry(Map.of("disk:*", 1000)),
                new ResumeContext(ResumeMode.STATE, ResumeStateStore.forPipeline(tempDir.resolve("fake.json"))));
        exec.setSourceCleanup(new SourceCleanupConfig(null, new SourceCleanupConfig.AllAfter(30)), null);

        exec.run();

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), failure(exec));
        assertTrue(Files.exists(old), "written in place by this run: the only copy");
        assertEquals(new CleanupCounts(0, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void dryRunPlansAllAndDeletesNothing() throws Exception {
        Path copiedLongAgo = photo("IMG_00.JPG", 60);
        Files.writeString(pendingFile(), line(today.minusDays(31), copiedLongAgo));
        Path behind = photo("IMG_01.JPG", 50);
        Path toCopy = photo("IMG_02.JPG", 40);
        Path recent = photo("IMG_03.JPG", 2);
        Path pipeline = pipeline(
                "{ \"copiedAfter\": { \"days\": 30, \"age\": \"copy\" }, \"allAfter\": { \"days\": 30 } }", "");
        store().writeCursor(key(behind));

        try (CopybotEngine engine = CopybotEngine.create(Optional.of(CONFIG))) {
            Plan plan = engine.prepare(pipeline, null);

            assertEquals(PipelineStatus.PREPARED, plan.getState().getStatus(),
                    String.valueOf(plan.getState().getFailure()));
            Map<String, WorkItemExecution.CleanupPlanned> planned = new HashMap<>();
            plan.getOrderedItems().forEach(e -> planned.put(e.getWorkItem().getNameDisplay(), e.getCleanupPlanned()));
            assertEquals(Map.of("IMG_00.JPG", WorkItemExecution.CleanupPlanned.COPIED,
                    "IMG_01.JPG", WorkItemExecution.CleanupPlanned.ALL,
                    "IMG_02.JPG", WorkItemExecution.CleanupPlanned.ALL,
                    "IMG_03.JPG", WorkItemExecution.CleanupPlanned.NONE), planned,
                    "the limit forecast as if the whole plan succeeded: the last selected item");
            plan.discard();
        }
        for (Path file : List.of(copiedLongAgo, behind, toCopy, recent)) {
            assertTrue(Files.exists(file), "a plan deletes nothing");
        }
        assertFalse(Files.exists(nas));
    }

    @Test
    public void cancelDuringThePassStopsIt() {
        Instant old = Instant.now().minus(60, ChronoUnit.DAYS);
        List<String> deleted = new java.util.concurrent.CopyOnWriteArrayList<>();
        MainExecutor[] holder = new MainExecutor[1];
        SourceCleanupCopiedEndToEndTest.RemoteIn in = new SourceCleanupCopiedEndToEndTest.RemoteIn(old, name -> {
            deleted.add(name);
            holder[0].cancel();
        });
        MainExecutor exec = new MainExecutor(
                List.of(new PipelineStep<>(null, in, ControlFakes.emptyConfig())),
                List.of(new PipelineStep<>(null, new ControlFakes.NoopAnalyze(), ControlFakes.emptyConfig()),
                        new PipelineStep<>(null, new FakeOut((item, context) -> WriteResult.written(null)),
                                ControlFakes.emptyConfig())),
                1, false, null, ControlFakes.registry(Map.of("disk:*", 1000)),
                new ResumeContext(ResumeMode.STATE, ResumeStateStore.forPipeline(tempDir.resolve("fake.json"))));
        holder[0] = exec;
        exec.setSourceCleanup(new SourceCleanupConfig(null, new SourceCleanupConfig.AllAfter(30)), null);

        exec.run();

        assertEquals(PipelineStatus.CANCELLED, exec.getState().getStatus());
        assertEquals(List.of("IMG_01.JPG"), deleted, "the pass stops at the cancel");
        assertEquals(new CleanupCounts(0, 1, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void aLaterManualPointPlansAgainAndTheCopyDeletesWhatIsPlanned() throws IOException {
        Path a = photo("IMG_01.JPG", 50);
        Path b = photo("IMG_02.JPG", 45); // its analysis fails: the forecast stops before it
        Path c = photo("IMG_03.JPG", 40);
        Path d = photo("IMG_04.JPG", 2);
        ResumePoint later = ResumePoint.from(key(c));
        MainExecutor exec = new MainExecutor(
                List.of(new PipelineStep<>(null, new FileIn(a, b, c, d), ControlFakes.emptyConfig())),
                List.of(new PipelineStep<>(null, new FailingAnalyze("IMG_02.JPG"), ControlFakes.emptyConfig()),
                        new PipelineStep<>(null, new FakeOut((item, context) -> WriteResult.written(null)),
                                ControlFakes.emptyConfig())),
                1, false, null, ControlFakes.registry(Map.of("disk:*", 1000)),
                new ResumeContext(ResumeMode.STATE, ResumeStateStore.forPipeline(tempDir.resolve("fake.json"))));
        exec.setSourceCleanup(new SourceCleanupConfig(null, new SourceCleanupConfig.AllAfter(30)), null);

        exec.prepare();
        assertEquals(PipelineStatus.PREPARED, exec.getState().getStatus(), failure(exec));
        assertEquals(ItemStatus.ERROR, item(exec, "IMG_02.JPG").getStatus());
        assertEquals(Map.of("IMG_01.JPG", WorkItemExecution.CleanupPlanned.ALL,
                "IMG_02.JPG", WorkItemExecution.CleanupPlanned.NONE,
                "IMG_03.JPG", WorkItemExecution.CleanupPlanned.NONE,
                "IMG_04.JPG", WorkItemExecution.CleanupPlanned.NONE), planned(exec), "the proposed point");

        exec.applyOverride(later); // the preview of a later --from-date
        Map<String, WorkItemExecution.CleanupPlanned> forecast = planned(exec);
        assertEquals(Map.of("IMG_01.JPG", WorkItemExecution.CleanupPlanned.ALL,
                "IMG_02.JPG", WorkItemExecution.CleanupPlanned.NONE,
                "IMG_03.JPG", WorkItemExecution.CleanupPlanned.ALL,
                "IMG_04.JPG", WorkItemExecution.CleanupPlanned.NONE), forecast, "the limit moves with the point");

        exec.execute(later);

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus(), "IMG_02 failed its analysis");
        assertEquals(ItemStatus.DONE, item(exec, "IMG_03.JPG").getStatus());
        Map<String, Boolean> deleted = new HashMap<>();
        for (Path file : List.of(a, b, c, d)) {
            deleted.put(file.getFileName().toString(), !Files.exists(file));
        }
        Map<String, Boolean> expected = new HashMap<>();
        forecast.forEach((name, plan) -> expected.put(name, plan == WorkItemExecution.CleanupPlanned.ALL));
        assertEquals(expected, deleted, "the copy deletes exactly what the plan showed");
    }

    @Test
    public void aSourceListedTwiceWithOneInErrorIsKept() throws IOException {
        Path old = photo("IMG_01.JPG", 50);
        ResumeStateStore store = ResumeStateStore.forPipeline(tempDir.resolve("fake.json"));
        store.writeCursor(key(old));
        java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
        MainExecutor exec = new MainExecutor(
                List.of(new PipelineStep<>(null, new FileIn(old, old), ControlFakes.emptyConfig())),
                List.of(new PipelineStep<>(null, new ControlFakes.NoopAnalyze(), ControlFakes.emptyConfig()),
                        new PipelineStep<>(null, new FakeOut((item, context) -> {
                            if (writes.incrementAndGet() == 2) {
                                throw new IllegalStateException("disk full");
                            }
                            return WriteResult.written(null);
                        }), ControlFakes.emptyConfig())),
                1, false, null, ControlFakes.registry(Map.of("disk:*", 1000)), new ResumeContext(ResumeMode.STATE, store));
        exec.setSourceCleanup(new SourceCleanupConfig(null, new SourceCleanupConfig.AllAfter(30)), null);
        exec.chooseResumePoint(ResumePoint.all()); // both copied again, the limit stays the cursor read

        exec.run();

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertEquals(2, exec.getState().getWorkItems().size());
        assertTrue(Files.exists(old), "one execution of the source in error: kept, whichever is visited");
        assertEquals(new CleanupCounts(0, 0, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void theEntriesOfAnArchiveAreNeverDeleted() throws IOException {
        Path zip = card.resolve("photos.zip");
        FileTime old = FileTime.from(Instant.now().minus(100, ChronoUnit.DAYS));
        try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(zip))) {
            for (String name : List.of("IMG_1.JPG", "IMG_2.JPG")) {
                java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry("photos/" + name);
                entry.setLastModifiedTime(old);
                out.putNextEntry(entry);
                out.write(name.getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        Files.setLastModifiedTime(zip, old);
        Path photo = photo("IMG_09.JPG", 50);

        MainExecutor exec = run(pipeline("{ \"allAfter\": { \"days\": 30 } }", "", " \"archives\": { \"unfold\": true },"));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), failure(exec));
        assertTrue(Files.exists(nas.resolve("IMG_1.JPG")), "the entries are copied");
        assertTrue(Files.exists(zip), "its entries are old and passed, but never cleaned: the archive stays");
        assertFalse(Files.exists(photo));
        assertEquals(new CleanupCounts(0, 1, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void theReadCompanionsOfAPassedMainAreDeletedWhenOldEnough() throws IOException {
        Path main = photo("IMG_01.JPG", 40);
        Path xmp = photo("IMG_01.xmp", 40);
        Path thm = photo("IMG_01.thm", 2);
        String grouping = " \"grouping\": { \"rules\": [ { \"type\": \"sameBase\", \"main\": [\"jpg\"],"
                + " \"companions\": { \"xmp\": \"read\", \"thm\": \"read\" } } ] },";

        MainExecutor exec = run(pipeline("{ \"allAfter\": { \"days\": 30 } }", "", grouping));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), failure(exec));
        assertFalse(Files.exists(nas.resolve("IMG_01.xmp")), "a READ companion is not copied");
        assertFalse(Files.exists(main));
        assertFalse(Files.exists(xmp), "never copied, old enough, its main passed: deleted");
        assertTrue(Files.exists(thm), "recent: kept");
        assertEquals(new CleanupCounts(0, 2, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void anOwnPatternWritingIntoTheInputNeverLosesItsCopy() throws IOException {
        Path photo = photo("IMG_01.JPG", 40);
        Path pipeline = pipeline("");
        // the own pattern of this file writes into the input, under a name that sorts before it: listed next run,
        // old (its date is kept) and before the cursor
        store().writeOutPatterns(Map.of(key(photo), json(card) + "/sorted/0_{name}"));
        Path copy = card.resolve("sorted").resolve("0_IMG_01.JPG");

        MainExecutor first = run(pipeline);

        assertEquals(PipelineStatus.SUCCESS, first.getState().getStatus(), failure(first));
        assertTrue(Files.exists(copy), "copied into the input by its own pattern");
        assertTrue(Files.exists(photo), "its own pattern writes inside the input: never deleted");

        MainExecutor second = run(pipeline);

        assertEquals(PipelineStatus.SUCCESS, second.getState().getStatus(), failure(second));
        assertTrue(Files.exists(copy), "under the root of an own pattern of the run: never deleted");
        assertTrue(Files.exists(photo));
        assertEquals(new CleanupCounts(0, 0, 0), second.getState().getCleanupCounts());
        assertTrue(second.getState().getWarnings().stream().anyMatch(w -> w.contains(json(card) + "/sorted/0_{name}")),
                String.valueOf(second.getState().getWarnings()));
    }

    @Test
    public void aSourceTheMainOutputDeletesAtOnceIsNotPlannedAll() throws Exception {
        Path behind = photo("IMG_01.JPG", 50);
        Path toCopy = photo("IMG_02.JPG", 40);
        Path pipeline = pipeline("{ \"allAfter\": { \"days\": 30 } }", ", \"deleteSource\": true");
        store().writeCursor(key(behind));

        try (CopybotEngine engine = CopybotEngine.create(Optional.of(CONFIG))) {
            Plan plan = engine.prepare(pipeline, null);

            assertEquals(PipelineStatus.PREPARED, plan.getState().getStatus(),
                    String.valueOf(plan.getState().getFailure()));
            assertEquals(Map.of("IMG_01.JPG", WorkItemExecution.CleanupPlanned.ALL,
                    "IMG_02.JPG", WorkItemExecution.CleanupPlanned.NONE), plannedOf(plan.getOrderedItems()),
                    "copied with deleteSource: deleted at once by its output, not by the cleanup");
            plan.discard();
        }
    }

    @Test
    public void anEmptyBlockIsNoCleanup() throws IOException {
        photo("IMG_01.JPG", 40);

        MainExecutor exec = run(pipeline("{}", ""));

        assertEquals(PipelineStatus.SUCCESS, exec.getState().getStatus(), failure(exec));
        assertNull(exec.getState().getSourceCleanup(), "nothing configured: no counters shown");
    }

    // ---- allAfter.untilResumePoint (spec delete-source-by-age §6, évolution) ----

    private static final String UNBOUNDED = "{ \"allAfter\": { \"days\": 30, \"untilResumePoint\": false } }";

    /**
     * a 50 days (the cursor), b 45 (after the cursor, not selected by the later manual point), c 40 (selected, fails:
     * the cursor does not move), d 35 (selected, copied), e 2 (selected, copied, recent).
     */
    private MainExecutor runPastTheCursor(String cleanup, Path[] files) throws IOException {
        files[0] = photo("IMG_01.JPG", 50);
        files[1] = photo("IMG_02.JPG", 45);
        files[2] = photo("IMG_03.JPG", 40);
        files[3] = photo("IMG_04.JPG", 35);
        files[4] = photo("IMG_05.JPG", 2);
        Path pipeline = pipeline(cleanup, ERROR_IF_DIFFERENT);
        ItemKey cursor = key(files[0]);
        store().writeCursor(cursor);
        differentAtTheDestination("IMG_03.JPG");
        MainExecutor exec = executor(pipeline);
        exec.chooseResumePoint(ResumePoint.from(key(files[2])));
        exec.run();
        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertEquals(ItemStatus.ERROR, item(exec, "IMG_03.JPG").getStatus());
        assertTrue(item(exec, "IMG_02.JPG").isSkippedByResumePoint(), "before the manual point");
        assertEquals(ItemStatus.DONE, item(exec, "IMG_04.JPG").getStatus());
        assertEquals(Optional.of(cursor), store().readCursor(), "the cursor did not move");
        return exec;
    }

    @Test
    public void unboundedDeletesOldFilesPastTheCursor() throws IOException {
        Path[] f = new Path[5];

        MainExecutor exec = runPastTheCursor(UNBOUNDED, f);

        assertFalse(Files.exists(f[0]), "behind the cursor");
        assertFalse(Files.exists(f[1]), "past the cursor, never copied, old: deleted without the bound");
        assertTrue(Files.exists(f[2]), "in error: never deleted");
        assertFalse(Files.exists(f[3]), "copied in this run, then deleted: old enough");
        assertTrue(Files.exists(nas.resolve("IMG_04.JPG")), "its copy stays");
        assertTrue(Files.exists(f[4]), "recent: kept");
        assertTrue(Files.exists(nas.resolve("IMG_05.JPG")));
        assertEquals(new CleanupCounts(0, 3, 0), exec.getState().getCleanupCounts());
    }

    @Test
    public void boundedStillStopsAtTheCursor() throws IOException {
        for (String cleanup : List.of("{ \"allAfter\": { \"days\": 30, \"untilResumePoint\": true } }",
                "{ \"allAfter\": { \"days\": 30 } }")) {
            Path[] f = new Path[5];

            MainExecutor exec = runPastTheCursor(cleanup, f);

            assertFalse(Files.exists(f[0]), cleanup + ": behind the cursor");
            for (int i = 1; i < 5; i++) {
                assertTrue(Files.exists(f[i]), cleanup + ": past the cursor, kept: " + f[i]);
            }
            assertEquals(new CleanupCounts(0, 1, 0), exec.getState().getCleanupCounts(), cleanup);
            // the next round starts again from the same card
            for (Path file : f) {
                Files.deleteIfExists(file);
            }
            deleteTree(nas);
            Files.deleteIfExists(store().getPath());
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    /** file.read card -> file.write nas, without any resume block. */
    private Path pipelineWithoutResume(String cleanup, String top) throws IOException {
        return Files.writeString(tempDir.resolve("sd.json"), """
                {
                  "inSteps": [ { "action": "file.read", "actionConfig": { "path": "%s" } } ],
                  "outStep": { "action": "file.write", "actionConfig": { "outPattern": "%s/{name}"%s } },%s
                  "sourceCleanup": %s
                }
                """.formatted(json(card), json(nas), ERROR_IF_DIFFERENT, top, cleanup));
    }

    @Test
    public void allAfterWithoutResumeDeletesOldFilesAfterCopying() throws IOException {
        for (String top : List.of("", " \"execution\": \"streaming\",")) {
            Path old = photo("IMG_01.JPG", 50);
            Path failing = photo("IMG_02.JPG", 45);
            Path recent = photo("IMG_03.JPG", 2);
            differentAtTheDestination("IMG_02.JPG");
            Path pipeline = pipelineWithoutResume("{ \"allAfter\": { \"days\": 30 } }", top);
            MainExecutor exec = executor(pipeline);
            assertTrue(PipelineReader.read(pipeline).resumeMode() == ResumeMode.NONE);

            if (top.isEmpty()) {
                exec.run();
            } else {
                exec.stream();
            }

            assertEquals(PipelineStatus.ERROR, exec.getState().getStatus(), top);
            assertTrue(Files.exists(nas.resolve("IMG_01.JPG")), top + ": copied first");
            assertFalse(Files.exists(old), top + ": copied in this run, then deleted: old enough");
            assertTrue(Files.exists(failing), top + ": in error: never deleted");
            assertTrue(Files.exists(recent), top + ": recent: kept");
            assertTrue(Files.exists(nas.resolve("IMG_03.JPG")));
            assertEquals(new CleanupCounts(0, 1, 0), exec.getState().getCleanupCounts(), top);
            assertEquals(Optional.empty(), store().readCursor(), top + ": no cursor written");
            for (Path file : List.of(failing, recent)) {
                Files.delete(file);
            }
            deleteTree(nas);
        }
    }

    @Test
    public void unboundedKeepsErrorsEpochArchivesAndWrittenTargets() throws IOException {
        Path zip = card.resolve("photos.zip");
        FileTime old = FileTime.from(Instant.now().minus(100, ChronoUnit.DAYS));
        try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(zip))) {
            java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry("photos/IMG_1.JPG");
            entry.setLastModifiedTime(old);
            out.putNextEntry(entry);
            out.write("IMG_1.JPG".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        Files.setLastModifiedTime(zip, old);
        Path undated = Files.writeString(card.resolve("IMG_00.JPG"), "IMG_00.JPG");
        Files.setLastModifiedTime(undated, FileTime.from(Instant.EPOCH));
        Path failing = photo("IMG_02.JPG", 45);
        Path deleted = photo("IMG_03.JPG", 40);
        differentAtTheDestination("IMG_02.JPG");

        MainExecutor exec = run(pipeline("{ \"allAfter\": { \"days\": 30, \"untilResumePoint\": false } }",
                ERROR_IF_DIFFERENT, " \"archives\": { \"unfold\": true },"));

        assertEquals(PipelineStatus.ERROR, exec.getState().getStatus());
        assertTrue(Files.exists(nas.resolve("IMG_1.JPG")), "the entry is copied");
        assertTrue(Files.exists(zip), "archive entries: never cleaned, the archive stays");
        assertTrue(Files.exists(undated), "dated at the epoch: never deleted");
        assertTrue(Files.exists(failing), "in error: never deleted");
        assertFalse(Files.exists(deleted));
        assertEquals(new CleanupCounts(0, 1, 0), exec.getState().getCleanupCounts());

        Path inPlace = photo("IMG_09.JPG", 50);
        MainExecutor written = new MainExecutor(
                List.of(new PipelineStep<>(null, new FileIn(inPlace), ControlFakes.emptyConfig())),
                List.of(new PipelineStep<>(null, new ControlFakes.NoopAnalyze(), ControlFakes.emptyConfig()),
                        new PipelineStep<>(null, new FakeOut((item, context) -> WriteResult.written(inPlace)),
                                ControlFakes.emptyConfig())),
                1, false, null, ControlFakes.registry(Map.of("disk:*", 1000)), null);
        written.setSourceCleanup(new SourceCleanupConfig(null, new SourceCleanupConfig.AllAfter(30, false)), null);

        written.run();

        assertEquals(PipelineStatus.SUCCESS, written.getState().getStatus(), failure(written));
        assertTrue(Files.exists(inPlace), "written in place by this run: the only copy");
        assertEquals(new CleanupCounts(0, 0, 0), written.getState().getCleanupCounts());
    }

    @Test
    public void unboundedPlanForecastMarksAll() throws IOException {
        Path a = photo("IMG_01.JPG", 50);
        Path b = photo("IMG_02.JPG", 45); // its analysis fails: a bounded forecast stops before it
        Path c = photo("IMG_03.JPG", 40);
        Path d = photo("IMG_04.JPG", 2);
        ResumeStateStore store = ResumeStateStore.forPipeline(tempDir.resolve("fake.json"));
        store.writeCursor(key(a));
        MainExecutor exec = new MainExecutor(
                List.of(new PipelineStep<>(null, new FileIn(a, b, c, d), ControlFakes.emptyConfig())),
                List.of(new PipelineStep<>(null, new FailingAnalyze("IMG_02.JPG"), ControlFakes.emptyConfig()),
                        new PipelineStep<>(null, new FakeOut((item, context) -> WriteResult.written(null)),
                                ControlFakes.emptyConfig())),
                1, false, null, ControlFakes.registry(Map.of("disk:*", 1000)),
                new ResumeContext(ResumeMode.STATE, store));
        exec.setSourceCleanup(new SourceCleanupConfig(null, new SourceCleanupConfig.AllAfter(30, false)), null);

        exec.prepare();

        assertEquals(PipelineStatus.PREPARED, exec.getState().getStatus(), failure(exec));
        assertEquals(ItemStatus.ERROR, item(exec, "IMG_02.JPG").getStatus());
        Map<String, WorkItemExecution.CleanupPlanned> forecast = planned(exec);
        assertEquals(Map.of("IMG_01.JPG", WorkItemExecution.CleanupPlanned.ALL,
                "IMG_02.JPG", WorkItemExecution.CleanupPlanned.NONE,
                "IMG_03.JPG", WorkItemExecution.CleanupPlanned.ALL,
                "IMG_04.JPG", WorkItemExecution.CleanupPlanned.NONE), forecast, "past the cursor too");
        for (Path file : List.of(a, b, c, d)) {
            assertTrue(Files.exists(file), "a plan deletes nothing");
        }

        exec.execute(null);

        Map<String, Boolean> deleted = new HashMap<>();
        for (Path file : List.of(a, b, c, d)) {
            deleted.put(file.getFileName().toString(), !Files.exists(file));
        }
        Map<String, Boolean> expected = new HashMap<>();
        forecast.forEach((name, plan) -> expected.put(name, plan == WorkItemExecution.CleanupPlanned.ALL));
        assertEquals(expected, deleted, "the copy deletes exactly what the plan showed");
    }

    private static Map<String, WorkItemExecution.CleanupPlanned> plannedOf(List<WorkItemExecution> items) {
        Map<String, WorkItemExecution.CleanupPlanned> planned = new HashMap<>();
        items.forEach(e -> planned.put(e.getListedItem().getNameDisplay(), e.getCleanupPlanned()));
        return planned;
    }

    private static Map<String, WorkItemExecution.CleanupPlanned> planned(MainExecutor exec) {
        Map<String, WorkItemExecution.CleanupPlanned> planned = new HashMap<>();
        exec.getState().getWorkItems().forEach(e -> planned.put(e.getListedItem().getNameDisplay(),
                e.getCleanupPlanned()));
        return planned;
    }

    /** An analysis that fails for one file name. */
    static final class FailingAnalyze extends ControlFakes.FakeAction
            implements com.copybot.plugin.api.action.IAnalyzeAction {
        final String name;

        FailingAnalyze(String name) {
            this.name = name;
        }

        @Override
        public void doAnalyze(com.copybot.plugin.api.action.WorkItem item) {
            if (item.getNameDisplay().equals(name)) {
                throw new IllegalStateException("unreadable");
            }
        }
    }
}
