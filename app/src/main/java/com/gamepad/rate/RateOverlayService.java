package com.gamepad.rate;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Touches outside the compact translucent window belong to other apps. */
public final class RateOverlayService extends Service {
    private static final String STOP = "com.gamepad.rate.STOP_OVERLAY", CHANNEL = "rate_overlay";
    private static final int NOTIFICATION = 120;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private PacketRuntime runtime;
    private WindowManager manager;
    private LinearLayout window, controls;
    private ScrollView details;
    private PacketPositionView position;
    private TextView interval, summary;
    private DragTextView text;
    private Button start, pause, export;
    private WindowManager.LayoutParams params;
    private boolean receiverRegistered;
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (runtime != null && runtime.usbMode) stopSelf();
        }
    };
    private final Runnable update = new Runnable() {
        @Override public void run() {
            if (runtime == null || !Settings.canDrawOverlays(RateOverlayService.this)) { stopSelf(); return; }
            PacketRateSession.ViewData data = runtime.data();
            boolean expanded = details.getVisibility() == View.VISIBLE;
            BleGattClient.State ble = runtime.usbMode ? null : runtime.bleClient.state();
            boolean reconnecting = ble != null && ble.reconnecting;
            String state = reconnecting ? "等待原手柄重连" : data.recording ? "记录中" : runtime.session.isPaused() ? "已暂停" : "已停止";
            boolean hasChannel = ble == null ? runtime.ready() : ble.ready && !reconnecting;
            String packetHz = hasChannel && data.hz >= 0 ? Integer.toString(data.hz) : "—";
            String reportHz = hasChannel && data.reportHz >= 0 ? Integer.toString(data.reportHz) : "—";
            String label = getString(R.string.overlay_compact_value, data.reportFormat.enabled() ? reportHz : packetHz);
            if (expanded) {
                position.refresh(hasChannel, interval);
                String detail = getString(R.string.overlay_value, runtime.usbMode ? "USB" : "BLE", state, data.count);
                if (data.reportFormat.enabled()) detail += getString(R.string.overlay_reports, packetHz,
                        data.reports, data.mergedPackets, data.splitReports, data.pendingReportBytes);
                summary.setText(detail);
            }
            text.setText(label);
            text.setContentDescription(text.getText() + "，" + state + (expanded ? "，点击收起" : "，点击展开"));
            if (params.width != desiredWidth()) positionChanged();
            start.setText(runtime.session.isPaused() ? "继续" : "开始");
            enabled(start, runtime.ready() && !data.recording && !reconnecting);
            pause.setText(reconnecting ? "取消重连" : "暂停");
            enabled(pause, data.recording || reconnecting); enabled(export, data.count > 0);
            ui.postDelayed(this, 200);
        }
    };
    static void toggle(ThemedActivity activity, PacketRuntime runtime) {
        if (runtime.overlay) { activity.stopService(new Intent(activity, RateOverlayService.class)); return; }
        activity.withOverlayPermission(() -> open(activity, runtime, false));
    }
    static void open(Activity activity, PacketRuntime runtime, boolean start) {
        if (!runtime.ready() || !Settings.canDrawOverlays(activity)) {
            Toast.makeText(activity, "设备或悬浮窗权限未就绪", Toast.LENGTH_SHORT).show(); return;
        }
        // A visible Activity starts the foreground service after channel readiness is published.
        runtime.overlay = true; runtime.focus(true);
        try { activity.startForegroundService(new Intent(activity, RateOverlayService.class)
                .putExtra("usb", runtime.usbMode).putExtra("start", start)); }
        catch (RuntimeException error) {
            runtime.endOverlay(); Toast.makeText(activity, "无法开启悬浮窗：" + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
    @Override public void onCreate() {
        super.onCreate(); manager = (WindowManager) getSystemService(WINDOW_SERVICE);
        NotificationManager notifications = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "手柄悬浮测试", NotificationManager.IMPORTANCE_LOW));
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenOff, filter);
        receiverRegistered = true;
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        PacketRuntime next = PacketRuntime.get(this, intent.getBooleanExtra("usb", false));
        if (runtime != null && runtime != next) runtime.endOverlay();
        runtime = next;
        try {
            boolean waiting = !runtime.usbMode && runtime.bleClient.state().reconnecting;
            if (!Settings.canDrawOverlays(this) || (!runtime.ready() && !waiting)) throw new IllegalStateException("权限或设备连接不可用");
            Notification notification = notification();
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(NOTIFICATION, notification);
            runtime.overlay = true; runtime.focus(true);
            if (window == null) createWindow();
            details.setVisibility(View.GONE);
            position.bind(runtime.session, true);
            if (intent.getBooleanExtra("start", false) && !waiting) runtime.startOrResume();
            ui.removeCallbacks(update); ui.post(update);
        } catch (RuntimeException error) {
            Toast.makeText(this, "悬浮窗启动失败：" + error.getMessage(), Toast.LENGTH_LONG).show(); stopSelf();
        }
        return START_NOT_STICKY;
    }
    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, runtime.usbMode ? 2 : 1,
                new Intent(this, runtime.usbMode ? UsbActivity.class : BleActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 3, new Intent(this, RateOverlayService.class).setAction(STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_gamepad)
                .setContentTitle((runtime.usbMode ? "USB" : "BLE") + " 悬浮测试")
                .setContentText("点击返回测试页面").setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "关闭", stop).build()).build();
    }
    private void createWindow() {
        window = new LinearLayout(this); window.setOrientation(LinearLayout.VERTICAL); window.setPadding(dp(8), dp(6), dp(8), dp(6));
        GradientDrawable background = new GradientDrawable(); background.setColor(0xB3525862);
        background.setCornerRadius(dp(18)); background.setStroke(dp(1), 0x55FFFFFF); window.setBackground(background);
        text = new DragTextView(this); text.setTextColor(Color.WHITE); text.setTextSize(18);
        text.setShadowLayer(dp(2), 0, dp(1), Color.BLACK); text.setPadding(dp(8), dp(4), dp(8), dp(4));
        text.setMinHeight(dp(36)); text.setGravity(Gravity.CENTER_VERTICAL);
        text.setSingleLine(true); text.setText(getString(R.string.overlay_compact_value, "—"));
        window.addView(text, new LinearLayout.LayoutParams(-1, -2));
        details = new ScrollView(this);
        details.setVisibility(View.GONE);
        window.addView(details, new LinearLayout.LayoutParams(-1, -2));
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        details.addView(controls, new ScrollView.LayoutParams(-1, -2));
        position = new PacketPositionView(this, null);
        position.setContentDescription(getString(R.string.xy_plot));
        controls.addView(position, new LinearLayout.LayoutParams(-1, dp(124)));
        interval = new TextView(this);
        interval.setTextColor(Color.WHITE);
        interval.setTextSize(14);
        interval.setGravity(Gravity.CENTER);
        interval.setPadding(0, 0, 0, dp(4));
        interval.setShadowLayer(dp(2), 0, dp(1), Color.BLACK);
        controls.addView(interval, new LinearLayout.LayoutParams(-1, -2));
        summary = new TextView(this);
        summary.setTextColor(Color.WHITE);
        summary.setTextSize(14);
        summary.setShadowLayer(dp(2), 0, dp(1), Color.BLACK);
        summary.setPadding(dp(8), dp(2), dp(8), dp(4));
        controls.addView(summary, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout first = row(), second = row();
        start = button(first, "开始", () -> runtime.startOrResume()); pause = button(first, "暂停", () -> runtime.pauseRecording());
        export = button(second, "导出", () -> {
            try { ExportStore.packet(this, runtime); }
            catch (RuntimeException error) { Toast.makeText(this, "请在“我的”中设置导出目录", Toast.LENGTH_LONG).show(); }
        });
        button(second, "关闭", this::stopSelf).setContentDescription("关闭悬浮窗并停止记录");
        params = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = getSharedPreferences("overlay", MODE_PRIVATE).getInt("x", dp(12));
        params.y = getSharedPreferences("overlay", MODE_PRIVATE).getInt("y", dp(100));
        clampPosition();
        text.setOnClickListener(view -> {
            boolean expand = details.getVisibility() != View.VISIBLE;
            details.setVisibility(expand ? View.VISIBLE : View.GONE);
            if (expand) details.scrollTo(0, 0);
            ui.removeCallbacks(update); update.run(); window.post(this::positionChanged);
        });
        // Children get first refusal, so buttons keep their normal clicks and ripple feedback.
        window.setMotionEventSplittingEnabled(false);
        controls.setMotionEventSplittingEnabled(false);
        View.OnTouchListener gesture = new View.OnTouchListener() {
            private float downX, downY;
            private int x, y;
            private boolean tracking, dragged, scrollable;
            private final int slop = ViewConfiguration.get(RateOverlayService.this).getScaledTouchSlop();
            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX(); downY = event.getRawY();
                        x = params.x; y = params.y;
                        tracking = true; dragged = false;
                        // Leave vertical swipes to ScrollView only when its content overflows.
                        scrollable = view == controls && (details.canScrollVertically(-1) || details.canScrollVertically(1));
                        if (view == controls && !scrollable) details.requestDisallowInterceptTouchEvent(true);
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                    case MotionEvent.ACTION_POINTER_DOWN:
                        tracking = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                    case MotionEvent.ACTION_UP:
                        if (!tracking) return true;
                        float dx = event.getRawX() - downX, dy = event.getRawY() - downY;
                        if (!dragged && Math.hypot(dx, dy) > slop) {
                            // A diagonal swipe can exceed radial slop before ScrollView crosses its Y threshold.
                            if (scrollable && Math.abs(dy) >= Math.abs(dx)) {
                                tracking = false;
                                return true;
                            }
                            dragged = true;
                            if (scrollable) details.requestDisallowInterceptTouchEvent(true);
                        }
                        if (dragged) {
                            params.x = x + Math.round(dx); params.y = y + Math.round(dy);
                            positionChanged();
                        }
                        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                            tracking = false;
                            if (dragged) getSharedPreferences("overlay", MODE_PRIVATE).edit()
                                    .putInt("x", params.x).putInt("y", params.y).apply();
                            else text.performClick();
                        }
                        return true;
                    default: return true;
                }
            }
        };
        text.setOnTouchListener(gesture);
        controls.setOnTouchListener(gesture);
        window.setOnTouchListener(gesture);
        manager.addView(window, params);
        window.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) positionChanged();
        });
    }
    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this); controls.addView(row, new LinearLayout.LayoutParams(-1, -2)); return row;
    }
    private Button button(LinearLayout row, String label, Runnable action) {
        Button button = new Button(this); button.setText(label); button.setTextColor(Color.WHITE); button.setTextSize(14);
        button.setAllCaps(false); button.setMinWidth(0); button.setMinimumWidth(0); button.setPadding(0, 0, 0, 0);
        GradientDrawable background = new GradientDrawable(); background.setColor(0x6640454F); background.setCornerRadius(dp(12));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), background, null));
        button.setOnClickListener(view -> { action.run(); ui.removeCallbacks(update); ui.post(update); });
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(48), 1); size.setMargins(dp(3), dp(3), dp(3), dp(3));
        row.addView(button, size); return button;
    }
    private void enabled(Button button, boolean value) { button.setEnabled(value); button.setAlpha(value ? 1 : 0.45f); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private int desiredWidth() {
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        if (details.getVisibility() == View.VISIBLE) return Math.min(dp(220), screenWidth);
        int content = (int) Math.ceil(text.getPaint().measureText(text.getText().toString()));
        return Math.min(screenWidth, Math.max(dp(72), content + text.getPaddingLeft() + text.getPaddingRight()
                + window.getPaddingLeft() + window.getPaddingRight()));
    }
    private void clampPosition() {
        DisplayMetrics metrics = new DisplayMetrics(); manager.getDefaultDisplay().getMetrics(metrics);
        params.width = desiredWidth();
        int height = Math.max(window.getHeight(), dp(48));
        params.x = Math.max(0, Math.min(params.x, metrics.widthPixels - params.width));
        params.y = Math.max(0, Math.min(params.y, metrics.heightPixels - height));
    }
    private void positionChanged() {
        if (window == null) return;
        clampPosition(); try { manager.updateViewLayout(window, params); } catch (RuntimeException revoked) { stopSelf(); }
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration configuration) { super.onConfigurationChanged(configuration); positionChanged(); }
    @Override public void onTaskRemoved(Intent rootIntent) { stopSelf(); }
    @Override public void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (window != null) { try { manager.removeView(window); } catch (IllegalArgumentException ignored) { } window = null; }
        if (receiverRegistered) unregisterReceiver(screenOff);
        if (runtime != null) runtime.endOverlay();
        stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    private static final class DragTextView extends TextView {
        DragTextView(Context context) { super(context); }
        @Override public boolean performClick() { return super.performClick(); }
    }
}
