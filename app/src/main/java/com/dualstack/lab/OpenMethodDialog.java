package com.dualstack.lab;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import androidx.viewpager.widget.PagerAdapter;
import androidx.viewpager.widget.ViewPager;
import java.util.*;
import java.util.concurrent.Future;
import java.util.function.IntConsumer;

/** One chooser per file. Pages retain their own scroll positions and share the icon cache. */
final class OpenMethodDialog {
    private static final String[] TYPES = {"内置", "系统建议", "文本", "图片", "视频", "音频", "全部"};
    private final Activity activity;
    private final FileStore.Node node;
    private final IntConsumer internal;
    private final AlertDialog dialog;
    private final ViewPager pager;
    private final HorizontalScrollView strip;
    private final TextView[] tabs = new TextView[TYPES.length];
    private final Page[] pages = new Page[TYPES.length];
    private final String[] mimes;
    private final View indicator;
    private final LinearLayout heading, searchRow;
    private final EditText search;
    private final LruCache<String, Drawable.ConstantState> icons = new LruCache<>(48);
    private final Map<String, Future<?>> loading = new HashMap<>();
    private String filter = "";
    private boolean closed;

    static void show(Activity a, FileStore.Node node, boolean automatic, IntConsumer internal) {
        new OpenMethodDialog(a, node, internal).show(automatic);
    }

