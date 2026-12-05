package com.dualstack.lab;

import android.app.Activity;
import android.app.AlertDialog;
import android.annotation.SuppressLint;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

/** Playback controls share one video surface in ordinary and immersive layouts. */
@SuppressLint("ViewConstructor") // This view is created with its player and is never inflated from XML.
final class VideoControls extends LinearLayout {
    private static final float MAX_SPEED = 3f;
    private static final float[] SPEEDS = {.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, MAX_SPEED};
    private static final long HIDE_DELAY = 3000;
    private final Activity host;
    private final VideoView video;
    private final ImageView play, fullscreen;
    private final TextView speed, elapsed, duration, boost;
    private final SeekBar seek;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hide = () -> { if (canAutoHide()) setVisibility(GONE); };
    private final Runnable tick = this::refresh;
    private final android.view.ViewTreeObserver.OnGlobalFocusChangeListener focusChanged =
            (oldFocus, newFocus) -> scheduleHide();
    private final AccessibilityManager accessibility;
    private MediaPlayer engine;
    private float selectedSpeed, appliedSpeed = 1f;
    private boolean active, immersive, dragging, touchingVideo, boosting;
    private AlertDialog speedMenu;

    @SuppressLint("ClickableViewAccessibility") // The gesture detector forwards taps to View.performClick().
    VideoControls(Activity host, FrameLayout stage, VideoView video, float initialSpeed, Runnable toggleFullscreen) {
        super(host);
        this.host = host;
        this.video = video;
        this.accessibility = host.getSystemService(AccessibilityManager.class);
        this.selectedSpeed = validSpeed(initialSpeed);
        setOrientation(VERTICAL);
        setPadding(dp(12), dp(4), dp(12), dp(4));
        setClickable(true); // The overlay consumes touches in its own padding.
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        var timeline = Ui.row(host);
        elapsed = timeView(Gravity.START);
        duration = timeView(Gravity.END);
        seek = new SeekBar(host);
        seek.setContentDescription("视频进度");
        seek.setMinimumHeight(dp(48));
        var progressInk = ColorStateList.valueOf(0xffafcef9);
        seek.setProgressTintList(progressInk);
        seek.setThumbTintList(progressInk);
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0x66ffffff));
        timeline.addView(elapsed);
        timeline.addView(seek, new LayoutParams(0, dp(48), 1));
        timeline.addView(duration);
        addView(timeline);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {
                dragging = true;
                handler.removeCallbacks(hide);
            }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (!fromUser) return;
                setTime(elapsed, value);
                if (!dragging && engine != null) video.seekTo(value);
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                if (engine != null) video.seekTo(bar.getProgress());
                showControls();
            }
        });

        var actions = Ui.row(host);
        actions.setGravity(Gravity.CENTER);
        addView(actions);
        icon(actions, R.drawable.ic_video_rewind, "快退 5 秒", () -> skip(-5000));
        play = icon(actions, R.drawable.ic_play, "播放", this::togglePlayback);
        icon(actions, R.drawable.ic_video_forward, "快进 15 秒", () -> skip(15000));
        speed = Ui.text(host, "", 14, Color.WHITE);
        speed.setGravity(Gravity.CENTER);
        speed.setTypeface(null, Typeface.BOLD);
        speed.setMinWidth(dp(52));
        speed.setMinHeight(dp(48));
        speed.setPadding(dp(5), 0, dp(5), 0);
        speed.setBackground(Ui.ripple(Color.TRANSPARENT));
        speed.setFocusable(true);
        speed.setOnClickListener(v -> chooseSpeed());
        actions.addView(speed, new LayoutParams(-2, -2));
        fullscreen = icon(actions, R.drawable.ic_fullscreen, "全屏播放", toggleFullscreen);
        updateSpeedLabel();

        boost = Ui.text(host, speedLabel(MAX_SPEED) + " 倍速播放", 13, Color.WHITE);
        boost.setTypeface(null, Typeface.BOLD);
        boost.setBackground(Ui.background(0xe6252930, dp(18)));
        boost.setPadding(dp(14), dp(8), dp(14), dp(8));
        boost.setVisibility(GONE);
        var bubble = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        bubble.topMargin = dp(16);
        stage.addView(boost, bubble);

        video.setOnClickListener(v -> {
            if (!immersive) togglePlayback();
            else if (getVisibility() == VISIBLE && video.isPlaying()) hideControls();
            else showControls();
        });
        var gestures = new GestureDetector(host, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent event) { return touchingVideo && video.performClick(); }
            @Override public void onLongPress(MotionEvent event) { beginBoost(); }
        });
        video.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) touchingVideo = true;
            gestures.onTouchEvent(event);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_POINTER_DOWN) {
                touchingVideo = false;
                endBoost();
            }
            return true;
        });
        refresh();
    }

    private int dp(int value) { return Ui.dp(host, value); }

    private ImageView icon(LinearLayout row, int glyph, String label, Runnable action) {
        ImageView icon = Ui.icon(host, glyph, label, Color.WHITE, action);
        row.addView(icon, new LayoutParams(dp(48), dp(48)));
        return icon;
    }

    private TextView timeView(int alignment) {
        TextView text = Ui.text(host, "00:00", 12, 0xffe1e6ef);
        text.setGravity(Gravity.CENTER_VERTICAL | alignment);
        text.setFontFeatureSettings("tnum");
        text.setMinWidth(dp(42));
        return text;
    }

    private static String time(int milliseconds) { return DateUtils.formatElapsedTime(Math.max(0, milliseconds) / 1000L); }
    private static void setTime(TextView view, int milliseconds) {
        String label = time(milliseconds);
        if (!TextUtils.equals(view.getText(), label)) view.setText(label);
    }
    private static String speedLabel(float value) { return (value == (int) value ? Integer.toString((int) value) : Float.toString(value)) + "×"; }
    private static float validSpeed(float value) {
        for (float option : SPEEDS) if (option == value) return value;
        return 1f;
    }

    float selectedSpeed() { return selectedSpeed; }
    void selectSpeed(float rate) {
        rate = validSpeed(rate);
        if (!video.isPlaying() || applySpeed(rate)) {
            selectedSpeed = rate;
            updateSpeedLabel();
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnGlobalFocusChangeListener(focusChanged);
    }
    @Override protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnGlobalFocusChangeListener(focusChanged);
        handler.removeCallbacks(hide);
        super.onDetachedFromWindow();
    }

    void setImmersive(boolean value) {
        immersive = value;
        fullscreen.setImageResource(value ? R.drawable.ic_fullscreen_exit : R.drawable.ic_fullscreen);
        String label = value ? "退出全屏" : "全屏播放";
        fullscreen.setContentDescription(label);
        fullscreen.setTooltipText(label);
        setBackgroundColor(value ? 0xe01b2029 : 0xff161a21);
        showControls();
    }

    void prepared(MediaPlayer media) {
        engine = media;
        appliedSpeed = 1f;
        refresh();
    }

    void playbackChanged() {
        if (video.isPlaying() && !boosting && !applySpeed(selectedSpeed)) {
            selectedSpeed = appliedSpeed;
            updateSpeedLabel();
        }
        showControls();
    }

    void setActive(boolean value) {
        active = value;
        if (value) { refresh(); scheduleHide(); return; }
        touchingVideo = false;
        dragging = false;
        endBoost();
        handler.removeCallbacksAndMessages(null);
        if (speedMenu != null) speedMenu.dismiss();
    }

    void failed() {
        engine = null;
        endBoost();
        setActive(false);
        refresh();
    }

    void completed() { endBoost(); showControls(); }

    private void togglePlayback() {
        if (engine == null) return;
        if (video.isPlaying()) { endBoost(); video.pause(); }
        else video.start();
        playbackChanged();
    }

    private void skip(int delta) {
        if (engine == null) return;
        int length = video.getDuration();
        if (length <= 0) return;
        int position = (int) Math.min(length, Math.max(0L, (long) video.getCurrentPosition() + delta));
        video.seekTo(position);
        showControls();
    }

    private void chooseSpeed() {
        if (engine == null || speedMenu != null) return;
        endBoost();
        handler.removeCallbacks(hide);
        String[] labels = new String[SPEEDS.length];
        int checked = 0;
        for (int i = 0; i < SPEEDS.length; i++) {
            labels[i] = speedLabel(SPEEDS[i]);
            if (selectedSpeed == SPEEDS[i]) checked = i;
        }
        speedMenu = MaterialDialogs.builder(host).setTitle("播放倍速")
                .setSingleChoiceItems(labels, checked, (dialog, choice) -> {
                    selectSpeed(SPEEDS[choice]);
                    dialog.dismiss();
                }).setNegativeButton("取消", null).create();
        speedMenu.setOnDismissListener(dialog -> { speedMenu = null; scheduleHide(); });
        speedMenu.show();
    }

    private void beginBoost() {
        if (!active || !touchingVideo || !video.isPlaying() || !applySpeed(MAX_SPEED)) return;
        boosting = true;
        boost.setVisibility(VISIBLE);
        if (immersive) hideControls();
    }

    private void endBoost() {
        if (!boosting) return;
        boosting = false;
        boost.setVisibility(GONE);
        if (video.isPlaying()) applySpeed(selectedSpeed);
    }

    private boolean applySpeed(float rate) {
        if (engine == null || !video.isPlaying()) return false;
        if (appliedSpeed == rate) return true;
        try {
            engine.setPlaybackParams(new PlaybackParams().allowDefaults().setSpeed(rate).setPitch(1f));
            appliedSpeed = rate;
            return true;
        } catch (IllegalStateException | IllegalArgumentException error) {
            Tasks.toast(host, "当前视频暂时无法切换到 " + speedLabel(rate));
            return false;
        }
    }

    private void updateSpeedLabel() {
        String label = speedLabel(selectedSpeed);
        speed.setText(label);
        speed.setContentDescription("播放倍速 " + label);
    }

    private void showControls() {
        setVisibility(VISIBLE);
        refresh();
        scheduleHide();
    }

    private void hideControls() {
        handler.removeCallbacks(hide);
        setVisibility(GONE);
    }

    private void scheduleHide() {
        handler.removeCallbacks(hide);
        if (canAutoHide()) handler.postDelayed(hide, HIDE_DELAY);
    }

    private boolean canAutoHide() {
        return active && immersive && getVisibility() == VISIBLE && video.isPlaying()
                && !dragging && speedMenu == null && !hasFocus()
                && (accessibility == null || !accessibility.isTouchExplorationEnabled());
    }

    private void refresh() {
        handler.removeCallbacks(tick);
        int length = engine == null ? 0 : Math.max(0, video.getDuration());
        boolean playing = engine != null && video.isPlaying();
        if (play.isSelected() != playing) {
            play.setSelected(playing);
            play.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            String label = playing ? "暂停" : "播放";
            play.setContentDescription(label);
            play.setTooltipText(label);
        }
        play.setEnabled(engine != null);
        speed.setEnabled(engine != null);
        seek.setEnabled(length > 0);
        setTime(duration, length);
        if (!dragging) {
            int current = length == 0 ? 0 : Math.max(0, video.getCurrentPosition());
            if (seek.getMax() != Math.max(1, length)) seek.setMax(Math.max(1, length));
            seek.setProgress(Math.min(current, length));
            setTime(elapsed, current);
        }
        if (active && playing && getVisibility() == VISIBLE) handler.postDelayed(tick, 250);
    }
}
