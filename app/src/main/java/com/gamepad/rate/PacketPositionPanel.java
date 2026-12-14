package com.gamepad.rate;

import android.app.Activity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

/** Shared inline controls keep the measurement page in focus during calibration. */
final class PacketPositionPanel {
    private final Activity activity;
    private final PacketRateSession session;
    private final PacketAxes axes;
    private final PacketPositionView plot;
    private final TextView interval, settings, reading, hint;
    private final View options, offsets, ranges;
    private final Spinner format;
    private final CheckBox flipX, flipY;
    private final EditText firstX, firstY;
    private final Button calibrate, manual, apply;
    private long generation;
    private PacketAxes.Format editingType;

    PacketPositionPanel(Activity activity, PacketRateSession session) {
        this.activity = activity;
        this.session = session;
        axes = session.axes;
        plot = activity.findViewById(R.id.xy_plot);
        plot.bind(session, false);
        interval = activity.findViewById(R.id.xy_interval);
        settings = activity.findViewById(R.id.xy_settings);
        options = activity.findViewById(R.id.xy_options);
        offsets = activity.findViewById(R.id.xy_offsets);
        firstX = activity.findViewById(R.id.xy_offset_x);
        firstY = activity.findViewById(R.id.xy_offset_y);
        flipX = activity.findViewById(R.id.xy_flip_x);
        flipY = activity.findViewById(R.id.xy_flip_y);
        reading = activity.findViewById(R.id.xy_reading);
        hint = activity.findViewById(R.id.xy_hint);
        apply = activity.findViewById(R.id.xy_apply);
        calibrate = activity.findViewById(R.id.xy_calibrate);
        manual = activity.findViewById(R.id.xy_manual);
        ranges = activity.findViewById(R.id.xy_ranges);
        format = activity.findViewById(R.id.xy_format);
        ArrayAdapter<PacketAxes.Format> adapter = new ArrayAdapter<>(activity,
                android.R.layout.simple_spinner_item, PacketAxes.Format.values());
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        format.setAdapter(adapter);
        format.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onNothingSelected(AdapterView<?> parent) { }
            @Override public void onItemSelected(AdapterView<?> parent, View view, int index, long id) {
                showOffsets();
            }
        });
        settings.setOnClickListener(view -> toggleOptions());
        apply.setOnClickListener(view -> change(this::applyFormat));
        calibrate.setOnClickListener(view -> change(this::toggleCalibration));
        manual.setOnClickListener(view -> change(this::toggleManual));
        activity.findViewById(R.id.xy_save_range).setOnClickListener(view -> change(this::saveRange));
    }

    private PacketAxes.Format selected() { return (PacketAxes.Format) format.getSelectedItem(); }

    private void showOffsets() {
        PacketAxes.Format next = selected();
        offsets.setVisibility(next.width > 0 ? View.VISIBLE : View.GONE);
        if (next.width > 0) {
            int x, y;
            synchronized (session) {
                x = next == axes.format ? axes.xOffset + 1 : 1;
                y = next == axes.format ? axes.yOffset + 1 : 1 + next.width;
            }
            firstX.setText(Integer.toString(x));
            firstY.setText(Integer.toString(y));
        }
    }

    private void toggleOptions() {
        if (options.getVisibility() == View.VISIBLE) {
            closeOptions();
            return;
        }
        int selection;
        boolean invertX, invertY;
        synchronized (session) {
            generation = session.generation();
            selection = axes.format.ordinal();
            invertX = axes.invertX;
            invertY = axes.invertY;
        }
        format.setSelection(selection);
        flipX.setChecked(invertX);
        flipY.setChecked(invertY);
        showOffsets();
        settings.setText(R.string.xy_close);
        options.setVisibility(View.VISIBLE);
    }

    void closeOptions() {
        if (options.getVisibility() != View.VISIBLE) return;
        synchronized (session) {
            if (generation == session.generation()) axes.calibrating = false;
        }
        settings.setText(R.string.xy_settings);
        options.setVisibility(View.GONE);
        ranges.setVisibility(View.GONE);
    }

    private void change(Runnable action) {
        try {
            action.run();
        } catch (NumberFormatException error) {
            toast("请填写整数");
        } catch (IllegalArgumentException error) {
            toast(error.getMessage());
        }
    }

    private void applyFormat() {
        PacketAxes.Format next = selected();
        int x = next.width == 0 ? 0 : number(firstX) - 1;
        int y = next.width == 0 ? 1 : number(firstY) - 1;
        synchronized (session) {
            checkChannel();
            int length = session.reportFormat().bytesPerReport;
            axes.configure(next, x, y, flipX.isChecked(), flipY.isChecked(), length == 0 ? 65535 : length);
        }
        ranges.setVisibility(View.GONE);
    }

    private void checkChannel() {
        if (generation != session.generation()) throw new IllegalArgumentException("通道已变化，请重新设置");
    }

    private void requireAppliedFormat() {
        checkChannel();
        if (selected() != axes.format || flipX.isChecked() != axes.invertX || flipY.isChecked() != axes.invertY
                || (axes.format.width > 0 && (number(firstX) != axes.xOffset + 1 || number(firstY) != axes.yOffset + 1))) {
            throw new IllegalArgumentException("请先应用格式与方向");
        }
    }

    private void toggleCalibration() {
        boolean finish;
        synchronized (session) {
            requireAppliedFormat();
            finish = axes.calibrating;
            if (finish) axes.finishCalibration();
            else {
                if (!session.isRecording()) throw new IllegalArgumentException("请先开始记录");
                axes.startCalibration();
            }
        }
        ranges.setVisibility(View.GONE);
        if (finish) closeOptions();
    }

    private void toggleManual() {
        if (ranges.getVisibility() == View.VISIBLE) {
            ranges.setVisibility(View.GONE);
            return;
        }
        PacketAxes.Range x, y;
        synchronized (session) {
            requireAppliedFormat();
            if (axes.calibrating) {
                axes.calibrating = false;
                return;
            }
            if (axes.valueType == null) throw new IllegalArgumentException("请先接收可识别的坐标，或选择字节格式");
            editingType = axes.valueType;
            x = axes.range(true);
            y = axes.range(false);
        }
        fill(R.id.xy_min_x, x.min);
        fill(R.id.xy_center_x, x.center);
        fill(R.id.xy_max_x, x.max);
        fill(R.id.xy_min_y, y.min);
        fill(R.id.xy_center_y, y.center);
        fill(R.id.xy_max_y, y.max);
        ranges.setVisibility(View.VISIBLE);
    }

    private void saveRange() {
        PacketAxes.Range x = new PacketAxes.Range(value(R.id.xy_min_x), value(R.id.xy_center_x), value(R.id.xy_max_x));
        PacketAxes.Range y = new PacketAxes.Range(value(R.id.xy_min_y), value(R.id.xy_center_y), value(R.id.xy_max_y));
        synchronized (session) {
            requireAppliedFormat();
            if (editingType != axes.valueType) throw new IllegalArgumentException("坐标编码已变化，请重新打开手动范围");
            axes.setRanges(x, y);
        }
        closeOptions();
    }

    private void fill(int id, int value) {
        ((EditText) activity.findViewById(id)).setText(Integer.toString(value));
    }

    private int value(int id) { return number(activity.findViewById(id)); }
    private static int number(EditText field) { return Integer.parseInt(field.getText().toString().trim()); }
    private void toast(String message) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show(); }

    void refresh(boolean ready) {
        boolean editing = options.getVisibility() == View.VISIBLE;
        if (editing && (generation != session.generation() || !ready || !plot.isShown())) {
            closeOptions();
            editing = false;
        }
        if (!plot.isShown()) return;
        plot.refresh(ready, interval);
        settings.setEnabled(ready);
        if (!editing) return;
        boolean active, valid;
        String problem;
        int x, y;
        synchronized (session) {
            active = axes.calibrating;
            valid = ready && axes.hasPoint;
            problem = axes.calibrationProblem();
            x = axes.rawX;
            y = axes.rawY;
        }
        reading.setText(valid ? "X  " + x + "    Y  " + y : "等待匹配的坐标数据");
        if (problem != null) hint.setText(problem);
        else hint.setText(active ? R.string.xy_rotate_hint : R.string.xy_center_hint);
        calibrate.setText(active ? R.string.xy_finish : R.string.xy_calibrate);
        manual.setText(active ? R.string.xy_cancel : R.string.xy_manual);
        format.setEnabled(!active);
        firstX.setEnabled(!active);
        firstY.setEnabled(!active);
        flipX.setEnabled(!active);
        flipY.setEnabled(!active);
        apply.setEnabled(!active && ready);
        calibrate.setEnabled(ready && session.isRecording() && (!active || valid));
    }
}
