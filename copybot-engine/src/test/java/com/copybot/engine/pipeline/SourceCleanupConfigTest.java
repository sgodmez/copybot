package com.copybot.engine.pipeline;

import com.copybot.engine.PipelineReader;
import com.copybot.exception.CopybotException;
import com.copybot.resources.ResourcesEngine;
import com.copybot.utils.GsonUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** The sourceCleanup block: reading, and the checks made when the pipeline is loaded (spec source cleanup §4, §6). */
public class SourceCleanupConfigTest {

    @TempDir
    Path tempDir;

    private static final String IN = "\"inSteps\":[{\"action\":\"file.read\",\"actionConfig\":{\"path\":\"D:\\\\in\"}}]";

    private static PipelineConfig parse(String json) {
        return GsonUtil.getGson().fromJson(json, PipelineConfig.class);
    }

    private static String out(String pattern) {
        return "\"outStep\":{\"action\":\"file.write\",\"actionConfig\":{\"outPattern\":\"" + pattern.replace("\\", "\\\\")
                + "\"}}";
    }

    private PipelineConfig read(String fileName, String text) throws IOException {
        return PipelineReader.read(Files.writeString(tempDir.resolve(fileName), text));
    }

    @Test
    public void readsJsonAndYaml() throws IOException {
        PipelineConfig json = read("p.json", "{\"resume\":{},\"sourceCleanup\":{\"copiedAfter\":"
                + "{\"days\":30,\"age\":\"copy\"},\"allAfter\":{\"days\":365}}}");
        PipelineConfig yaml = read("p.yaml", """
                resume: {}
                sourceCleanup:
                  copiedAfter: { days: 30, age: copy }
                  allAfter: { days: 365 }
                """);

        for (PipelineConfig config : List.of(json, yaml)) {
            assertEquals(30, config.sourceCleanup().copiedAfter().days());
            assertEquals(CleanupAge.COPY, config.sourceCleanup().copiedAfter().age());
            assertEquals(365, config.sourceCleanup().allAfter().days());
            assertNull(config.sourceCleanup().allAfter().untilResumePoint());
        }
        assertNull(read("n.json", "{}").sourceCleanup());
        PipelineConfig unticked = read("u.yaml", """
                resume: { mode: state }
                sourceCleanup:
                  allAfter: { days: 365, untilResumePoint: false }
                """);
        assertEquals(Boolean.FALSE, unticked.sourceCleanup().allAfter().untilResumePoint());
        PipelineConfig withoutResume = read("w.yaml", """
                sourceCleanup:
                  allAfter: { days: 365 }
                """);
        assertFalse(withoutResume.sourceCleanup().allAfter().effectiveUntilResumePoint(withoutResume.resumeMode()));
    }

    @Test
    public void defaultsAgeToFile() throws IOException {
        PipelineConfig config = read("p.json", "{\"sourceCleanup\":{\"copiedAfter\":{\"days\":3}}}");

        assertNull(config.sourceCleanup().copiedAfter().age());
        assertEquals(CleanupAge.FILE, config.sourceCleanup().copiedAfter().effectiveAge());
        assertNull(config.sourceCleanup().allAfter());
    }

    @Test
    public void refusesZeroDays() {
        for (String block : List.of("{\"copiedAfter\":{\"days\":0}}", "{\"copiedAfter\":{\"days\":-2}}",
                "{\"copiedAfter\":{\"age\":\"file\"}}", "{\"allAfter\":{\"days\":0}}", "{\"allAfter\":{}}")) {
            String json = "{\"resume\":{\"mode\":\"state\"},\"sourceCleanup\":" + block + "}";
            assertTrue(PipelineChecks.sourceCleanupRefusal(parse(json)).isPresent(), block);
            assertThrows(CopybotException.class, () -> read("p.json", json), block);
        }
        assertTrue(PipelineChecks.sourceCleanupRefusal(
                parse("{\"sourceCleanup\":{\"copiedAfter\":{\"days\":1}}}")).isEmpty());
    }

    @Test
    public void refusesUnknownAge() {
        CopybotException e = assertThrows(CopybotException.class,
                () -> read("p.json", "{\"sourceCleanup\":{\"copiedAfter\":{\"days\":3,\"age\":\"week\"}}}"));
        assertTrue(e.getMessage().contains("week"), e.getMessage());
        assertThrows(CopybotException.class,
                () -> read("q.json", "{\"sourceCleanup\":{\"copiedAfter\":{\"days\":3,\"age\":7}}}"));
    }

