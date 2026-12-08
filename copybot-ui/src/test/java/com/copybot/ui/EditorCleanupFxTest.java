package com.copybot.ui;

import com.copybot.engine.pipeline.StepType;
import com.copybot.engine.plugin.CatalogAction;
import com.copybot.engine.plugin.PluginCatalog;
import com.copybot.plugin.api.config.ConfigSchema;
import com.copybot.plugin.api.config.PatternField;
import com.copybot.plugin.api.config.Required;
import com.copybot.resources.ResourcesEngine;
import com.copybot.ui.EditorController.EditorNode;
import com.copybot.ui.model.PipelineDocument;
import com.copybot.ui.model.PipelineDocument.Section;
import com.copybot.ui.model.PipelineDocument.StepAddress;
import com.copybot.ui.model.StepCatalog;
import com.copybot.ui.util.Views;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.stage.Stage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The "Source cleanup" section of the pipeline form (spec delete-source-by-age §8); skipped without display. */
public class EditorCleanupFxTest {

    private static final AtomicBoolean TOOLKIT = new AtomicBoolean();

    record WriteConfig(@Required @PatternField String outPattern, Boolean deleteSource) {
    }

    private static final StepCatalog CATALOG = new StepCatalog(new PluginCatalog(List.of(
            new CatalogAction(CatalogAction.EMBEDDED_PLUGIN, CatalogAction.EMBEDDED_PLUGIN, null, "file.write",
                    StepType.OUT, "write", "write description",
                    ConfigSchema.of(WriteConfig.class).withKeyPrefix("plugin.file.write"), Map.of())), List.of()));

    private static final String PIPELINE = """
            {
              "outStep": { "action": "file.write",
                           "actionConfig": { "outPattern": "/nas/{name}", "deleteSource": true } }%s
            }
            """;

    private static final List<Stage> STAGES = new CopyOnWriteArrayList<>();

    @AfterEach
    void closeStages() throws Exception {
        if (TOOLKIT.get()) {
            onFx(() -> {
                STAGES.forEach(Stage::hide);
                STAGES.clear();
                return null;
            });
        }
    }

    @BeforeAll
    static void startToolkit() throws InterruptedException {
        ResourcesEngine.registerBundle("com.copybot.ui.i18n.uiBundle");
        CountDownLatch started = new CountDownLatch(1);
        try {
            Platform.startup(started::countDown);
            TOOLKIT.set(started.await(10, TimeUnit.SECONDS));
        } catch (IllegalStateException alreadyStarted) {
            TOOLKIT.set(true);
        } catch (RuntimeException | UnsatisfiedLinkError noDisplay) {
            TOOLKIT.set(false);
        }
        if (TOOLKIT.get()) {
            Platform.setImplicitExit(false);
        }
    }

