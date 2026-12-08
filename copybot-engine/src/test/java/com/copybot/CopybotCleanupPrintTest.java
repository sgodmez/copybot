package com.copybot;

import com.copybot.engine.CopybotEngine;
import com.copybot.engine.Plan;
import com.copybot.engine.cleanup.CleanupCounts;
import com.copybot.engine.pipeline.PipelineState;
import com.copybot.engine.pipeline.PipelineStatus;
import com.copybot.engine.pipeline.SourceCleanupConfig;
import com.copybot.engine.resume.ItemKey;
import com.copybot.engine.resume.ResumeStateStore;
import com.copybot.resources.ResourcesEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The source cleanup on the command line (spec delete-source-by-age sections 7 and 8). */
public class CopybotCleanupPrintTest {

    private static final Path CONFIG = Path.of("./src/test/resources/com/copybot/engine/config.json");

    @TempDir
    Path tempDir;

    private static String printed(Runnable print) {
        PrintStream old = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            print.run();
        } finally {
            System.setOut(old);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    public void theCountersAreOnlyPrintedWithASourceCleanupBlock() {
        PipelineState state = new PipelineState();
        state.setCleanupCounts(new CleanupCounts(3, 1, 2));
        assertEquals("", printed(() -> Copybot.printCleanup(state)));

        state.setSourceCleanup(new SourceCleanupConfig(new SourceCleanupConfig.CopiedAfter(3, null), null));
        assertEquals(ResourcesEngine.getString("cli.cleanup", 3, 1, 2) + System.lineSeparator(),
                printed(() -> Copybot.printCleanup(state)));
    }

    @Test
    public void aCancelledRunStillPrintsTheCounters() {
        PipelineState state = new PipelineState();
        state.setSourceCleanup(new SourceCleanupConfig(null, new SourceCleanupConfig.AllAfter(30)));
        state.setCleanupCounts(new CleanupCounts(0, 2, 0));
        int[] code = new int[1];

        String printed = printed(() -> code[0] = Copybot.cancelled(state));

        assertEquals(Copybot.EXIT_CANCELLED, code[0]);
        assertEquals("Cancelled !" + System.lineSeparator() + ResourcesEngine.getString("cli.cleanup", 0, 2, 0)
                + System.lineSeparator(), printed, "deleted before the cancel: told");
    }

    private static Path photo(Path folder, String name, int daysAgo) throws IOException {
        Path file = Files.writeString(folder.resolve(name), name);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(daysAgo, ChronoUnit.DAYS)));
        return file;
    }

    private static String json(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    @Test
    public void theDryRunShowsWhatTheCleanupWillDelete() throws Exception {
        Path card = Files.createDirectories(tempDir.resolve("card"));
        Path behind = photo(card, "IMG_01.JPG", 50);
        photo(card, "IMG_02.JPG", 40);
        photo(card, "IMG_03.JPG", 2);
        Path pipeline = Files.writeString(tempDir.resolve("sd.json"), """
                {
                  "inSteps": [ { "action": "file.read", "actionConfig": { "path": "%s" } } ],
                  "outStep": { "action": "file.write", "actionConfig": { "outPattern": "%s/{name}" } },
                  "resume": { "mode": "state" },
                  "sourceCleanup": { "allAfter": { "days": 30 } }
                }
                """.formatted(json(card), json(tempDir.resolve("nas"))));
        ResumeStateStore.forPipeline(pipeline)
                .writeCursor(new ItemKey(Files.getLastModifiedTime(behind).toInstant(), "IMG_01.JPG"));

        String printed;
        try (CopybotEngine engine = CopybotEngine.create(Optional.of(CONFIG))) {
            Plan plan = engine.prepare(pipeline, null);
            assertEquals(PipelineStatus.PREPARED, plan.getState().getStatus(),
                    String.valueOf(plan.getState().getFailure()));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PlanPrinter.print(plan, null, new PrintStream(out, true, StandardCharsets.UTF_8));
            printed = out.toString(StandardCharsets.UTF_8);
            plan.discard();
        }

        String all = ResourcesEngine.getString("cli.plan.cleanup.ALL", 30);
        String[] lines = printed.split("\\R");
        for (String line : java.util.Arrays.copyOfRange(lines, 1, lines.length)) { // after the resume point
            if (line.contains("IMG_01.JPG") || line.contains("IMG_02.JPG")) {
                assertTrue(line.endsWith(all), line);
            } else if (line.contains("IMG_03.JPG")) {
                assertFalse(line.contains(all), "recent: kept");
            }
        }
        assertTrue(printed.contains(ResourcesEngine.getString("cli.plan.cleanup.planned", 2, 1)),
                "IMG_01 is skipped by the cursor: never copied\n" + printed);
    }
}