    @Test
    public void allAfterAcceptedWithoutResume() throws IOException {
        for (String resume : List.of("", "\"resume\":{\"mode\":\"none\"},", "\"resume\":{\"mode\":\"state\"},")) {
            String json = "{" + resume + "\"sourceCleanup\":{\"allAfter\":{\"days\":10}}}";
            assertEquals(Optional.empty(), PipelineChecks.sourceCleanupRefusal(parse(json)), json);
            assertEquals(10, read("p.json", json).sourceCleanup().allAfter().days());
        }
    }

    @Test
    public void untilResumePointDefaultsTrueWithResume() {
        for (String resume : List.of("{}", "{\"mode\":\"state\"}", "{\"mode\":\"destination\"}")) {
            PipelineConfig config = parse("{\"resume\":" + resume + ",\"sourceCleanup\":{\"allAfter\":{\"days\":10}}}");
            assertNull(config.sourceCleanup().allAfter().untilResumePoint());
            assertTrue(config.sourceCleanup().allAfter().effectiveUntilResumePoint(config.resumeMode()), resume);
        }
        PipelineConfig unticked = parse("{\"resume\":{},\"sourceCleanup\":{\"allAfter\":{\"days\":10,"
                + "\"untilResumePoint\":false}}}");
        assertFalse(unticked.sourceCleanup().allAfter().effectiveUntilResumePoint(unticked.resumeMode()));
        assertEquals(Optional.empty(), PipelineChecks.sourceCleanupRefusal(unticked));
    }

    @Test
    public void untilResumePointDefaultsFalseWithoutResume() {
        for (String resume : List.of("", "\"resume\":{\"mode\":\"none\"},")) {
            PipelineConfig config = parse("{" + resume + "\"sourceCleanup\":{\"allAfter\":{\"days\":10}}}");
            assertFalse(config.sourceCleanup().allAfter().effectiveUntilResumePoint(config.resumeMode()), resume);
            PipelineConfig unticked = parse("{" + resume + "\"sourceCleanup\":{\"allAfter\":{\"days\":10,"
                    + "\"untilResumePoint\":false}}}");
            assertEquals(Optional.empty(), PipelineChecks.sourceCleanupRefusal(unticked), resume);
        }
    }

    @Test
    public void untilResumePointTrueRefusedWithoutResume() {
        for (String resume : List.of("", "\"resume\":{\"mode\":\"none\"},")) {
            String json = "{" + resume + "\"sourceCleanup\":{\"allAfter\":{\"days\":10,\"untilResumePoint\":true}}}";
            Optional<String> refusal = PipelineChecks.sourceCleanupRefusal(parse(json));
            assertTrue(refusal.isPresent(), json);
            assertTrue(refusal.get().contains("untilResumePoint"), refusal.get());
            CopybotException e = assertThrows(CopybotException.class, () -> read("p.json", json));
            assertEquals(refusal.get(), e.getMessage());
        }
    }

    @Test
    public void untilResumePointMustBeABoolean() {
        for (String value : List.of("\"no\"", "\"false\"", "0", "{}")) {
            String json = "{\"resume\":{},\"sourceCleanup\":{\"allAfter\":{\"days\":10,\"untilResumePoint\":" + value
                    + "}}}";
            CopybotException e = assertThrows(CopybotException.class, () -> read("p.json", json), value);
            assertTrue(e.getMessage().contains("untilResumePoint"), e.getMessage());
        }
    }

    @Test
    public void allAfterRefusedWhenOutputInsideInput() {
        String cleanup = "\"resume\":{},\"sourceCleanup\":{\"allAfter\":{\"days\":10}}";
        // under the input
        assertTrue(PipelineChecks.sourceCleanupRefusal(
                parse("{" + IN + "," + out("D:\\in\\{Y}\\{name}") + "," + cleanup + "}")).isPresent());
        // containing the input
        assertTrue(PipelineChecks.sourceCleanupRefusal(
                parse("{" + IN + "," + out("D:\\{Y}\\{name}") + "," + cleanup + "}")).isPresent());
        // a secondary output
        assertTrue(PipelineChecks.sourceCleanupRefusal(parse("{" + IN + "," + out("E:\\out\\{name}")
                + ",\"secondaryOutputs\":[{\"name\":\"a\",\"outStep\":{\"action\":\"file.write\","
                + "\"actionConfig\":{\"outPattern\":\"D:\\\\in\\\\thumbs\\\\{name}\"}}}]," + cleanup + "}"))
                .isPresent());
        // the message tells why
        String message = PipelineChecks.sourceCleanupRefusal(
                parse("{" + IN + "," + out("D:\\in\\{Y}\\{name}") + "," + cleanup + "}")).orElseThrow();
        assertTrue(message.contains("D:"), message);
    }

