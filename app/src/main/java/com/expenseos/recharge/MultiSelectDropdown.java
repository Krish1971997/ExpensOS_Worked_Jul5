package com.expenseos.recharge;

import android.text.TextUtils;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A dropdown-style TextView that opens a multi-choice dialog.
 * An empty selection means "no filter" (everything passes).
 */
public class MultiSelectDropdown {

    private final TextView view;
    private final String allLabel;     // shown when nothing is selected, e.g. "All operators"
    private final String dialogTitle;
    private final List<String> options = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>();
    private Runnable onChange;

    public MultiSelectDropdown(TextView view, String allLabel, String dialogTitle) {
        this.view = view;
        this.allLabel = allLabel;
        this.dialogTitle = dialogTitle;
        view.setOnClickListener(v -> showDialog());
        refreshLabel();
    }

    public void setOnChange(Runnable onChange) {
        this.onChange = onChange;
    }

    /**
     * Copy of the selected values; empty = no filter.
     */
    public Set<String> getSelected() {
        return new LinkedHashSet<>(selected);
    }

    /**
     * Replaces the options; selections that still exist are kept.
     */
    public void setOptions(List<String> values) {
        options.clear();
        options.addAll(values);
        selected.retainAll(options);
        refreshLabel();
    }

    private void showDialog() {
        if (options.isEmpty()) return;  // nothing synced yet

        String[] items = options.toArray(new String[0]);
        boolean[] checked = new boolean[items.length];
        for (int i = 0; i < items.length; i++) checked[i] = selected.contains(items[i]);

        new AlertDialog.Builder(view.getContext())
                .setTitle(dialogTitle)
                .setMultiChoiceItems(items, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Apply", (d, w) -> {
                    selected.clear();
                    for (int i = 0; i < items.length; i++) {
                        if (checked[i]) selected.add(items[i]);
                    }
                    changed();
                })
                .setNeutralButton("Clear", (d, w) -> {
                    selected.clear();
                    changed();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void changed() {
        refreshLabel();
        if (onChange != null) onChange.run();
    }

    // 0 selected -> "All ...", 1-2 selected -> the names, more -> "N selected"
    private void refreshLabel() {
        if (selected.isEmpty()) view.setText(allLabel);
        else if (selected.size() <= 2) view.setText(TextUtils.join(", ", selected));
        else view.setText(selected.size() + " selected");
    }
}