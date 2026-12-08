package com.copybot.ui;

import com.copybot.resources.ResourcesEngine;
import com.copybot.ui.model.PipelineDocument;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.Spinner;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;

/**
 * The "Source cleanup" section of the pipeline form (spec delete-source-by-age §8): "copiedAfter" and "allAfter" with
 * their number of days. The first replaces "deleteSource" of the main output; the second is bounded by the copy
 * cursor when "only up to the resume point" is ticked (the default with a resume; greyed without, no bound).
 */
final class CleanupForm {

    static final int DEFAULT_COPIED_DAYS = 30;
    static final int DEFAULT_ALL_DAYS = 365;
    private static final int MAX_DAYS = 36500;

    private final PipelineDocument document;
    private final CheckBox copiedAfter = new CheckBox(ResourcesEngine.getString("editor.cleanup.copied-after"));
    private final Spinner<Integer> copiedDays = new Spinner<>(1, MAX_DAYS, DEFAULT_COPIED_DAYS);
    private final ComboBox<String> age = new ComboBox<>();
    private final CheckBox allAfter = new CheckBox(ResourcesEngine.getString("editor.cleanup.all-after"));
    private final Spinner<Integer> allDays = new Spinner<>(1, MAX_DAYS, DEFAULT_ALL_DAYS);
    private final Label warning = new Label("⚠ " + ResourcesEngine.getString("editor.cleanup.all-after.warning"));
    private final CheckBox untilResumePoint =
            new CheckBox(ResourcesEngine.getString("editor.cleanup.until-resume-point"));
    private final Label unboundedWarning =
            new Label("⚠ " + ResourcesEngine.getString("editor.cleanup.until-resume-point.off-warning"));
    private final Tooltip untilTip =
            new Tooltip(ResourcesEngine.getString("editor.cleanup.until-resume-point.no-resume"));
    private final HBox untilRow;
    private final VBox node;
    private boolean syncing;

    CleanupForm(PipelineDocument document) {
        this.document = document;
        age.getItems().addAll(PipelineDocument.CLEANUP_AGES);
        age.setConverter(new StringConverter<>() {
            @Override
            public String toString(String value) {
                return value == null ? "" : ResourcesEngine.getString("editor.cleanup.age." + value);
            }

            @Override
            public String fromString(String s) {
                return s; // not editable
            }
        });
        for (Spinner<Integer> spinner : java.util.List.of(copiedDays, allDays)) {
            spinner.setEditable(true);
            spinner.setPrefWidth(90);
            // a typed number counts when the focus leaves the field
            spinner.getEditor().focusedProperty().addListener((obs, was, focused) -> {
                if (!focused) {
                    try {
                        spinner.getValueFactory().setValue(Integer.parseInt(spinner.getEditor().getText().trim()));
                    } catch (NumberFormatException e) {
                        spinner.getEditor().setText(String.valueOf(spinner.getValue()));
                    }
                }
            });
        }
        for (Label label : java.util.List.of(warning, unboundedWarning)) {
            label.setWrapText(true);
            label.setStyle("-fx-text-fill: #c87f0a;");
        }
        copiedAfter.setTooltip(new Tooltip(ResourcesEngine.getString("editor.cleanup.copied-after.tip")));

        Runnable copied = () -> {
            if (!syncing) {
                document.setCopiedAfter(copiedAfter.isSelected() ? copiedDays.getValue() : 0, age.getValue());
                sync();
            }
        };
        Runnable all = () -> {
            if (!syncing) {
                document.setAllAfter(allAfter.isSelected() ? allDays.getValue() : 0);
                sync();
            }
        };
        copiedAfter.selectedProperty().addListener((obs, old, on) -> copied.run());
        copiedDays.valueProperty().addListener((obs, old, days) -> copied.run());
        age.valueProperty().addListener((obs, old, value) -> copied.run());
        allAfter.selectedProperty().addListener((obs, old, on) -> all.run());
        allDays.valueProperty().addListener((obs, old, days) -> all.run());
        untilResumePoint.selectedProperty().addListener((obs, old, on) -> {
            if (!syncing) {
                document.setAllAfterUntilResumePoint(on);
                sync();
            }
        });

        HBox copiedRow = row(copiedAfter, copiedDays, new Label(ResourcesEngine.getString("editor.cleanup.copied-after.days")), age);
        HBox allRow = row(allAfter, allDays, new Label(ResourcesEngine.getString("editor.cleanup.all-after.days")));
        untilRow = row(untilResumePoint);
        untilRow.setStyle("-fx-padding: 0 0 0 24;"); // under allAfter, which it bounds
        node = new VBox(6, new Label(ResourcesEngine.getString("editor.cleanup")), copiedRow, allRow, untilRow,
                warning, unboundedWarning);
        sync();
    }

    private static HBox row(Node... children) {
        HBox row = new HBox(6, children);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    Node node() {
        return node;
    }

    /** Shows what the document holds; to call when the resume mode changed. */
    void sync() {
        syncing = true;
        try {
            int copied = document.copiedAfterDays();
            copiedAfter.setSelected(copied > 0);
            copiedDays.getValueFactory().setValue(copied > 0 ? copied : copiedDays.getValue());
            copiedDays.setDisable(copied == 0);
            age.setValue(document.copiedAfterAge());
            age.setDisable(copied == 0);

            int all = document.allAfterDays();
            allAfter.setSelected(all > 0);
            // off, the spinner keeps the last days typed: ticking again writes them
            allDays.getValueFactory().setValue(all > 0 ? all : allDays.getValue());
            allDays.setDisable(all == 0);
            boolean resume = document.untilResumePointAvailable();
            boolean bounded = document.allAfterUntilResumePoint();
            untilResumePoint.setSelected(bounded);
            untilResumePoint.setDisable(!resume || all == 0);
            Tooltip.uninstall(untilRow, untilTip);
            if (!resume) {
                Tooltip.install(untilRow, untilTip);
            }
            warning.setVisible(all > 0);
            warning.setManaged(all > 0);
            unboundedWarning.setVisible(all > 0 && !bounded);
            unboundedWarning.setManaged(all > 0 && !bounded);
        } finally {
            syncing = false;
        }
    }

    // for the tests
    CheckBox copiedAfterBox() {
        return copiedAfter;
    }

    CheckBox allAfterBox() {
        return allAfter;
    }

    CheckBox untilResumePointBox() {
        return untilResumePoint;
    }

    Spinner<Integer> copiedDaysSpinner() {
        return copiedDays;
    }

    ComboBox<String> ageBox() {
        return age;
    }
}