    @Test
    public void allAfterAcceptedWhenOutputOutsideInput() {
        String cleanup = "\"resume\":{},\"sourceCleanup\":{\"allAfter\":{\"days\":10}}";
        assertEquals(Optional.empty(), PipelineChecks.sourceCleanupRefusal(
                parse("{" + IN + "," + out("D:\\out\\{Y}\\{name}") + "," + cleanup + "}")));
        // a sibling whose name starts like the input
        assertEquals(Optional.empty(), PipelineChecks.sourceCleanupRefusal(
                parse("{" + IN + "," + out("D:\\input2\\{name}") + "," + cleanup + "}")));
        // MTP input: never refused
        assertEquals(Optional.empty(), PipelineChecks.sourceCleanupRefusal(parse(
                "{\"inSteps\":[{\"plugin\":\"mtp\",\"action\":\"mtp.read\",\"actionConfig\":{\"device\":\"D:\\\\in\"}}],"
                        + out("D:\\in\\{name}") + "," + cleanup + "}")));
    }

    @Test
    public void allAfterRefusedForNestedRemoteLocations() {
        String cleanup = "\"resume\":{},\"sourceCleanup\":{\"allAfter\":{\"days\":10}}";
        String in = "\"inSteps\":[{\"action\":\"sftp.read\",\"actionConfig\":{\"host\":\"nas\",\"folder\":\"/photos\"}}]";
        String same = "\"outStep\":{\"action\":\"sftp.write\",\"actionConfig\":{\"host\":\"NAS\","
                + "\"outPattern\":\"/photos/{Y}/{name}\"}}";
        String other = "\"outStep\":{\"action\":\"sftp.write\",\"actionConfig\":{\"host\":\"other\","
                + "\"outPattern\":\"/photos/{Y}/{name}\"}}";
        assertTrue(PipelineChecks.sourceCleanupRefusal(parse("{" + in + "," + same + "," + cleanup + "}")).isPresent());
        assertTrue(PipelineChecks.sourceCleanupRefusal(parse("{" + in + "," + other + "," + cleanup + "}")).isEmpty());
    }

    @Test
    public void ownPatternsInsideAnInputAreFoundWithAllAfter() {
        String cleanup = "\"resume\":{},\"sourceCleanup\":{\"allAfter\":{\"days\":10}}";
        PipelineConfig local = parse("{" + IN + "," + out("E:\\out\\{name}") + "," + cleanup + "}");
        OwnPatternRoots roots = PipelineChecks.ownPatternRoots(local,
                List.of("D:\\in\\sorted\\{name}", "E:\\elsewhere\\{name}"));

        assertTrue(roots.isInsideInput("D:\\in\\sorted\\{name}"));
        assertFalse(roots.isInsideInput("E:\\elsewhere\\{name}"));
        assertTrue(roots.covers("D:\\in\\sorted\\2024\\IMG_1.JPG"));
        assertTrue(roots.covers("d:\\IN\\Sorted\\IMG_1.JPG"), "a Windows path: case ignored");
        assertFalse(roots.covers("D:\\in\\IMG_1.JPG"), "the input itself, outside the root");
        assertFalse(roots.covers("E:\\elsewhere\\IMG_1.JPG"));
        assertEquals(1, roots.warnings().size());
        assertTrue(roots.warnings().getFirst().contains("D:\\in\\sorted\\{name}"), roots.warnings().getFirst());
        // copiedAfter alone: the copies are proven, nothing found
        PipelineConfig copied = parse("{" + IN + "," + out("E:\\out\\{name}")
                + ",\"sourceCleanup\":{\"copiedAfter\":{\"days\":10}}}");
        assertFalse(PipelineChecks.ownPatternRoots(copied, List.of("D:\\in\\sorted\\{name}"))
                .isInsideInput("D:\\in\\sorted\\{name}"));

        String sftpIn = "\"inSteps\":[{\"action\":\"sftp.read\",\"actionConfig\":{\"host\":\"nas\",\"folder\":\"/photos\"}}]";
        String sftpOut = "\"outStep\":{\"action\":\"sftp.write\",\"actionConfig\":{\"host\":\"NAS\","
                + "\"outPattern\":\"/backup/{name}\"}}";
        OwnPatternRoots remote = PipelineChecks.ownPatternRoots(parse("{" + sftpIn + "," + sftpOut + "," + cleanup + "}"),
                List.of("/photos/sorted/{name}"));
        assertTrue(remote.covers("sftp://NAS/photos/sorted/IMG_1.JPG"));
        assertFalse(remote.covers("sftp://nas/photos/IMG_1.JPG"));
        assertFalse(remote.covers("ftp://nas/photos/sorted/IMG_1.JPG"), "another protocol");

        String s3In = "\"inSteps\":[{\"action\":\"s3.read\",\"actionConfig\":{\"endpoint\":\"e\",\"bucket\":\"b\","
                + "\"folder\":\"photos\"}}]";
        String s3Out = "\"outStep\":{\"action\":\"s3.write\",\"actionConfig\":{\"endpoint\":\"e\",\"bucket\":\"b\","
                + "\"outPattern\":\"backup/{name}\"}}";
        OwnPatternRoots s3 = PipelineChecks.ownPatternRoots(parse("{" + s3In + "," + s3Out + "," + cleanup + "}"),
                List.of("photos/sorted/{name}"));
        assertTrue(s3.covers("s3://b/photos/sorted/IMG_1.JPG"), "an s3 location names its bucket only");
        assertFalse(s3.covers("s3://b/photos/IMG_1.JPG"));
    }