    private static <T> T onFx(Callable<T> work) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        Platform.runLater(() -> {
            try {
                result.complete(work.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result.get(10, TimeUnit.SECONDS);
    }

    private record Editor(EditorController controller, Parent root, PipelineDocument document) {

        static Editor of(PipelineDocument document) {
            Views.Loaded<EditorController> view = Views.load("editor-view.fxml");
            Stage stage = new Stage();
            STAGES.add(stage);
            stage.setScene(new Scene(view.root()));
            view.controller().init(stage, document, CATALOG, null, null);
            view.root().applyCss();
            view.root().layout();
            return new Editor(view.controller(), view.root(), document);
        }

        @SuppressWarnings("unchecked")
        TreeView<EditorNode> tree() {
            return (TreeView<EditorNode>) root.lookup(".tree-view");
        }

        void select(EditorNode node) {
            tree().getSelectionModel().select(find(tree().getRoot(), node));
        }

        List<Node> form() {
            List<Node> nodes = new ArrayList<>();
            collect(((ScrollPane) root.lookup(".scroll-pane")).getContent(), nodes);
            return nodes;
        }

        List<CheckBox> checks() {
            return form().stream().filter(CheckBox.class::isInstance).map(CheckBox.class::cast).toList();
        }

        private static void collect(Node node, List<Node> nodes) {
            nodes.add(node);
            if (node instanceof Parent parent) {
                parent.getChildrenUnmodifiable().forEach(child -> collect(child, nodes));
            }
        }
    }

    private static TreeItem<EditorNode> find(TreeItem<EditorNode> item, EditorNode node) {
        if (node.equals(item.getValue())) {
            return item;
        }
        for (TreeItem<EditorNode> child : item.getChildren()) {
            TreeItem<EditorNode> found = find(child, node);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static boolean shown(Editor editor, String key) {
        String text = ResourcesEngine.getString(key);
        return editor.form().stream().filter(Label.class::isInstance).map(Label.class::cast)
                .anyMatch(label -> label.getText().contains(text) && label.isVisible());
    }

    @Test
    public void untilResumePointIsGreyedWithoutResumeAndFollowsIt() throws Exception {
        assumeTrue(TOOLKIT.get(), "no JavaFX toolkit (no display)");
        onFx(() -> {
            Editor editor = Editor.of(PipelineDocument.parse(String.format(PIPELINE, "")));
            List<CheckBox> checks = editor.checks();
            assertEquals(3, checks.size());
            CheckBox copied = checks.get(0);
            CheckBox all = checks.get(1);
            CheckBox until = checks.get(2);
            assertEquals(ResourcesEngine.getString("editor.cleanup.all-after"), all.getText());
            assertEquals(ResourcesEngine.getString("editor.cleanup.until-resume-point"), until.getText());
            assertFalse(all.isDisable(), "allAfter is accepted without resume");
            assertFalse(copied.isDisable());
            assertTrue(until.isDisable(), "no resume mode: no copy cursor");
            assertFalse(until.isSelected());

            all.setSelected(true);
            assertEquals(365, editor.document().allAfterDays());
            assertTrue(until.isDisable());
            assertFalse(until.isSelected(), "unticked and greyed without resume");
            assertTrue(shown(editor, "editor.cleanup.all-after.warning"));
            assertTrue(shown(editor, "editor.cleanup.until-resume-point.off-warning"), "no bound: the warning");

            editor.document().setResumeMode("state");
            editor.select(EditorNode.section(StepAddress.MAIN, Section.OUT));
            editor.select(new EditorNode(EditorController.Kind.PIPELINE, StepAddress.MAIN, null, -1));
            all = editor.checks().get(1);
            until = editor.checks().get(2);
            assertTrue(all.isSelected());
            assertFalse(until.isDisable());
            assertTrue(until.isSelected(), "ticked by default with a resume");
            assertFalse(shown(editor, "editor.cleanup.until-resume-point.off-warning"));

            until.setSelected(false);
            assertFalse(editor.document().allAfterUntilResumePoint());
            assertTrue(editor.document().toJson().contains("untilResumePoint"));
            assertTrue(shown(editor, "editor.cleanup.until-resume-point.off-warning"), "unticked: the warning");
            until.setSelected(true);
            assertFalse(editor.document().toJson().contains("untilResumePoint"));

            all.setSelected(false);
            assertEquals(0, editor.document().allAfterDays());
            assertTrue(until.isDisable(), "allAfter off: nothing to bound");
            return null;
        });
    }

    @Test
    public void allAfterRemembersTheDaysWhenTickedAgain() throws Exception {
        assumeTrue(TOOLKIT.get(), "no JavaFX toolkit (no display)");
        onFx(() -> {
            Editor editor = Editor.of(PipelineDocument.parse(String.format(PIPELINE,
                    ", \"sourceCleanup\": { \"allAfter\": { \"days\": 90 } }")));
            CheckBox all = editor.checks().get(1);
            assertTrue(all.isSelected());

            all.setSelected(false);
            assertEquals(0, editor.document().allAfterDays());
            all.setSelected(true);

            assertEquals(90, editor.document().allAfterDays(), "the last days typed");
            return null;
        });
    }

    @Test
    public void copiedAfterReplacesDeleteSourceOfTheMainOutput() throws Exception {
        assumeTrue(TOOLKIT.get(), "no JavaFX toolkit (no display)");
        onFx(() -> {
            Editor editor = Editor.of(PipelineDocument.parse(String.format(PIPELINE, "")));
            editor.checks().get(0).setSelected(true);
            assertEquals(30, editor.document().copiedAfterDays());
            assertFalse(editor.document().toJson().contains("deleteSource"));

            @SuppressWarnings("unchecked")
            ComboBox<String> age = (ComboBox<String>) editor.form().stream().filter(ComboBox.class::isInstance)
                    .filter(n -> ((ComboBox<?>) n).getItems().contains("copy")).findFirst().orElseThrow();
            age.setValue("copy");
            assertEquals("copy", editor.document().copiedAfterAge());

            editor.select(EditorNode.step(StepAddress.main(Section.OUT, 0)));
            ComboBox<?> deleteSource = (ComboBox<?>) editor.form().stream().filter(ComboBox.class::isInstance)
                    .filter(n -> ((ComboBox<?>) n).getItems().contains("true")).findFirst().orElseThrow();
            assertTrue(deleteSource.isDisable());

            editor.select(new EditorNode(EditorController.Kind.PIPELINE, StepAddress.MAIN, null, -1));
            editor.checks().get(0).setSelected(false);
            assertEquals(0, editor.document().copiedAfterDays());
            assertFalse(editor.document().toJson().contains("sourceCleanup"));
            return null;
        });
    }
}
