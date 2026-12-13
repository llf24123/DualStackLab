package com.dualstack.lab;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Lays out the browser panes and controls, including the floating frost header and dock. */
@android.annotation.SuppressLint("ViewConstructor") // Created with its pane and toolbar, never inflated from XML.
final class BrowserChrome extends FrameLayout {
    private final Activity host;
    private final DualPaneLayout panes;
    private final LinearLayout normal, path, permission, actions;
    private final FrameLayout header;
    private final TextView title, subtitle, status;
    private final FrostBackdrop topSample;
    private final View divider, leftEdge, rightEdge;
    private final int normalHeight;
    private final IntConsumer listTopInset;
    private View statusGuard;
    private InlineFilterBar filter;
    private OperationProgressView progress;
    private FileBasketBar basket;
    private boolean frost, showPaneEdge, leftActive = true, watching;
    private int gap;
    private Consumer<Boolean> blurListener;

    BrowserChrome(Activity a, DualPaneLayout panes, FrameLayout header, LinearLayout normal, LinearLayout path,
                  TextView title, TextView subtitle, LinearLayout permission, TextView status, LinearLayout actions,
                  int normalHeight, IntConsumer listTopInset) {
        super(a);
        host = a;
        this.panes = panes;
        this.header = header;
        this.normal = normal;
        this.path = path;
        this.title = title;
        this.subtitle = subtitle;
        this.permission = permission;
        this.status = status;
        this.actions = actions;
        this.normalHeight = normalHeight;
        this.listTopInset = listTopInset;
        setClipChildren(false);
        setClipToPadding(false);
        header.setClipChildren(false);
        header.setClipToPadding(false);
        normal.setClipChildren(false);
        normal.setClipToPadding(false);
        topSample = new FrostBackdrop(a, panes);
        divider = Ui.line(a);
        leftEdge = new View(a);
        rightEdge = new View(a);
        for (View v : new View[]{panes, topSample, leftEdge, rightEdge, header, permission, status, divider, actions})
            addView(v, new LayoutParams(-1, -2));
        setOnApplyWindowInsetsListener((v, i) -> {
            int next = FileManagerSettings.gestureGap(a, i);
            if (next != gap) {
                gap = next;
                if (!frost) actions.setPadding(0, 0, 0, gap);
                requestLayout();
            }
            return i;
        });
    }