    @Test
    public void warnsWithArchives() {
        PipelineConfig config = parse("{\"archives\":{\"unfold\":true},\"sourceCleanup\":{\"copiedAfter\":{\"days\":3}}}");

        assertEquals(List.of(ResourcesEngine.getString("sourcecleanup.warn.archives")),
                PipelineChecks.sourceCleanupWarnings(config));
        assertEquals(List.of(), PipelineChecks.sourceCleanupWarnings(
                parse("{\"sourceCleanup\":{\"copiedAfter\":{\"days\":3}},\"archives\":{\"unfold\":false}}")));
        assertEquals(List.of(), PipelineChecks.sourceCleanupWarnings(parse("{\"archives\":{\"unfold\":true}}")));
    }

    @Test
    public void warnsWhenCopiedAfterWithoutReadBack() {
        String cleanup = "\"sourceCleanup\":{\"copiedAfter\":{\"days\":3}}";
        PipelineConfig size = parse("{" + out("D:\\out\\{name}") + "," + cleanup + "}");
        assertEquals(List.of(ResourcesEngine.getString("write.warn.delete-without-read-back", "size")),
                PipelineChecks.sourceCleanupWarnings(size));
        PipelineConfig readBack = parse("{\"outStep\":{\"action\":\"file.write\",\"actionConfig\":{"
                + "\"outPattern\":\"D:\\\\out\\\\{name}\",\"verify\":\"readBack\"}}," + cleanup + "}");
        assertEquals(List.of(), PipelineChecks.sourceCleanupWarnings(readBack));
        PipelineConfig none = parse("{\"outStep\":{\"action\":\"file.write\",\"actionConfig\":{"
                + "\"outPattern\":\"D:\\\\out\\\\{name}\",\"verify\":\"none\"}},\"sourceCleanup\":{\"allAfter\":{\"days\":3}},"
                + "\"resume\":{}}");
        assertEquals(List.of(), PipelineChecks.sourceCleanupWarnings(none), "allAfter only: no warning");
    }

    @Test
    public void copiedAfterAcceptedWithoutResume() throws IOException {
        PipelineConfig config = read("p.json", "{\"resume\":{\"mode\":\"none\"},"
                + "\"sourceCleanup\":{\"copiedAfter\":{\"days\":30}}}");

        assertEquals(Optional.empty(), PipelineChecks.sourceCleanupRefusal(config));
        assertEquals(Optional.empty(), PipelineChecks.sourceCleanupRefusal(
                parse("{" + IN + "," + out("D:\\in\\{name}") + ",\"sourceCleanup\":{\"copiedAfter\":{\"days\":30}}}")));
    }
}
