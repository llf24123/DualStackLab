package com.dualstack.lab;

import android.app.*;
import android.graphics.Color;
import android.graphics.Rect;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;

final class DirectorySheet {
    private final Activity activity;
    private final DirectoryPlaces places;
    private final FileStore.Node current;
    private final Consumer<DirectoryPlaces.Entry> navigate;
    private final FrameLayout overlay;
    private final View scrim;
    private final SwipeLayout body;
    private int dialogHeight;
    private ViewGroup host;
    private final List<DirectoryPlaces.Entry> visible = new ArrayList<>();
    private List<DirectoryPlaces.Entry> entries = List.of();
    private final ListView list;
    private final TextView recent, bookmarks, empty;
    private final View recentLine, bookmarkLine;
    private final BaseAdapter adapter;
    private final View more;
    private final LinearLayout searchRow, groupBar;
    private final LinearLayout footer;
    private final EditText search;
    private final TextView groupLabel;
    private final Runnable openPairs;
    private PopupWindow popup;
    private int heightPercent;
    private String selectedGroup = "";
    private boolean showingBookmarks;
    boolean fromBookmarks() { return showingBookmarks; }
    /** TRUE while sliding open, FALSE while sliding closed, null when settled or following a finger. */
    private Boolean settling;
    private float closeDragStart;

