package com.dualstack.lab;

import android.app.*;
import android.view.*;
import android.widget.*;
import java.util.*;

@android.annotation.SuppressLint("ViewConstructor") // Created with its basket and destination action, never inflated.
final class FileBasketBar extends LinearLayout {
    private final Activity activity;
    private final FileBasket basket;
    private final TextView count, paste;
    FileBasketBar(Activity activity, FileBasket basket, Runnable onPaste) {
        super(activity); this.activity = activity; this.basket = basket;
        count = button(this::manage); paste = button(onPaste);
        ThemeMaterial.paint(this, ThemeMaterial.Surface.FOOTER);
        refresh();
    }
    private TextView button(Runnable action) {
        TextView v = Ui.single(activity, "", 14, Ui.ACCENT);
        v.setGravity(Gravity.CENTER); v.setFocusable(true); v.setBackground(Ui.ripple(android.graphics.Color.TRANSPARENT));
        v.setOnClickListener(w -> action.run());
        addView(v, new LayoutParams(0, -1, 1));
        return v;
    }
    void target(boolean right) { paste.setText(right ? "粘贴到右窗" : "粘贴到左窗"); }
    void refresh() {
        count.setText(activity.getString(R.string.file_basket_count, basket.size()));
        setVisibility(basket.size() == 0 ? GONE : VISIBLE);
    }
    private void manage() {
        var items = basket.items(); boolean[] selected = new boolean[items.size()];
        String[] labels = items.stream().map(ref -> ref.path()).toArray(String[]::new);
        AlertDialog dialog = MaterialDialogs.builder(activity).setTitle("文件篮")
                .setMultiChoiceItems(labels, selected, (d, i, checked) -> selected[i] = checked)
                .setPositiveButton("移出所选", null).setNeutralButton("清空", (d, w) ->
                        MaterialDialogs.builder(activity).setTitle("清空文件篮？").setMessage("原文件会保留。")
                                .setNegativeButton("取消", null).setPositiveButton("清空", (c, n) -> {
                                    basket.remove(items); refresh();
                                }).show()).setNegativeButton("关闭", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(-1).setOnClickListener(v -> {
            List<FileBasket.Ref> removed = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) if (selected[i]) removed.add(items.get(i));
            if (removed.isEmpty()) { Tasks.toast(activity, "请选择要移出的项目"); return; }
            basket.remove(removed); refresh(); dialog.dismiss();
        }));
        dialog.show();
    }
}
