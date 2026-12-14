package com.gamepad.rate;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import java.util.Locale;

/** One reference circle, its origin and the most recent complete coordinate pair. */
public final class PacketPositionView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private PacketRateSession session;
    private boolean ready, overlay;

    public PacketPositionView(Context context, AttributeSet attrs) { super(context, attrs); }

    void bind(PacketRateSession session, boolean overlay) {
        this.session = session;
        this.overlay = overlay;
    }

    void refresh(boolean ready, android.widget.TextView interval) {
        this.ready = ready;
        long delta;
        synchronized (session) { delta = ready ? session.axes.intervalNs : -1; }
        String ms = delta < 0 ? "—" : String.format(Locale.US, "%.3f", delta / 1_000_000.0);
        interval.setText(getResources().getString(R.string.xy_interval, ms));
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float density = getResources().getDisplayMetrics().density;
        float cx = getWidth() * 0.5f;
        float cy = getHeight() * 0.5f;
        float radius = Math.min(cx, cy) - 9 * density;
        if (radius <= 0) return;
        paint.setColor(overlay ? 0xCCFFFFFF : Appearance.color(getContext(), R.attr.lineColor));
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.5f * density);
        canvas.drawCircle(cx, cy, radius, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(overlay ? 0xCCFFFFFF : Appearance.color(getContext(), R.attr.secondaryText));
        canvas.drawCircle(cx, cy, 2 * density, paint);
        if (!ready || session == null) return;
        float x, y;
        boolean valid, active;
        synchronized (session) {
            valid = session.axes.hasPoint;
            x = session.axes.x;
            y = session.axes.y;
            active = session.isRecording();
        }
        if (valid) {
            paint.setColor(overlay ? 0xFF65FFDA : Appearance.color(getContext(), R.attr.accentColor));
            canvas.drawCircle(cx + x * radius, cy + y * radius, 5 * density, paint);
        }
        if (active && valid && isShown()) postInvalidateOnAnimation();
    }
}