    DirectorySheet(Activity activity, DirectoryPlaces places, FileStore.Node current,
                   Consumer<DirectoryPlaces.Entry> navigate, Runnable openPairs) {
        this.activity = activity; this.places = places; this.current = current; this.navigate = navigate;
        this.openPairs = openPairs;
        heightPercent = places.height();
        overlay = new FrameLayout(activity) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                // While closing, touches reach the panes underneath instead of being swallowed by the fading scrim.
                return !Boolean.FALSE.equals(settling) && super.dispatchTouchEvent(event);
            }
        };
        overlay.setContentDescription("最近与书签面板");
        overlay.setOnApplyWindowInsetsListener((view, insets) -> { resize(); return insets; });
        overlay.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> resize());
        boolean styled=Ui.material!=ThemeMaterial.CLASSIC;
        scrim = new View(activity); scrim.setBackgroundColor(styled?(Ui.dark?0x78000000:0x420b1520):0x66000000);
        scrim.setOnClickListener(v -> close());
        overlay.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        showingBookmarks = true;
        body = new SwipeLayout(activity, false, this::close);
        body.setDragCallbacks(() -> {
            settling = null;
            body.animate().cancel();
            scrim.animate().cancel();
            closeDragStart = body.getTranslationY();
        }, distance -> position(closeDragStart + distance), (commit, speed) -> settle(!commit, speed));
        body.setOrientation(LinearLayout.VERTICAL);
        if(styled){
            int corner=Ui.dp(activity,SettingsDesign.radius(22));
            android.graphics.drawable.GradientDrawable panel=Ui.material.card(activity,SettingsDesign.card(),SettingsDesign.radius(22));
            panel.setCornerRadii(new float[]{corner,corner,corner,corner,0,0,0,0});body.setBackground(panel);
            FrameLayout grip=new FrameLayout(activity);View line=new View(activity);line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            line.setBackground(Ui.background(Ui.blend(SettingsDesign.card(),Ui.MUTED,.45f),Ui.dp(activity,2)));
            grip.addView(line,new FrameLayout.LayoutParams(Ui.dp(activity,34),Ui.dp(activity,3),Gravity.CENTER));body.addView(grip,lp(-1,14));
        }else body.setBackgroundColor(Ui.SURFACE);
        if(Ui.wallpaper())body.setBackground(PersonalWallpaper.wrap(activity,body.getBackground()));
        LinearLayout tabs = Ui.row(activity);
        recent = Ui.chromeLabel(activity, "最近", 17, Ui.MUTED); bookmarks = Ui.chromeLabel(activity, "书签", 17, Ui.MUTED);
        recentLine = new View(activity); bookmarkLine = new View(activity);
        int tabHeight = styled ? 48 : 52;
        tabs.addView(tab(recent, recentLine, false), lp(64, tabHeight));
        tabs.addView(tab(bookmarks, bookmarkLine, true), lp(64, tabHeight));
        tabs.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
        TextView pairs = Ui.chromeSingle(activity, "双窗组", 14, Ui.ACCENT);
        pairs.setGravity(Gravity.CENTER); pairs.setContentDescription("双窗书签组"); pairs.setFocusable(true);
        pairs.setBackground(SettingsDesign.ripple(activity, Color.TRANSPARENT, SettingsDesign.radius(16)));
        pairs.setOnClickListener(v -> openPairs());
        tabs.addView(pairs, lp(60, tabHeight));
        tabs.addView(Ui.icon(activity, R.drawable.ic_search, "搜索最近与书签", Ui.MUTED, () -> toggleSearch(!searching())), lp(48, tabHeight));
        more = Ui.icon(activity, R.drawable.ic_more, "最近与书签菜单", Ui.MUTED, this::menu);
        tabs.addView(more, lp(48, tabHeight));
        body.addView(tabs, lp(-1, styled ? 54 : 52));

        searchRow = Ui.row(activity);
        searchRow.setPadding(dp(12), 0, dp(6), 0);
        search = Ui.input(activity, "按名称或路径搜索");
        search.setContentDescription("搜索书签关键词");
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchRow.addView(search, new LinearLayout.LayoutParams(0, dp(48), 1));
        searchRow.addView(Ui.icon(activity, R.drawable.ic_back, "关闭书签搜索", Ui.MUTED, () -> toggleSearch(false)), lp(48, 48));
        searchRow.setVisibility(View.GONE);
        body.addView(searchRow, lp(-1, 48));

        groupBar = Ui.row(activity);
        groupBar.setPadding(dp(8), 0, dp(8), 0);
        groupLabel = Ui.chromeSingle(activity, "全部书签", 14, Ui.TEXT);
        groupLabel.setGravity(Gravity.CENTER_VERTICAL);
        groupLabel.setPadding(dp(14), 0, dp(12), 0);
        groupLabel.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron_down, 0);
        groupLabel.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(Ui.MUTED));
        groupLabel.setBackground(SettingsDesign.ripple(activity, Ui.TINT, SettingsDesign.radius(14)));
        groupLabel.setContentDescription("选择书签分组");
        groupLabel.setFocusable(true);
        groupLabel.setOnClickListener(v -> chooseGroup());
        groupBar.addView(groupLabel, new LinearLayout.LayoutParams(0, dp(48), 1));
        groupBar.addView(Ui.icon(activity, R.drawable.ic_more, "管理当前书签分组", Ui.MUTED, this::groupMenu), lp(48, 48));
        body.addView(groupBar, lp(-1, 54));
        FrameLayout frame = new FrameLayout(activity);
        list = new ListView(activity); list.setDivider(null); list.setContentDescription("最近与书签列表");
        if(styled){list.setPadding(Ui.dp(activity,6),Ui.dp(activity,3),Ui.dp(activity,6),0);list.setClipToPadding(false);
            list.setSelector(SettingsDesign.ripple(activity,Color.TRANSPARENT,SettingsDesign.radius(12)));}
        adapter = new BaseAdapter() {
            public int getCount() { return visible.size(); }
            public Object getItem(int i) { return visible.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View convert, ViewGroup parent) {
                Row row = convert == null ? new Row() : (Row) convert.getTag();
                DirectoryPlaces.Entry entry = visible.get(i);
                row.iconBinding.bind(FileIconTheme.kind(entry.path(),entry.directory()),false);
                FileIconTheme.nameWeight(row.title,entry.directory());
                row.title.setText(entry.label());
                String path = activity.getString(R.string.bookmark_path, SettingsBackup.needsGrant(activity, entry) ? activity.getString(R.string.bookmark_grant) : "",
                        entry.directory() ? "" : activity.getString(R.string.bookmark_file), entry.displayPath());
                row.path.setText(showingBookmarks && selectedGroup.isEmpty() && !entry.group().isEmpty() ? entry.group() + " · " + path : path);
                row.row.setContentDescription((entry.directory() ? "目录快捷项 " : "文件书签 ") + entry.label());
                return row.row;
            }
        };
        list.setAdapter(adapter); frame.addView(list, new FrameLayout.LayoutParams(-1, -1));
        empty = Ui.chromeLabel(activity, "", 14, Ui.MUTED); empty.setGravity(Gravity.CENTER);
        frame.addView(empty, new FrameLayout.LayoutParams(-1, -1)); list.setEmptyView(empty);
        body.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1));
        body.addView(Ui.line(activity));
        footer = Ui.row(activity); footer.setGravity(Gravity.CENTER);
        if(Ui.personal.bookmark()) footer.setBackgroundColor(Color.TRANSPARENT);
        else if(styled)ThemeMaterial.paint(footer,ThemeMaterial.Surface.FOOTER);
        else footer.setBackgroundColor(Ui.SURFACE);
        footer.addView(Ui.icon(activity, R.drawable.ic_chevron_down, "收起最近与书签", styled?Ui.ACCENT:Ui.MUTED, this::close), lp(64, 52));
        body.addView(footer, lp(-1, 52));
        body.setClipToPadding(false); body.setClipChildren(false);
        body.persistentInsets = true;
        body.setPadding(0, 0, 0, safeBottom());
        body.canSwipe = () -> !searching() && !list.canScrollVertically(-1);
        list.setOnItemClickListener((p, v, position, id) -> { DirectoryPlaces.Entry entry = visible.get(position); close(); navigate.accept(entry); });
        list.setOnItemLongClickListener((p, v, position, id) -> { entryMenu(visible.get(position)); return true; });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { filterList(true); }
            @Override public void afterTextChanged(Editable s) { }
        });
        search.setOnEditorActionListener((v, action, event) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return false;
            hideKeyboard();
            search.clearFocus();
            return true;
        });
        update();
    }
    void show() { show(true); settle(true); }
    void showForDrag() { show(true); }
    private void show(boolean startHidden) {
        if (isShowing()) return;
        host = activity.findViewById(android.R.id.content);
        overlay.addView(body, new FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM | Gravity.START));
        host.addView(overlay, new ViewGroup.LayoutParams(-1, -1));
        resize();
        body.setElevation(Ui.dp(activity, 8));
        position(startHidden ? dialogHeight : 0);
        overlay.requestApplyInsets();
    }
    private int safeBottom() {
        WindowInsets insets = activity.getWindow().getDecorView().getRootWindowInsets();
        if (insets == null) return 0;
        return android.os.Build.VERSION.SDK_INT >= 30
                ? insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).bottom
                : insets.getSystemWindowInsetBottom();
    }

    private void resize() {
        if (host == null || host.getWidth() == 0 || host.getHeight() == 0) return;
        Rect insets = safeInsets();
        float density = activity.getResources().getDisplayMetrics().density;
        int keyboard = searching() ? keyboardBottom(insets) : 0;
        footer.setVisibility(keyboard > 0 ? View.GONE : View.VISIBLE);
        int minHeight = 200 + (searching() ? 48 : 0) + (groupBar.getVisibility() == View.VISIBLE ? 48 : 0);
        Rect bounds = panelBounds(host.getWidth(), host.getHeight(), insets, density, heightPercent, keyboard, minHeight);
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) body.getLayoutParams();
        int bottom = host.getHeight() - bounds.bottom;
        int padding = keyboard > 0 ? 0 : safeBottom();
        if (params.width == bounds.width() && params.height == bounds.height()
                && params.leftMargin == bounds.left && params.rightMargin == host.getWidth() - bounds.right
                && params.bottomMargin == bottom
                && body.getPaddingBottom() == padding) return;
        float fraction = dialogHeight == 0 ? 0 : body.getTranslationY() / dialogHeight;
        body.animate().cancel(); scrim.animate().cancel();
        dialogHeight = bounds.height();
        params.width = bounds.width(); params.height = bounds.height();
        params.leftMargin = bounds.left; params.rightMargin = host.getWidth() - bounds.right; params.bottomMargin = bottom;
        body.setLayoutParams(params);
        // The drawer reaches the screen edge; its content keeps clear of the navigation bar.
        body.setPadding(0, 0, 0, padding);
        // ListView ends at the drawer's bottom padding; keep its last row above that band.
        list.setClipToPadding(false);
        body.requestLayout();
        position(dialogHeight * fraction);
        if (settling != null) settle(settling);
    }
    private int keyboardBottom(Rect insets) {
        WindowInsets raw = host.getRootWindowInsets();
        if (raw == null) return 0;
        if (android.os.Build.VERSION.SDK_INT >= 30) return raw.isVisible(WindowInsets.Type.ime()) ? insets.bottom : 0;
        return insets.bottom > dp(96) ? insets.bottom : 0;
    }
    private Rect safeInsets() {
        WindowInsets insets = host.getRootWindowInsets();
        if (insets == null) return new Rect();
        int left, top, right, bottom;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            left = bars.left; top = bars.top; right = bars.right; bottom = bars.bottom;
        } else {
            left = insets.getSystemWindowInsetLeft(); top = insets.getSystemWindowInsetTop();
            right = insets.getSystemWindowInsetRight(); bottom = insets.getSystemWindowInsetBottom();
        }
        int[] xy = new int[2]; host.getLocationInWindow(xy);
        View decor = activity.getWindow().getDecorView();
        // Insets are window-relative; content may already exclude a system bar on older Android versions.
        return new Rect(Math.max(0, left - xy[0]), Math.max(0, top - xy[1]),
                Math.max(0, xy[0] + host.getWidth() - (decor.getWidth() - right)),
                Math.max(0, xy[1] + host.getHeight() - (decor.getHeight() - bottom)));
    }
    static Rect panelBounds(int width, int height, Rect insets, float density) {
        return panelBounds(width, height, insets, density, DirectoryPlaces.DEFAULT_HEIGHT, 0, 200);
    }
    static Rect panelBounds(int width, int height, Rect insets, float density, int percent, int keyboard, int minHeight) {
        int availableWidth = Math.max(1, width - insets.left - insets.right);
        int availableHeight = Math.max(1, height - insets.top - insets.bottom);
        // Phones and tablets use the same full-width drawer; it meets the screen edge and pads its content.
        int drawerHeight = Math.min(availableHeight,
                Math.max(Math.round(minHeight * density), Math.round(availableHeight * DirectoryPlaces.clampHeight(percent) / 100f)));
        int bottom = height - keyboard;
        return new Rect(insets.left, bottom - drawerHeight, insets.left + availableWidth, bottom);
    }
    boolean isShowing() { return overlay.getParent() != null; }
    private void position(float offset) {
        body.setTranslationY(Math.max(0, Math.min(dialogHeight, offset)));
        scrim.setAlpha(1f - body.getTranslationY() / Math.max(1, dialogHeight));
    }
    void drag(float distance) { position(dialogHeight - distance); }
    void finishDrag(boolean commit, float speed) { settle(commit, speed); }
    /** Every close path slides the panel out first; dismiss() stays immediate for teardown. */
    void close() { if (isShowing() && !Boolean.FALSE.equals(settling)) settle(false); }
    void back() { if (searching()) toggleSearch(false); else close(); }
    private void settle(boolean open) { settle(open, 0f); }

    private void settle(boolean open, float speed) {
        body.animate().cancel(); scrim.animate().cancel();
        if(!Ui.motionEnabled()){
            settling=null;
            position(open?0:dialogHeight);
            if(!open)dismiss();
            return;
        }
        settling = open;
        if (!open) hideKeyboard();
        float end = open ? 0 : dialogHeight;
        float distance = Math.abs(end - body.getTranslationY());
        if (distance < 1f) {
            position(end);
            settling = null;
            if (!open) dismiss();
            return;
        }
        float fraction = distance / Math.max(1, dialogHeight);
        long duration = Math.round(Ui.MOTION_PANEL * Math.sqrt(fraction));
        if (speed > 0f) duration = Math.min(duration, Math.round(1600f * distance / speed));
        duration = Math.max(75, Math.min(Ui.MOTION_PANEL, duration));
        body.animate().translationY(end).setDuration(duration)
                .setInterpolator(Ui.EASING)
                .withEndAction(() -> { settling = null; if (!open) dismiss(); }).start();
        scrim.animate().alpha(open ? 1 : 0).setDuration(duration).setInterpolator(Ui.EASING).start();
    }
    void dismiss() {
        settling = null;
        if (popup != null) popup.dismiss();
        if (isShowing()) hideKeyboard();
        body.animate().cancel(); scrim.animate().cancel();
        if (overlay.getParent() instanceof ViewGroup parent) parent.removeView(overlay);
        overlay.removeView(body); host = null;
    }

    private View tab(TextView label, View underline, boolean bookmark) {
        LinearLayout tab = Ui.column(activity); label.setGravity(Gravity.CENTER);
        tab.addView(label, new LinearLayout.LayoutParams(-1, 0, 1)); tab.addView(underline, lp(-1, 2));
        tab.setOnClickListener(v -> selectTab(bookmark));
        tab.setContentDescription(bookmark ? "书签标签" : "最近标签"); tab.setBackground(Ui.ripple(Ui.SURFACE));tab.setFocusable(true);
        return tab;
    }
    private void markTab(TextView label,View line,boolean checked){
        View tab=(View)label.getParent();tab.setSelected(checked);
        if(android.os.Build.VERSION.SDK_INT>=30)tab.setStateDescription(checked?"已选中":"未选中");
        if(Ui.material==ThemeMaterial.CLASSIC){line.setBackgroundColor(checked?Ui.ACCENT:Color.TRANSPARENT);return;}
        line.setVisibility(View.GONE);Ui.chromeText(label,checked?Ui.ACCENT:Ui.MUTED);
        android.graphics.drawable.GradientDrawable fill=checked?Ui.material.card(activity,Ui.TINT,SettingsDesign.radius(18)):Ui.background(Color.TRANSPARENT,0);
        tab.setBackground(fill);tab.setForeground(SettingsDesign.ripple(activity,Color.TRANSPARENT,SettingsDesign.radius(18)));
    }
    private void update() {
        Ui.chromeText(recent,showingBookmarks ? Ui.MUTED : Ui.TEXT);
        Ui.chromeText(bookmarks,showingBookmarks ? Ui.TEXT : Ui.MUTED);
        recent.setTypeface(null, showingBookmarks ? android.graphics.Typeface.NORMAL : android.graphics.Typeface.BOLD);
        bookmarks.setTypeface(null, showingBookmarks ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        markTab(recent,recentLine,!showingBookmarks);markTab(bookmarks,bookmarkLine,showingBookmarks);
        updateList(false);
    }
    private void selectTab(boolean bookmark) {
        if (showingBookmarks == bookmark) return;
        showingBookmarks = bookmark;
        update();
        list.setSelection(0);
        if (Ui.motionEnabled()) Ui.fadeIn(list);
    }
    private boolean searching() { return searchRow.getVisibility() == View.VISIBLE; }
    private void toggleSearch(boolean open) {
        if (!open) hideKeyboard();
        searchRow.setVisibility(open ? View.VISIBLE : View.GONE);
        if (open) {
            search.requestFocus();
            search.post(() -> {
                if (isShowing() && searching() && search.hasFocus())
                    activity.getSystemService(InputMethodManager.class).showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
            });
        } else {
            search.clearFocus();
            search.setText("");
        }
        resize();
    }
    private void hideKeyboard() {
        if (search.getWindowToken() != null && (searching() || search.hasFocus()))
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
    }
    private void updateList(boolean resetScroll) {
        entries = places.entries(showingBookmarks);
        List<String> groups = showingBookmarks ? places.groups() : List.of();
        if (showingBookmarks && !groups.contains(selectedGroup)) selectedGroup = "";
        boolean groupVisible = showingBookmarks && !groups.isEmpty();
        groupBar.setVisibility(groupVisible ? View.VISIBLE : View.GONE);
        groupLabel.setText(selectedGroup.isEmpty() ? "全部书签" : selectedGroup);
        if (android.os.Build.VERSION.SDK_INT >= 30)
            groupLabel.setStateDescription(selectedGroup.isEmpty() ? "全部书签" : selectedGroup);
        filterList(resetScroll);
        resize();
    }
    private void filterList(boolean resetScroll) {
        String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        List<String> terms = query.isEmpty() ? List.of() : Arrays.asList(query.split("\\s+"));
        visible.clear();
        for (var entry : entries) {
            if (showingBookmarks && !selectedGroup.isEmpty() && !selectedGroup.equals(entry.group())) continue;
            if (!terms.isEmpty()) {
                String index = (entry.label() + " " + entry.displayPath() + " " + entry.group()).toLowerCase(Locale.ROOT);
                if (!terms.stream().allMatch(index::contains)) continue;
            }
            visible.add(entry);
        }
        adapter.notifyDataSetChanged();
        if (resetScroll) list.setSelection(0);
        empty.setText(!terms.isEmpty() ? "没有匹配的记录" : showingBookmarks
                ? (selectedGroup.isEmpty() ? "暂无书签" : "此分组还没有书签")
                : (places.recordsRecent() ? "暂无最近目录" : "已暂停最近目录记录"));
    }
    private void openPairs() { close(); openPairs.run(); }
    private void menu() {
        if (popup != null) popup.dismiss();
        var commands = new ArrayList<MenuSurfaces.Command>();
        commands.add(new MenuSurfaces.Command("添加分组", R.drawable.ic_plus, () -> editGroup("")));
        commands.add(new MenuSurfaces.Command("调整高度", R.drawable.ic_settings, this::heightDialog));
        commands.add(new MenuSurfaces.Command("手势说明", R.drawable.ic_info, () -> MaterialDialogs.builder(activity)
                .setTitle("手势说明").setMessage("从底部工具栏上滑打开面板，列表回到顶部后下滑收起。\n\n长按条目可管理书签或移除记录。搜索支持名称和路径。")
                .setPositiveButton("关闭", null).show()));
        commands.add(new MenuSurfaces.Command("添加当前目录到书签", R.drawable.ic_bookmark, this::bookmarkCurrent));
        commands.add(new MenuSurfaces.Command(places.recordsRecent() ? "暂停最近记录" : "开启最近记录", R.drawable.ic_check, () -> {
            places.recordsRecent(!places.recordsRecent());
            Tasks.toast(activity, places.recordsRecent() ? "已开启最近记录" : "已暂停最近记录");
            updateList(false);
        }));
        commands.add(new MenuSurfaces.Command("清空最近目录", R.drawable.ic_trash, () -> confirmClear(false)));
        if (showingBookmarks) commands.add(new MenuSurfaces.Command("清空书签", R.drawable.ic_trash, () -> confirmClear(true)));

        ScrollView scroll = new ScrollView(activity);
        LinearLayout content = Ui.column(activity);
        content.setPadding(dp(5), dp(5), dp(5), dp(5));
        scroll.addView(content);
        Rect display = new Rect();
        more.getWindowVisibleDisplayFrame(display);
        int width = Math.max(1, Math.min(dp(246), display.width() - dp(16)));
        int[] location = new int[2]; more.getLocationOnScreen(location);
        int below = display.bottom - location[1] - more.getHeight() - dp(8);
        int above = location[1] - display.top - dp(8);
        int available = Math.max(below, above);
        int height = Math.min(commands.size() * dp(48) + dp(10), Math.max(dp(48), available));
        PopupWindow menu = new PopupWindow(scroll, width, height, true);
        popup = menu;
        menu.setBackgroundDrawable(Ui.material.card(activity, Ui.SURFACE, SettingsDesign.radius(16)));
        menu.setElevation(dp(12));
        menu.setOutsideTouchable(true);
        menu.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        menu.setOnDismissListener(() -> { if (popup == menu) popup = null; });
        if (Ui.motionEnabled()) {
            var fade = new android.transition.Fade();
            fade.setDuration(Ui.MOTION_SHORT);
            fade.setInterpolator(Ui.EASING);
            menu.setEnterTransition(fade);
            menu.setExitTransition(fade.clone());
        } else {
            menu.setEnterTransition(null);
            menu.setExitTransition(null);
            menu.setAnimationStyle(0);
        }
        for (var command : commands) {
            LinearLayout row = Ui.row(activity);
            row.setPadding(dp(12), 0, dp(10), 0);
            row.addView(Ui.image(activity, command.icon(), Ui.accentText(Ui.SURFACE)), lp(22, 22));
            TextView label = Ui.chromeLabel(activity, command.title(), 15, Ui.TEXT);
            label.setPadding(dp(12), 0, 0, 0);
            row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
            row.setFocusable(true);
            row.setBackground(SettingsDesign.ripple(activity, Color.TRANSPARENT, SettingsDesign.radius(10)));
            row.setOnClickListener(v -> { menu.dismiss(); command.action().run(); });
            content.addView(row, lp(-1, 48));
        }
        menu.showAsDropDown(more, -dp(4), 0, Gravity.END);
    }
    private void heightDialog() {
        if (searching()) toggleSearch(false);
        var builder = MaterialDialogs.builder(activity);
        LinearLayout column = Ui.column(builder.getContext());
        column.setPadding(dp(24), dp(14), dp(24), dp(4));
        TextView value = Ui.chromeLabel(builder.getContext(), activity.getString(R.string.bookmark_height_percent, heightPercent),
                18, Ui.accentText(Ui.SURFACE));
        value.setTypeface(null, android.graphics.Typeface.BOLD);
        value.setGravity(Gravity.CENTER_HORIZONTAL);
        SeekBar slider = new SeekBar(builder.getContext());
        slider.setContentDescription("书签面板高度");
        slider.setMax(DirectoryPlaces.MAX_HEIGHT - DirectoryPlaces.MIN_HEIGHT);
        slider.setProgress(heightPercent - DirectoryPlaces.MIN_HEIGHT);
        column.addView(value, lp(-1, -2));
        column.addView(slider, lp(-1, 48));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                heightPercent = progress + DirectoryPlaces.MIN_HEIGHT;
                value.setText(activity.getString(R.string.bookmark_height_percent, heightPercent));
                resize();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { places.height(heightPercent); }
        });
        AlertDialog dialog = builder.setTitle("调整高度").setView(column)
                .setNeutralButton("恢复默认", null).setPositiveButton("关闭", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener(v -> slider.setProgress(DirectoryPlaces.DEFAULT_HEIGHT - DirectoryPlaces.MIN_HEIGHT)));
        dialog.setOnDismissListener(d -> places.height(heightPercent));
        dialog.show();
    }
    private void bookmarkCurrent() {
        if (RemoteMount.isRemote(current)) { Tasks.toast(activity, "请在网络存储中保存服务器"); return; }
        places.bookmark(DirectoryPlaces.Entry.from(current).withGroup(selectedGroup));
        if (searching()) toggleSearch(false);
        selectTab(true);
        updateList(false);
        Tasks.toast(activity, "已添加书签");
    }
    private void confirmClear(boolean bookmarks) {
        MaterialDialogs.builder(activity).setTitle(bookmarks ? "清空全部书签？" : "清空最近目录？")
                .setNegativeButton("取消", null).setPositiveButton("清空", (d, w) -> {
                    places.clear(bookmarks);
                    updateList(true);
                }).show();
    }
    private void chooseGroup() {
        var groups = places.groups();
        var labels = new ArrayList<>(groups);
        labels.add(0, "全部书签");
        MaterialDialogs.builder(activity).setTitle("选择书签分组")
                .setSingleChoiceItems(labels.toArray(new String[0]), groups.indexOf(selectedGroup) + 1, (d, i) -> {
                    selectedGroup = i == 0 ? "" : groups.get(i - 1);
                    d.dismiss();
                    updateList(true);
                }).setNegativeButton("取消", null).show();
    }
    private void groupMenu() {
        String group = selectedGroup;
        if (group.isEmpty()) { editGroup(""); return; }
        MaterialDialogs.builder(activity).setTitle(group).setItems(new String[]{"重命名分组", "删除分组"}, (d, w) -> {
            if (w == 0) editGroup(group);
            else MaterialDialogs.builder(activity).setTitle("删除分组“" + group + "”？")
                    .setMessage("分组中的书签会留在全部书签中。")
                    .setNegativeButton("取消", null).setPositiveButton("删除分组", (confirm, which) -> {
                        places.changeGroup(group, "");
                        selectedGroup = "";
                        updateList(true);
                    }).show();
        }).show();
    }
    private void editGroup(String original) { editGroup(original, null); }
    private void editGroup(String original, DirectoryPlaces.Entry assigning) {
        boolean create = original.isEmpty();
        EditText name = Ui.input(activity, "分组名称");
        name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(64)});
        name.setText(original);
        if (!create) name.selectAll();
        AlertDialog dialog = MaterialDialogs.builder(activity).setTitle(create ? "添加分组" : "重命名分组")
                .setView(name).setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = name.getText().toString().trim();
            if (!DirectoryPlaces.validGroup(value)) { name.setError("请输入 1 至 64 个字符的自定义名称"); return; }
            if (!(create ? places.addGroup(value) : places.changeGroup(original, value))) {
                name.setError("已有同名分组"); return;
            }
            if (assigning != null) places.assignGroup(assigning.key(), value);
            selectedGroup = value;
            dialog.dismiss();
            selectTab(true);
            updateList(true);
        }));
        dialog.show();
    }
    private void assignGroup(DirectoryPlaces.Entry entry) {
        var groups = places.groups();
        if (groups.isEmpty()) { editGroup("", entry); return; }
        var labels = new ArrayList<>(groups);
        labels.add(0, "未分组");
        MaterialDialogs.builder(activity).setTitle("移动到分组")
                .setSingleChoiceItems(labels.toArray(new String[0]), groups.indexOf(entry.group()) + 1, (d, i) -> {
                    places.assignGroup(entry.key(), i == 0 ? "" : groups.get(i - 1));
                    d.dismiss();
                    updateList(false);
                }).setNegativeButton("取消", null).show();
    }
    private void entryMenu(DirectoryPlaces.Entry entry) {
        String[] choices = showingBookmarks ? new String[]{"重命名书签", "上移", "下移", "移动到分组", "删除书签"}
                : new String[]{"添加到书签", "移除最近记录"};
        boolean bookmark = showingBookmarks;
        MaterialDialogs.builder(activity).setTitle(entry.label()).setItems(choices, (d, which) -> {
            if (!bookmark) {
                if (which == 0) places.bookmark(entry); else places.remove(false, entry.key());
            } else if (which == 0) { rename(entry); return; }
            else if (which == 3) { assignGroup(entry); return; }
            else if (which == 4) places.remove(true, entry.key());
            else places.move(entry.key(), which == 1 ? -1 : 1, selectedGroup);
            update();
        }).show();
    }
    private void rename(DirectoryPlaces.Entry entry) {
        EditText name = Ui.input(activity, "书签名称"); name.setText(entry.label());
        AlertDialog rename = MaterialDialogs.builder(activity).setTitle("重命名书签").setView(name)
                .setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        rename.setOnShowListener(v -> rename.getButton(-1).setOnClickListener(w -> {
            String value = name.getText().toString().trim();
            if (value.isEmpty()) { name.setError("名称不能为空"); return; }
            places.rename(entry.key(), value); rename.dismiss(); update();
        })); rename.show();
    }
    private LinearLayout.LayoutParams lp(int width, int height) {
        return new LinearLayout.LayoutParams(width < 0 ? width : Ui.dp(activity, width), height < 0 ? height : Ui.dp(activity, height));
    }
    private int dp(int size) { return Ui.dp(activity, size); }
    private final class Row {
        final LinearLayout row = Ui.row(activity);
        final TextView title = Ui.chromeSingle(activity, "", 16, Ui.TEXT), path = Ui.chromeSingle(activity, "", 11, Ui.MUTED);
        final ImageView icon = Ui.image(activity, R.drawable.ic_folder, Color.WHITE);
        final FileIconTheme.Binding iconBinding = new FileIconTheme.Binding(icon,new android.graphics.drawable.GradientDrawable(),7,4);
        Row() {
            row.setPadding(Ui.dp(activity, 12), 0, Ui.dp(activity, 12), 0);
            row.setLayoutParams(new AbsListView.LayoutParams(-1, Ui.dp(activity, 60)));
            row.addView(icon, lp(36, 36));
            LinearLayout text = Ui.column(activity); text.setPadding(Ui.dp(activity, 12), 0, 0, 0);
            text.addView(title, lp(-1, 25)); text.addView(path, lp(-1, 18));
            row.addView(text, new LinearLayout.LayoutParams(0, -2, 1)); row.setTag(this);
        }
    }

    @android.annotation.SuppressLint("ViewConstructor") // Constructed in code with a required gesture action.
    static final class SwipeLayout extends LinearLayout {
        private final boolean upward;
        private final Runnable action;
        private final int slop;
        private float x, y;
        private boolean swiping;
        /** The drawer supplies its own bottom padding, so the system must not add it again. */
        boolean persistentInsets;
        private Runnable dragStart;
        private Consumer<Float> dragProgress;
        private java.util.function.BiConsumer<Boolean, Float> dragEnd;
        private VelocityTracker velocity;
        java.util.function.BooleanSupplier canSwipe = () -> true;
        SwipeLayout(android.content.Context context, boolean upward, Runnable action) {
            super(context); this.upward = upward; this.action = action;
            setClickable(true);
            setFocusable(true); setOnClickListener(v -> action.run());
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
        }
        void setDragCallbacks(Runnable start, Consumer<Float> progress, java.util.function.BiConsumer<Boolean, Float> end) {
            dragStart = start; dragProgress = progress; dragEnd = end;
        }
        float startFraction() { int[] location = new int[2]; getLocationOnScreen(location); return getWidth() == 0 ? 0 : (x - location[0]) / getWidth(); }
        @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            return persistentInsets ? insets : super.onApplyWindowInsets(insets);
        }
        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                clearVelocity();
                velocity = VelocityTracker.obtain();
            }
            if (velocity != null) {
                MotionEvent absolute = MotionEvent.obtain(event);
                absolute.offsetLocation(event.getRawX() - event.getX(), event.getRawY() - event.getY());
                velocity.addMovement(absolute);
                absolute.recycle();
            }
            try { return super.dispatchTouchEvent(event); }
            finally {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                        || action == MotionEvent.ACTION_POINTER_DOWN) clearVelocity();
            }
        }
        private void clearVelocity() {
            if (velocity != null) { velocity.recycle(); velocity = null; }
        }
        @Override protected void onDetachedFromWindow() {
            clearVelocity();
            super.onDetachedFromWindow();
        }
        private void begin(MotionEvent event) {
            // A tap must not freeze an opening animation; a real drag cancels it through dragStart.
            if (dragStart == null) animate().cancel();
            x = event.getRawX(); y = event.getRawY(); swiping = false;
        }
        private boolean track(MotionEvent event) {
            float dy = event.getRawY() - y;
            if (!swiping && (upward ? -dy : dy) > slop
                    && Math.abs(dy) > Math.abs(event.getRawX() - x) * 1.5f && canSwipe.getAsBoolean()) {
                swiping = true;
                getParent().requestDisallowInterceptTouchEvent(true);
                if (dragStart != null) dragStart.run();
            }
            return swiping;
        }
        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) begin(event);
            return event.getActionMasked() == MotionEvent.ACTION_MOVE && track(event);
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            int type = event.getActionMasked();
            if (type == MotionEvent.ACTION_DOWN) { begin(event); return true; }
            if (type == MotionEvent.ACTION_MOVE && track(event)) {
                float distance = Math.max(0, upward ? y - event.getRawY() : event.getRawY() - y);
                if (dragProgress != null) dragProgress.accept(distance);
                else setTranslationY((upward ? -1 : 1) * distance);
                return true;
            }
            if (!swiping) {
                if (type == MotionEvent.ACTION_UP) {
                    if (Math.abs(event.getRawX() - x) <= slop && Math.abs(event.getRawY() - y) <= slop) performClick();
                    return true;
                }
                return super.onTouchEvent(event);
            }
            if (type == MotionEvent.ACTION_UP || type == MotionEvent.ACTION_CANCEL || type == MotionEvent.ACTION_POINTER_DOWN) {
                float distance = Math.max(0, upward ? y - event.getRawY() : event.getRawY() - y);
                float speed = 0f;
                if (type == MotionEvent.ACTION_UP && velocity != null) {
                    velocity.computeCurrentVelocity(1000);
                    float vertical = velocity.getYVelocity();
                    if (Math.abs(vertical) > Math.abs(velocity.getXVelocity()) * 1.5f)
                        speed = upward ? -vertical : vertical;
                }
                int flick = Ui.dp(getContext(), 780);
                boolean commit = type == MotionEvent.ACTION_UP && speed > -flick
                        && (distance >= Ui.dp(getContext(), 48)
                            || distance >= Math.max(slop, Ui.dp(getContext(), 18)) && speed >= flick);
                swiping = false;
                getParent().requestDisallowInterceptTouchEvent(false);
                if (dragEnd != null) dragEnd.accept(commit, commit ? Math.max(0f, speed) : Math.max(0f, -speed));
                else if (commit) action.run();
                else animate().translationY(0).setDuration(Ui.motionEnabled() ? Ui.MOTION_PANEL : 0).setInterpolator(Ui.EASING).start();
            }
            return true;
        }
        @Override public boolean performClick() { super.performClick(); return true; }
    }

}