    private OpenMethodDialog(Activity a, FileStore.Node node, IntConsumer internal) {
        this.activity = a;
        this.node = node;
        this.internal = internal;
        mimes = new String[]{"", OpenMethods.mime(node.name), "text/plain", "image/*", "video/*", "audio/*", "*/*"};
        LinearLayout body = Ui.column(a);
        heading = Ui.row(a);
        heading.setPaddingRelative(dp(22), dp(6), dp(6), 0);
        TextView title = Ui.chromeSingle(a, "打开方式…", 19, Ui.TEXT);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.addView(title, new LinearLayout.LayoutParams(0, dp(48), 1));
        heading.addView(Ui.icon(a, R.drawable.ic_search, "搜索打开方式", Ui.MUTED, () -> searching(true)));
        heading.addView(Ui.icon(a, R.drawable.ic_help_outline, "打开方式帮助", Ui.MUTED, this::help));
        body.addView(heading);

        searchRow = Ui.row(a);
        searchRow.setVisibility(View.GONE);
        searchRow.setPaddingRelative(dp(4), dp(6), dp(12), 0);
        searchRow.addView(Ui.icon(a, R.drawable.ic_back, "退出打开方式搜索", Ui.MUTED, () -> searching(false)));
        search = Ui.input(a, "搜索工具、应用或包名");
        search.setContentDescription("打开方式关键词");
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        SettingsDesign.styleField(search);
        searchRow.addView(search, new LinearLayout.LayoutParams(0, dp(48), 1));
        body.addView(searchRow);
        MainActivity.watch(search, () -> {
            filter = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            for (Page page : pages) if (page != null) page.filter();
        });
        search.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            hideKeyboard();
            return true;
        });

        pager = new ViewPager(a) {
            private int peak;
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                // ViewPager normally fills the available height. Let the active grid measure
                // its rows at the current font scale, and scroll only if the rows don't fit.
                if (MeasureSpec.getMode(heightSpec) != MeasureSpec.EXACTLY) {
                    Page page = page(getCurrentItem());
                    int height = dp(96);
                    if (page.getCount() > 0) {
                        int limit = resolveSize(dp(400), heightSpec);
                        page.grid.measure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
                        height = page.grid.getMeasuredHeight();
                    }
                    heightSpec = MeasureSpec.makeMeasureSpec(resolveSize(height, heightSpec), MeasureSpec.EXACTLY);
                }
                super.onMeasure(widthSpec, heightSpec);
            }
            // This only changes the threshold for a drag. Clicks and accessibility
            // actions stay on the tabs, GridView items and ViewPager's page actions.
            @android.annotation.SuppressLint("ClickableViewAccessibility")
            @Override public boolean onTouchEvent(MotionEvent event) {
                // Keep ViewPager's gesture arbitration and fast flings. A deliberate slow
                // drag should also turn the page unless the finger has reversed course.
                int page = getCurrentItem(), width = getWidth();
                int distance = getScrollX() - page * width;
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_MOVE) peak = Math.max(peak, Math.abs(distance));
                boolean handled = super.onTouchEvent(event);
                if (handled && action == MotionEvent.ACTION_UP && page == getCurrentItem() && width > 0
                        && Math.abs(distance) >= Math.min(width * .30f, dp(112))
                        && peak - Math.abs(distance) <= dp(10)) {
                    setCurrentItem(page + Integer.signum(distance), Ui.motionEnabled());
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) peak = 0;
                return handled;
            }
        };
        pager.setContentDescription("打开方式分页");
        strip = new HorizontalScrollView(a);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setOverScrollMode(View.OVER_SCROLL_NEVER);
        FrameLayout bar = new FrameLayout(a);
        LinearLayout row = Ui.row(a);
        int min = Math.min(dp(96), Math.round(a.getResources().getDisplayMetrics().widthPixels * .20f));
        for (int i = 0; i < TYPES.length; i++) {
            final int position = i;
            TextView tab = tabs[i] = Ui.single(a, TYPES[i], 14, Ui.MUTED);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(15), 0, dp(15), 0);
            tab.setMinWidth(Math.max(dp(66), min));
            tab.setBackground(Ui.ripple(Color.TRANSPARENT));
            tab.setFocusable(true);
            tab.setOnClickListener(v -> pager.setCurrentItem(position, Ui.motionEnabled()));
            row.addView(tab, new LinearLayout.LayoutParams(-2, dp(48)));
        }
        bar.addView(row);
        indicator = new View(a);
        indicator.setBackground(Ui.background(Ui.ACCENT, dp(1)));
        bar.addView(indicator, new FrameLayout.LayoutParams(1, dp(2), Gravity.BOTTOM));
        strip.addView(bar);
        body.addView(strip, new LinearLayout.LayoutParams(-1, dp(48)));
        strip.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            if (r-l != or-ol) slide(pager.getCurrentItem(), 0);
        });
        pager.setAdapter(new PagerAdapter() {
            @Override public int getCount() { return TYPES.length; }
            @Override public CharSequence getPageTitle(int position) { return TYPES[position]; }
            @Override public boolean isViewFromObject(View view, Object item) { return item == view; }
            @Override public Object instantiateItem(ViewGroup parent, int position) {
                View view = page(position).root;
                parent.addView(view);
                return view;
            }
            @Override public void destroyItem(ViewGroup parent, int position, Object item) {
                parent.removeView((View) item);
            }
        });
        pager.addOnPageChangeListener(new ViewPager.SimpleOnPageChangeListener() {
            @Override public void onPageScrolled(int position, float offset, int pixels) { slide(position, offset); }
            @Override public void onPageSelected(int position) { select(position); }
        });
        body.addView(pager, new LinearLayout.LayoutParams(-1, -2));
        body.addView(Ui.line(a));
        dialog = MaterialDialogs.fileAction(a).setView(body).setPositiveButton("关闭", null).create();
        MaterialDialogs.bind(a, dialog, this::close);
        dialog.setOnKeyListener((d, key, event) -> {
            if (key != KeyEvent.KEYCODE_BACK || !searchRow.isShown()) return false;
            if (event.getAction() == KeyEvent.ACTION_UP) searching(false);
            return true;
        });
    }

    private void show(boolean automatic) {
        int first = automatic && !"application/octet-stream".equals(mimes[1]) ? 1 : 0;
        pager.setCurrentItem(first, false);
        select(first);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.setWindowAnimations(Ui.motionEnabled() ? R.style.ActionMenuAnimation : 0);
        }
        dialog.show();
        MaterialDialogs.sizeFileDialog(activity, dialog, 440);
    }

    private Page page(int position) {
        if (pages[position] == null) pages[position] = new Page(position);
        return pages[position];
    }

    private void select(int at) {
        pager.requestLayout();
        for (int i = 0; i < tabs.length; i++) {
            TextView tab = tabs[i];
            tab.setSelected(i == at);
            tab.setTextColor(i == at ? Ui.accentText(Ui.dark ? Ui.PANEL : Ui.SURFACE) : Ui.MUTED);
        }
    }

    private void slide(int index, float offset) {
        View left = tabs[index], right = tabs[Math.min(index + 1, tabs.length - 1)];
        if (left.getWidth() == 0) return;
        float x = left.getLeft() + (right.getLeft() - left.getLeft()) * offset;
        float width = left.getWidth() + (right.getWidth() - left.getWidth()) * offset;
        indicator.setPivotX(0);
        indicator.setScaleX(width);
        indicator.setTranslationX(x);
        strip.scrollTo(Math.round(x + (width - strip.getWidth()) / 2), 0);
    }

    private void help() {
        MaterialDialogs.fileAction(activity).setTitle("打开方式")
                .setMessage("点按分类或左右滑动切换。系统建议按文件类型列出可用应用，“全部”列出能处理文件的应用。\n\n搜索会筛选当前分类，切换分类时保留关键词。长按工具或应用可按后缀设置默认打开方式。")
                .setNegativeButton("管理默认方式", (d, w) -> {
                    dialog.dismiss();
                    activity.startActivity(new Intent(activity, OpenMethodsActivity.class));
                }).setPositiveButton("知道了", null).show();
    }

    private void searching(boolean open) {
        heading.setVisibility(open ? View.GONE : View.VISIBLE);
        searchRow.setVisibility(open ? View.VISIBLE : View.GONE);
        if (open) {
            search.requestFocus();
            search.post(() -> {
                if (!closed && search.isShown() && search.hasFocus())
                    activity.getSystemService(InputMethodManager.class).showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
            });
        } else {
            hideKeyboard();
            search.clearFocus();
            search.setText("");
        }
    }

    private void hideKeyboard() {
        if (search.getWindowToken() != null)
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
    }

    private void close() {
        closed = true;
        for (Page page : pages) if (page != null && page.query != null) page.query.cancel(true);
        for (Future<?> task : loading.values()) task.cancel(true);
        loading.clear();
        icons.evictAll();
    }

    private record Item(OpenMethods.Choice choice, ResolveInfo app, String keywords) {
        Item(OpenMethods.Choice choice, ResolveInfo app) {
            this(choice, app, (choice.label() + " " + choice.component()).toLowerCase(Locale.ROOT));
        }
    }

    private List<Item> builtins() {
        List<Item> items = new ArrayList<>();
        for (int action : OpenMethods.order(activity))
            items.add(new Item(new OpenMethods.Choice(action, "", "", OpenMethods.LABELS[action]), null));
        items.add(new Item(new OpenMethods.Choice(11, "", "", "选择文件"), null));
        return items;
    }

    private List<Item> external(int index) {
        List<Item> items = new ArrayList<>();
        for (ResolveInfo info : OpenMethods.candidates(activity, node.name, mimes[index])) {
            if (Thread.currentThread().isInterrupted()) break;
            try {
                String label = info.loadLabel(activity.getPackageManager()).toString().trim();
                String component = new ComponentName(info.activityInfo.packageName, info.activityInfo.name).flattenToString();
                items.add(new Item(new OpenMethods.Choice(-1, component, mimes[index], label), info));
            } catch (RuntimeException removed) { /* App removed during enumeration. */ }
        }
        if (index != 1) {
            var collator = java.text.Collator.getInstance();
            items.sort((first, second) -> collator.compare(first.choice.label(), second.choice.label()));
        }
        return items;
    }

    private final class Page extends BaseAdapter {
        final FrameLayout root = new FrameLayout(activity);
        final GridView grid = new GridView(activity);
        final TextView status = Ui.text(activity, "读取应用…", 14, Ui.MUTED);
        final int index;
        List<Item> items;
        List<Item> shown = List.of();
        Future<?> query;

        Page(int index) {
            this.index = index;
            grid.setNumColumns(3);
            grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            grid.setPadding(dp(8), dp(8), dp(8), dp(8));
            grid.setSelector(SettingsDesign.ripple(activity, Color.TRANSPARENT, 12));
            grid.setCacheColorHint(Color.TRANSPARENT);
            grid.setVerticalScrollBarEnabled(false);
            grid.setAdapter(this);
            grid.setOnItemClickListener((parent, view, position, id) -> {
                var choice = getItem(position).choice;
                dialog.dismiss();
                if (choice.external()) OpenMethods.launch(activity, node, choice,
                        () -> OpenMethodDialog.show(activity, node, true, internal));
                else internal.accept(choice.action());
            });
            grid.setOnItemLongClickListener((parent, view, position, id) -> {
                var choice = getItem(position).choice;
                if (choice.action() == 11) return false;
                OpenMethods.options(activity, node, choice, dialog);
                return true;
            });
            status.setGravity(Gravity.CENTER);
            status.setPadding(dp(18), 0, dp(18), 0);
            root.addView(grid);
            root.addView(status);
            grid.setEmptyView(status);
            if (index == 0) {
                items = builtins();
                filter();
            } else load();
        }

        void load() {
            status.setOnClickListener(null);
            status.setText("读取应用…");
            query = Tasks.IO.submit(() -> {
                List<Item> result;
                try { result = external(index); }
                catch (RuntimeException failure) {
                    activity.runOnUiThread(() -> {
                        if (closed) return;
                        status.setText("读取失败，点击重试");
                        status.setOnClickListener(v -> load());
                    });
                    return;
                }
                activity.runOnUiThread(() -> {
                    if (closed) return;
                    items = result;
                    filter();
                });
            });
        }

        void filter() {
            if (items == null) return;
            shown = filter.isEmpty() ? items : items.stream()
                    .filter(item -> item.keywords.contains(filter)).collect(java.util.stream.Collectors.toList());
            status.setText(items.isEmpty() ? "没有可用应用，请切换分类" : "没有匹配结果");
            notifyDataSetChanged();
            grid.setSelection(0);
            if (index == pager.getCurrentItem() && root.getParent() != null) pager.requestLayout();
        }

        @Override public int getCount() { return shown.size(); }
        @Override public Item getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View reuse, ViewGroup parent) {
            LinearLayout cell = reuse == null ? Ui.column(activity) : (LinearLayout) reuse;
            if (reuse == null) {
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(dp(3), dp(7), dp(3), dp(6));
                cell.addView(new ImageView(activity), new LinearLayout.LayoutParams(dp(48), dp(48)));
                TextView label = Ui.text(activity, "", 13, Ui.TEXT);
                label.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                label.setPadding(0, dp(5), 0, 0);
                label.setLines(index == 0 && activity.getResources().getConfiguration().fontScale <= 1.05f ? 1 : 2);
                label.setEllipsize(TextUtils.TruncateAt.END);
                cell.addView(label, new LinearLayout.LayoutParams(-1, -2));
            }
            Item item = getItem(position);
            ImageView icon = (ImageView) cell.getChildAt(0);
            TextView label = (TextView) cell.getChildAt(1);
            label.setText(item.choice.label());
            cell.setContentDescription((index == 0 ? "打开方式 " : "外部打开方式 ") + item.choice.label());
            if (index == 0) {
                int action = item.choice.action();
                boolean select = action == 11;
                int color = select ? 0xff64942d : OpenMethods.COLORS[action];
                boolean classic = ToolAppearance.classic();
                icon.setImageResource(select ? R.drawable.ic_check : OpenMethods.ICONS[action]);
                icon.setImageTintList(android.content.res.ColorStateList.valueOf(classic ? Color.WHITE : Ui.accentText(Ui.TINT)));
                icon.setBackground(classic ? Ui.background(color, dp(7)) : Ui.material.card(activity, Ui.TINT, 13));
                icon.setPadding(dp(12), dp(12), dp(12), dp(12));
            } else bindIcon(icon, item);
            return cell;
        }
    }

    private void bindIcon(ImageView icon, Item item) {
        String key = item.choice.component();
        icon.setTag(key);
        Drawable.ConstantState cached = icons.get(key);
        if (cached != null) {
            icon.setImageDrawable(cached.newDrawable(activity.getResources()));
            return;
        }
        icon.setImageResource(R.drawable.ic_package);
        if (loading.containsKey(key)) return;
        loading.put(key, Tasks.IO.submit(() -> {
            Drawable loaded;
            try { loaded = item.app.loadIcon(activity.getPackageManager()); }
            catch (RuntimeException removed) { loaded = null; }
            Drawable.ConstantState state = loaded == null ? null : loaded.getConstantState();
            activity.runOnUiThread(() -> {
                loading.remove(key);
                if (closed || state == null) return;
                icons.put(key, state);
                for (Page page : pages) {
                    if (page == null) continue;
                    ImageView target = page.grid.findViewWithTag(key);
                    if (target != null) target.setImageDrawable(state.newDrawable(activity.getResources()));
                }
            });
        }));
    }

    private int dp(int value) { return Ui.dp(activity, value); }
}
