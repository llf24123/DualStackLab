package com.dualstack.lab;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** A transient, nonmodal progress strip. Its worker state contains no Activity reference. */
@android.annotation.SuppressLint("ViewConstructor")
final class OperationProgressView extends LinearLayout {
    private final TextView phase, bytes, speed, eta, stop;
    private final ProgressBar bar;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Tasks.Progress progress;
    private Runnable cancelAction;
    private boolean showing, ticking;
    private final Runnable tick = this::update;
    OperationProgressView(Context context) {
        super(context); setOrientation(VERTICAL); setVisibility(GONE);
        setContentDescription("文件操作进度"); ThemeMaterial.paint(this, ThemeMaterial.Surface.BODY);
        int pad = Ui.dp(context, 12); setPadding(pad, Ui.dp(context, 3), Ui.dp(context, 4), Ui.dp(context, 5));
        LinearLayout row = Ui.row(context); row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout detail = Ui.column(context);
        phase = metric(context, Ui.TEXT);
        eta = metric(context, Ui.MUTED);
        bytes = metric(context, Ui.MUTED);
        speed = metric(context, Ui.MUTED);
        speed.setGravity(Gravity.END);
        detail.addView(phase);
        LinearLayout amounts = Ui.row(context);
        amounts.addView(bytes, new LayoutParams(0, -2, 3));
        amounts.addView(speed, new LayoutParams(0, -2, 2));
        detail.addView(amounts);
        detail.addView(eta);
        row.addView(detail, new LayoutParams(0, -2, 1));
        stop = Ui.text(context, "停止", 13, Ui.ACCENT); stop.setGravity(Gravity.CENTER);
        stop.setContentDescription("停止文件操作"); stop.setBackground(Ui.ripple(android.graphics.Color.TRANSPARENT));
        stop.setOnClickListener(view -> {
            if (progress != null && progress.cancelled.compareAndSet(false, true)) {
                if (cancelAction != null) cancelAction.run();
                update();
            }
        });
        row.addView(stop, new LayoutParams(Ui.dp(context, 56), Ui.dp(context, 48))); addView(row);
        bar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100); addView(bar, new LayoutParams(-1, Ui.dp(context, 4)));
    }
    private static TextView metric(Context context, int color) {
        TextView label = Ui.single(context, "", 12, color);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setFontFeatureSettings("tnum");
        return label;
    }
    private static void setText(TextView view, String text) {
        if (!android.text.TextUtils.equals(view.getText(), text)) view.setText(text);
    }
    void bind(Tasks.Progress value) { bind(value, null); }
    void bind(Tasks.Progress value, Runnable onCancel) {
        if (progress == value) return;
        clear(); progress = value; cancelAction = onCancel;
        if (isAttachedToWindow()) schedule(650);
    }
    void clear() {
        handler.removeCallbacks(tick); ticking = false; progress = null; cancelAction = null; showing = false;
        animate().cancel(); setAlpha(1f); setVisibility(GONE);
    }
    private void schedule(long delay) {
        if (ticking || progress == null) return;
        ticking = true; handler.postDelayed(tick, delay);
    }
    private void update() {
        ticking = false;
        if (progress == null || !isAttachedToWindow()) return;
        Tasks.Progress.Snapshot snapshot = progress.snapshot();
        if (snapshot.finished()) { clear(); return; }
        boolean motion = Ui.motionEnabled();
        if (!showing) {
            showing = true;
            setAlpha(motion ? 0f : 1f);
            setVisibility(VISIBLE);
            if (motion) animate().alpha(1f).setInterpolator(Ui.EASING).setDuration(140).start();
        }
        Detail metrics = detail(snapshot);
        setText(phase, metrics.phase); setText(bytes, metrics.bytes); setText(speed, metrics.speed); setText(eta, metrics.eta);
        setText(stop, snapshot.cancelled() ? "停止中" : "停止");
        if (stop.isEnabled() == snapshot.cancelled()) stop.setEnabled(!snapshot.cancelled());
        boolean indeterminate = motion && (snapshot.percent() < 0 || snapshot.cancelled());
        if (bar.isIndeterminate() != indeterminate) bar.setIndeterminate(indeterminate);
        int percent = Math.max(0, snapshot.percent());
        if (!indeterminate && bar.getProgress() != percent) bar.setProgress(percent, motion);
        schedule(250);
    }
    private record Detail(String phase, String bytes, String speed, String eta) { }
    static String format(Tasks.Progress.Snapshot value) {
        Detail info = detail(value);
        return info.phase + "\n" + info.bytes + " " + info.speed + "\n" + info.eta;
    }
    private static Detail detail(Tasks.Progress.Snapshot value) {
        if (value.cancelled()) return new Detail("正在停止 · 等待当前安全边界完成", "", "", "");
        String first = value.phase() + (value.percent() >= 0 ? " · " + value.percent() + "%" : " · 估算中");
        String bytes = FileStore.size(value.bytes()) + (value.total() >= 0 ? " / " + FileStore.size(value.total()) : " 已处理");
        String speed = value.bytesPerSecond() > 0 ? FileStore.size((long)value.bytesPerSecond()) + "/s" : "速度估算中";
        String eta = value.remainingSeconds() >= 0 ? "预计剩余 " + duration(value.remainingSeconds()) : "预计时间估算中";
        return new Detail(first, bytes, speed, eta);
    }
    private static String duration(long seconds) {
        if (seconds < 60) return seconds + " 秒";
        if (seconds < 3600) return seconds / 60 + " 分 " + seconds % 60 + " 秒";
        return seconds / 3600 + " 小时 " + seconds / 60 % 60 + " 分";
    }
    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); schedule(showing ? 0 : 650); }
    @Override protected void onDetachedFromWindow() { handler.removeCallbacks(tick); ticking = false; super.onDetachedFromWindow(); }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (handler == null) return;
        if (visibility == VISIBLE) schedule(showing ? 0 : 650);
        else { handler.removeCallbacks(tick); ticking = false; }
    }
}