    private int dp(int n) { return Ui.dp(getContext(), n); }
    private int headerSize() { return frost ? Math.max(dp(64), normalHeight + dp(6)) : normalHeight; }
    private int dockSize() { return frost ? Math.max(dp(54), Math.round(dp(35) + Ui.dp(getContext(), 17) * getResources().getConfiguration().fontScale)) : dp(50) + gap; }
    private int bottomMargin() { return frost ? Math.max(dp(8), gap) : 0; }
    void progress(OperationProgressView value) { progress = value; addView(value, new LayoutParams(-1, -2)); requestLayout(); }
    void basket(FileBasketBar value) { basket = value; addView(value, new LayoutParams(-1, -2)); }
    private void measure(View v, int w, int h) { v.measure(MeasureSpec.makeMeasureSpec(Math.max(0, w), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(Math.max(0, h), MeasureSpec.EXACTLY)); }

    @Override protected void onMeasure(int ws, int hs) {
        int w = MeasureSpec.getSize(ws), h = MeasureSpec.getSize(hs);
        setMeasuredDimension(w, h);
        int head = headerSize(), dock = dockSize(), b = bottomMargin();
        int perm = permission.getVisibility() == GONE ? 0 : dp(48);
        int msg = status.getVisibility() == GONE ? 0 : dp(48);
        int basketHeight = basket != null && basket.getVisibility() != GONE ? dp(48) : 0;
        if (basket != null) measure(basket, w, basketHeight);
        int operation = 0;
        if (progress != null && progress.getVisibility() != GONE) {
            progress.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h / 3, MeasureSpec.AT_MOST));
            operation = progress.getMeasuredHeight();
        }
        int edgeH = showPaneEdge && !frost && perm == 0 ? dp(2) : 0;
        int top = frost && perm == 0 ? 0 : head + perm + edgeH;
        // Reserve the floating dock's space in the viewport so every row stays above it.
        int bottom = dock + b + msg + operation + basketHeight + (frost ? dp(6) : dp(1));
        int gutter = frost ? Math.max(0, Math.min(dp(16), (w - 5 * dp(48) - dp(6)) / 2)) : 0;
        int listTop = top == 0 && frost ? head : 0;
        listTopInset.accept(listTop);
        panes.setShadowTopInset(listTop);
        measure(panes, w, h - top - bottom);
        measure(header, w, head);
        measure(permission, w, perm);
        measure(status, w, msg);
        measure(actions, w - 2 * gutter, dock);
        measure(divider, w, dp(1));
        measure(topSample, w, head);
        measure(leftEdge, w / 2, dp(2));
        measure(rightEdge, w - w / 2, dp(2));
    }

    private void place(View v, int x, int y) { v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight()); }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = r - l, h = b - t, head = header.getMeasuredHeight();
        int dockY = h - actions.getMeasuredHeight() - bottomMargin();
        int perm = permission.getMeasuredHeight(), msg = status.getMeasuredHeight();
        int operation = progress == null || progress.getVisibility() == GONE ? 0 : progress.getMeasuredHeight();
        int edgeH = showPaneEdge && !frost && perm == 0 ? dp(2) : 0;
        place(panes, 0, frost && perm == 0 ? 0 : head + perm + edgeH);
        place(header, 0, 0);
        place(topSample, 0, 0);
        place(permission, 0, head);
        int edgeY = frost ? head - dp(2) : head;
        place(leftEdge, 0, edgeY);
        place(rightEdge, w / 2, edgeY);
        if (operation > 0) place(progress, 0, dockY - operation - (frost ? 0 : dp(1)));
        int aboveProgress = dockY - operation - (frost ? 0 : dp(1));
        int basketHeight = basket != null && basket.getVisibility() != GONE ? basket.getMeasuredHeight() : 0;
        if (basketHeight > 0) place(basket, 0, aboveProgress - basketHeight);
        place(status, 0, aboveProgress - basketHeight - msg);
        place(divider, 0, dockY - dp(1));
        place(actions, (w - actions.getMeasuredWidth()) / 2, dockY);
        if (changed) refreshGlass();
    }

    void apply(View guard) {
        if (guard != null) statusGuard = guard;
        frost = Ui.material == ThemeMaterial.FROST;
        showPaneEdge = Ui.material != ThemeMaterial.CLASSIC;
        boolean topImage=Ui.personal.top(), dockImage=Ui.personal.dock();
        int ink = frost || topImage ? Ui.TEXT : Color.WHITE;
        if (topImage) header.setBackground(PersonalWallpaper.bar(header,0));
        else if (frost) header.setBackgroundColor(Color.TRANSPARENT);
        else ThemeMaterial.paint(header, ThemeMaterial.Surface.HEADER);
        lift(header, frost ? 0 : (Ui.material == ThemeMaterial.CLASSIC ? 0 : 3));
        Ui.chromeText(title,ink);
        Ui.chromeText(subtitle, frost || topImage ? Ui.MUTED : Ui.material == ThemeMaterial.CLASSIC ? 0xffc0d0cd : 0xffe4eef2);
        if (statusGuard != null) {
            if(topImage) statusGuard.setBackgroundColor(Color.TRANSPARENT);
            else if (frost) statusGuard.setBackgroundColor(Ui.SURFACE);
            else ThemeMaterial.paint(statusGuard, ThemeMaterial.Surface.HEADER);
        }
        host.getWindow().setStatusBarColor(topImage ? Color.TRANSPARENT : frost ? Ui.SURFACE : Ui.INK);
        int flags = host.getWindow().getDecorView().getSystemUiVisibility();
        host.getWindow().getDecorView().setSystemUiVisibility((frost || topImage) && !Ui.dark ? flags | SYSTEM_UI_FLAG_LIGHT_STATUS_BAR : flags & ~SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        normal.setPadding(frost ? dp(12) : 0, 0, frost ? dp(12) : 0, 0);
        for (int i = 0; i < normal.getChildCount(); i++) {
            View v = normal.getChildAt(i);
            boolean label = v == path;
            LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) v.getLayoutParams();
            p.gravity = Gravity.CENTER_VERTICAL;
            p.height = frost ? (label ? headerSize() - dp(12) : dp(48)) : (label ? -2 : dp(i == 0 ? 58 : 54));
            p.setMarginStart(frost && label ? dp(8) : 0);
            p.setMarginEnd(frost && label ? dp(8) : 0);
            v.setLayoutParams(p);
            if (label) {
                path.setGravity(Gravity.CENTER_VERTICAL);
                path.setPadding(frost ? dp(14) : 0, 0, frost ? dp(12) : 0, 0);
            } else {
                ((ImageView) v).setImageTintList(ColorStateList.valueOf(ink));
            }
            if (frost) {
                if(topImage)v.setBackground(Ui.background(0x55ffffff,dp(30)));
                else v.setBackground(label ? FrostLensDrawable.header(host, Ui.dark) : FrostLensDrawable.button(host, Ui.dark));
                v.setForeground(feedback(host, false));
            } else {
                v.setBackground(label ? null : Ui.ripple(Color.TRANSPARENT));
                v.setForeground(null);
            }
            lift(v, frost ? (label ? 4 : 3) : 0);
        }
        int side = frost ? dp(3) : 0;
        actions.setPadding(side, 0, side, frost ? 0 : gap);
        actions.setClipToOutline(frost);
        if(dockImage) actions.setBackground(PersonalWallpaper.bar(actions,frost?32:0));
        else if (frost) actions.setBackground(FrostLensDrawable.dock(host, Ui.dark));
        else ThemeMaterial.paint(actions, ThemeMaterial.Surface.FOOTER);
        lift(actions, frost ? 7 : (Ui.material == ThemeMaterial.CLASSIC ? 0 : 4));
        for (int i = 0; i < actions.getChildCount(); i++) command(actions.getChildAt(i));
        topSample.setVisibility(frost && !topImage ? VISIBLE : GONE);
        if (!frost) topSample.setBlurAllowed(false);
        divider.setVisibility(frost ? GONE : VISIBLE);
        leftEdge.setVisibility(showPaneEdge ? VISIBLE : GONE);
        rightEdge.setVisibility(showPaneEdge ? VISIBLE : GONE);
        leftEdge.setBackgroundColor(leftActive ? Ui.ACCENT : Ui.LINE);
        rightEdge.setBackgroundColor(leftActive ? Ui.LINE : Ui.ACCENT);
        filter(filter);
        observeCapability();
        requestLayout();
        refreshGlass();
    }

    private void lift(View v, int height) {
        v.setElevation(dp(height));
        if (Build.VERSION.SDK_INT >= 28) {
            v.setOutlineAmbientShadowColor(Ui.dark ? 0xff000000 : 0xff4c5e6c);
            v.setOutlineSpotShadowColor(Ui.dark ? 0xff000000 : 0xff3f5261);
        }
    }

    void active(boolean left) {
        if (leftActive == left) return;
        leftActive = left;
        panes.setShadowedPane(!left);
        if (showPaneEdge) {
            Ui.fadePaneIndicator(leftEdge, left ? Ui.ACCENT : Ui.LINE);
            Ui.fadePaneIndicator(rightEdge, left ? Ui.LINE : Ui.ACCENT);
        }
    }

    void filter(InlineFilterBar next) {
        filter = next;
        if (next != null) {
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) next.getLayoutParams();
            int x = frost ? dp(12) : 0, y = frost ? dp(6) : 0;
            p.setMargins(x, y, x, y);
            next.setLayoutParams(p);
            next.applyChrome(frost);
            next.setBackground(frost ? (Ui.personal.top() ? Ui.background(0x55ffffff,dp(30)) : FrostLensDrawable.header(host, Ui.dark)) : null);
            lift(next, frost ? 4 : 0);
        }
        if (next == null) topSample.track(normal.getChildAt(0), path, normal.getChildAt(2));
        else topSample.track(next);
        refreshGlass();
    }

    static void command(View v) {
        commandFeedback(v, v.isSelected());
        if (v instanceof LinearLayout row && row.getChildCount() == 2) {
            ((ImageView) row.getChildAt(0)).setImageTintList(ColorStateList.valueOf(Ui.material != ThemeMaterial.CLASSIC ? Ui.ACCENT : Ui.TEXT));
            Ui.chromeText((TextView) row.getChildAt(1), Ui.TEXT);
        }
    }

    static void commandFeedback(View v, boolean on) {
        v.setBackground(Ui.material != ThemeMaterial.CLASSIC
                ? feedback(v.getContext(), on)
                : Ui.ripple(on ? Ui.TINT : Color.TRANSPARENT));
    }

    private static RippleDrawable feedback(Context c, boolean on) {
        int rad = Ui.dp(c, Ui.material == ThemeMaterial.FROST ? 32 : 14);
        Drawable fill = on ? Ui.background(Ui.TINT, rad) : null;
        return new RippleDrawable(ColorStateList.valueOf(Ui.rippleColor()), fill, Ui.background(Color.WHITE, rad));
    }

    void paneScrollState(boolean left, int state) {
        if (left) leftScrollState = state; else rightScrollState = state;
        updateBackdropMotion();
    }

    void panePullMotion(boolean left, boolean moving) {
        if (left) leftPulling = moving; else rightPulling = moving;
        updateBackdropMotion();
    }

    private void updateBackdropMotion() {
        boolean moving = leftPulling || rightPulling || leftScrollState != 0 || rightScrollState != 0;
        topSample.scrollState(moving);
    }

    private int leftScrollState, rightScrollState;
    private boolean leftPulling, rightPulling;

    void refreshGlass() { if (frost) topSample.refresh(); }

    private void observeCapability() {
        if (!isAttachedToWindow() || Build.VERSION.SDK_INT < 31) {
            if (frost) topSample.setBlurAllowed(false);
            return;
        }
        if (frost && !watching) {
            watching = true;
            blurListener = on -> {
                if (watching && frost) topSample.setBlurAllowed(on && !Ui.personal.top());
            };
            Capability.listen(host, blurListener);
        } else if (frost && watching) {
            blurListener.accept(host.getSystemService(WindowManager.class).isCrossWindowBlurEnabled());
        } else if (!frost && watching) {
            stopWatching();
        }
    }

    @androidx.annotation.RequiresApi(31)
    private static class Capability {
        static void listen(Activity a, Consumer<Boolean> listener) {
            WindowManager wm = a.getWindowManager();
            listener.accept(wm.isCrossWindowBlurEnabled());
            wm.addCrossWindowBlurEnabledListener(a.getMainExecutor(), listener);
        }
        static void remove(Activity a, Consumer<Boolean> listener) {
            a.getWindowManager().removeCrossWindowBlurEnabledListener(listener);
        }
    }

    private void stopWatching() {
        if (watching && Build.VERSION.SDK_INT >= 31) {
            watching = false;
            Capability.remove(host, blurListener);
            blurListener = null;
        }
    }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); observeCapability(); }
    @Override protected void onDetachedFromWindow() { stopWatching(); super.onDetachedFromWindow(); }
}
