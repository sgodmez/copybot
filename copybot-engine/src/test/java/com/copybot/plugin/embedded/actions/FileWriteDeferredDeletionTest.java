package com.copybot.plugin.embedded.actions;

import com.copybot.plugin.api.action.Companion;
import com.copybot.plugin.api.action.CompanionLink;
import com.copybot.plugin.api.action.CompanionRole;
import com.copybot.plugin.api.action.WorkItem;
import com.copybot.plugin.api.action.WriteContext;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** An item marked deferred (plugin API 1.3): the out step requests the deletion, the engine deletes later. */
public class FileWriteDeferredDeletionTest {

    @TempDir
    Path tempDir;

    private FileWriteAction action(String extra) {
        FileWriteAction action = new FileWriteAction();
        String pattern = tempDir.resolve("nas").toString().replace("\\", "/") + "/{name}";
        action.loadConfig(JsonParser.parseString("{\"outPattern\":\"" + pattern + "\"" + extra + "}"));
        return action;
    }

    private WorkItem plain(String name, String content) throws IOException {
        Path file = Files.writeString(Files.createDirectories(tempDir.resolve("card")).resolve(name), content);
        WorkItem item = new WorkItem(file);
        item.getMetadatas().setSize((long) content.length());
        item.getMetadatas().display().put("name", name);
        return item;
    }

    /** As the engine marks it: source kept first, then deferred on the copy. */
    private static WorkItem deferred(WorkItem item) {
        WorkItem marked = item.withSourceKept();
        marked.setSourceDeletionDeferred(true);
        return marked;
    }

    private Path nas(String name, String content) throws IOException {
        Path file = tempDir.resolve("nas").resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    private Path card(String name) {
        return tempDir.resolve("card").resolve(name);
    }

    @Test
    public void deferredWrittenItemRequestsAndKeepsSource() throws IOException {
        WorkItem item = deferred(plain("a.jpg", "abc"));

        action(",\"deleteSource\":true").write(item, WriteContext.newRun());

        assertEquals("abc", Files.readString(tempDir.resolve("nas").resolve("a.jpg")));
        assertTrue(Files.exists(card("a.jpg")));
        assertTrue(item.isSourceDeletionRequested());
        assertFalse(item.isDeleted());
    }

    @Test
    public void deferredWorksWithoutDeleteSourceSetting() throws IOException {
        WorkItem item = deferred(plain("a.jpg", "abc"));

        action(",\"deleteSource\":false").write(item, WriteContext.newRun());

        assertTrue(item.isSourceDeletionRequested());
        assertTrue(Files.exists(card("a.jpg")));
    }

    @Test
    public void theRequestReachesTheObjectTheEngineHolds() throws IOException {
        WorkItem held = deferred(plain("a.jpg", "abc"));
        WorkItem handed = held.withContent(() -> {
            try {
                return Files.newInputStream(card("a.jpg"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, 3);
        assertTrue(handed.isSourceDeletionDeferred(), "a process step keeps the mark");

        action("").write(handed, WriteContext.newRun());

        assertTrue(held.isSourceDeletionRequested());
    }

    @Test
    public void aBranchCopyIsNeverDeferred() throws IOException {
        WorkItem branch = deferred(plain("a.jpg", "abc")).copyForDryRun().withSourceKept();

        assertFalse(branch.isSourceDeletionDeferred());
        action("").write(branch, WriteContext.newRun());
        assertFalse(branch.isSourceDeletionRequested());
    }

    @Test
    public void deferredIdenticalPartialHashDoesNotRequest() throws IOException {
        nas("a.jpg", "abc");
        WorkItem item = deferred(plain("a.jpg", "abc"));

        assertTrue(action("").write(item, WriteContext.newRun()).isSkipped());

        assertFalse(item.isSourceDeletionRequested());
    }

    @Test
    public void deferredIdenticalFullHashRequests() throws IOException {
        nas("a.jpg", "abc");
        WorkItem item = deferred(plain("a.jpg", "abc"));

        assertTrue(action(",\"onConflict\":{\"compare\":\"fullHash\"}").write(item, WriteContext.newRun()).isSkipped());

        assertTrue(item.isSourceDeletionRequested());
        assertTrue(Files.exists(card("a.jpg")));
    }

    @Test
    public void deferredGroupRequestsForMainAndCopyCompanionsOnly() throws IOException {
        WorkItem copyXmp = deferred(plain("IMG_1.xmp", "xmp"));
        WorkItem readJpg = plain("IMG_1.JPG", "jpg");
        WorkItem main = plain("IMG_1.CR3", "raw").withCompanions(List.of(
                new Companion(copyXmp, CompanionRole.COPY, CompanionLink.BASE, ".xmp"),
                new Companion(readJpg, CompanionRole.READ, CompanionLink.BASE, ".JPG")));
        WorkItem marked = deferred(main);

        action(",\"deleteSource\":true").write(marked, WriteContext.newRun());

        assertTrue(marked.isSourceDeletionRequested());
        assertTrue(copyXmp.isSourceDeletionRequested());
        assertFalse(readJpg.isSourceDeletionRequested());
        assertTrue(Files.exists(card("IMG_1.CR3")) && Files.exists(card("IMG_1.xmp")) && Files.exists(card("IMG_1.JPG")));
    }

    @Test
    public void aDeferredMainProtectsAnUnmarkedCopyCompanion() throws IOException {
        WorkItem unmarked = plain("IMG_1.xmp", "xmp");
        WorkItem main = plain("IMG_1.CR3", "raw").withCompanions(List.of(
                new Companion(unmarked, CompanionRole.COPY, CompanionLink.BASE, ".xmp")));
        WorkItem marked = deferred(main);

        action(",\"deleteSource\":true").write(marked, WriteContext.newRun());

        assertTrue(Files.exists(card("IMG_1.xmp")), "nothing is deleted now");
        assertTrue(Files.exists(card("IMG_1.CR3")));
        assertTrue(unmarked.isSourceDeletionRequested());
        assertTrue(marked.isSourceDeletionRequested());
        assertFalse(unmarked.isDeleted());
    }

    @Test
    public void requestSourceDeletionOnABranchCopyIsIgnored() throws IOException {
        WorkItem original = deferred(plain("a.jpg", "abc"));
        WorkItem branch = original.withSourceKept();

        branch.requestSourceDeletion();

        assertFalse(original.isSourceDeletionRequested());
    }

    @Test
    public void aDeferredItemIsForcedToDiskWithoutDeleteSource() throws IOException {
        FileWriteSettings off = FileWriteSettings.of(new com.google.gson.Gson().fromJson("{\"outPattern\":\"x\",\"deleteSource\":false}", FileWriteConfig.class));
        WorkItem item = plain("a.jpg", "abc");
        assertFalse(SafeFileWriter.forcesToDisk(off, item));
        assertTrue(SafeFileWriter.forcesToDisk(off, deferred(item)));
    }

    @Test
    public void sourceKeptOnlyStillWarnsAndKeeps() throws IOException {
        WorkItem item = plain("a.jpg", "abc").withSourceKept();

        action(",\"deleteSource\":true").write(item, WriteContext.newRun());

        assertFalse(item.isSourceDeletionRequested());
        assertTrue(Files.exists(card("a.jpg")));
        assertFalse(item.isDeleted());
    }
}
