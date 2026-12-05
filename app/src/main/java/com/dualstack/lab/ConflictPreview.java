package com.dualstack.lab;

import android.app.*;
import android.content.Context;
import android.content.pm.*;
import android.graphics.Bitmap;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Future;

final class ConflictPreview {
    private static final int TEXT_LIMIT = 32 * 1024;
    record Side(String description, Bitmap image, Set<String> signers) {}
    record Result(String summary, Side first, Side second) {}
    private record Sample(String text, boolean truncated) {}

    static boolean supports(FileStore.Node a, FileStore.Node b) {
        return regularEntry(a) && regularEntry(b) && (PreviewActivity.isImageName(a.name) && PreviewActivity.isImageName(b.name)
                || MainActivity.isText(a.name) && MainActivity.isText(b.name) || isApk(a) && isApk(b));
    }
    private static boolean isApk(FileStore.Node node) { return node.name.toLowerCase(Locale.ROOT).endsWith(".apk"); }
    private static boolean regularEntry(FileStore.Node node) {
        return !node.directory && (node.unixMode < 0 || android.system.OsConstants.S_ISREG(node.unixMode));
    }

    static void show(Activity a, FileStore store, FileStore.Node source, FileStore.Node other, String otherLabel) {
        var builder = MaterialDialogs.transfer(a, "同名文件预览");
        Context c = builder.getContext();
        LinearLayout body = Ui.column(c);
        int pad = Ui.dp(c, 16); body.setPadding(pad, pad, pad, pad);
        TextView summary = Ui.chromeLabel(c, "正在读取预览…", 15, Ui.TEXT); body.addView(summary);
        ScrollView scroll = new ScrollView(c); scroll.addView(body);
        AlertDialog dialog = builder.setView(scroll).setPositiveButton("返回处理", null).create();
        CancellationSignal signal = new CancellationSignal();
        Tasks.Progress progress = new Tasks.Progress();
        dialog.show();
        Future<?> job = Tasks.IO.submit(() -> {
            try {
                Result result = progress.run(() -> read(store, source, other, signal));
                a.runOnUiThread(() -> {
                    if (!dialog.isShowing() || a.isDestroyed() || a.isFinishing()) return;
                    summary.setText(result.summary);
                    if (result.first != null) {
                        boolean images = result.first.image != null;
                        LinearLayout columns = images ? Ui.row(c) : Ui.column(c); body.addView(columns);
                        side(c, columns, "来源", result.first, images);
                        side(c, columns, otherLabel, result.second, images);
                    }
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> {
                    if (dialog.isShowing() && !a.isDestroyed())
                        summary.setText(a.getString(R.string.conflict_preview_error, Objects.toString(e.getMessage(), "读取失败")));
                });
            }
        });
        Runnable cancel = () -> {
            if (job.isDone() || !progress.cancelled.compareAndSet(false, true)) return;
            job.cancel(true);
            Tasks.CONTROL.execute(() -> { signal.cancel(); progress.abortActive(); });
        };
        body.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) { }
            public void onViewDetachedFromWindow(View v) { cancel.run(); }
        });
        dialog.setOnDismissListener(d -> cancel.run());
    }
    private static void side(Context c, LinearLayout parent, String label, Side side, boolean image) {
        LinearLayout column = Ui.column(c); int gap = Ui.dp(c, 4);
        column.setPadding(gap, Ui.dp(c, 10), gap, 0);
        parent.addView(column, image ? new LinearLayout.LayoutParams(0, -2, 1) : new LinearLayout.LayoutParams(-1, -2));
        column.addView(Ui.text(c, label, 13, Ui.accentText(Ui.dark ? Ui.PANEL : Ui.SURFACE)));
        if (image) {
            ImageView thumb = new ImageView(c); thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumb.setImageBitmap(side.image); thumb.setContentDescription(label + "图片");
            column.addView(thumb, new LinearLayout.LayoutParams(-1, Ui.dp(c, 180)));
        }
        TextView description = Ui.chromeLabel(c, side.description, 14, Ui.TEXT); description.setTextIsSelectable(true); column.addView(description);
    }
    static Result read(FileStore store, FileStore.Node a, FileStore.Node b, CancellationSignal signal) throws Exception {
        if (MainActivity.isText(a.name)) {
            Sample src = sample(store, a, signal), dst = sample(store, b, signal);
            var rows = TextDiff.compare(src.text, dst.text, false, false, signal::isCanceled);
            int changed = 0; StringBuilder excerpt = new StringBuilder();
            for (var row : rows) if (row.kind() != TextDiff.Kind.SAME) {
                if (++changed <= 3) {
                    if (row.leftLine() > 0) excerpt.append("\n来源 ").append(row.leftLine()).append("　").append(shortLine(row.left()));
                    if (row.rightLine() > 0) excerpt.append("\n对照 ").append(row.rightLine()).append("　").append(shortLine(row.right()));
                    excerpt.append('\n');
                }
            }
            String scope = src.truncated || dst.truncated ? "各取开头最多 32 KiB · " : "";
            return new Result(scope + (changed == 0 ? "文本行内容一致" : "文本差异 " + changed + " 行\n" + excerpt), null, null);
        }
        boolean apk = isApk(a);
        Side first = inspect(store, a, apk, signal), second = inspect(store, b, apk, signal);
        String summary = "图片对照";
        if (apk) summary = first.signers.isEmpty() || second.signers.isEmpty() ? "无法确认签名是否一致"
                : first.signers.equals(second.signers) ? "当前签名证书一致" : "当前签名证书不同";
        return new Result(summary, first, second);
    }
    private static Sample sample(FileStore store, FileStore.Node n, CancellationSignal signal) throws IOException {
        signal.throwIfCanceled();
        try (InputStream input = store.readForSearch(n, signal); var abort = FileStore.abortRead(input)) {
            byte[] bytes = FileStore.readBytes(input, TEXT_LIMIT + 1); boolean partial = bytes.length > TEXT_LIMIT;
            String text = partial ? TextCodec.decodePrefix(Arrays.copyOf(bytes, TEXT_LIMIT), null).text() : TextCodec.decode(bytes, null).text();
            return new Sample(text, partial);
        }
    }
    private static String shortLine(String line) {
        return line.length() <= 140 ? line : line.substring(0, 140) + "…";
    }
    private static Side inspect(FileStore store, FileStore.Node node, boolean apk, CancellationSignal signal) throws Exception {
        signal.throwIfCanceled();
        File file = store.materializePreview(node, signal);
        try {
            signal.throwIfCanceled();
            if (!apk) {
                Bitmap thumb = PreviewActivity.decodeThumbnail(file, 640);
                if (thumb == null) throw new IOException("无法解码图片：" + node.name);
                return new Side(FileStore.size(file.length()), thumb, Set.of());
            }
            int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
            PackageInfo info = store.context().getPackageManager().getPackageArchiveInfo(file.getPath(), flags);
            if (info == null) throw new IOException("无法解析 APK：" + node.name);
            Signature[] signatures = Build.VERSION.SDK_INT >= 28 && info.signingInfo != null ? info.signingInfo.getApkContentsSigners() : info.signatures;
            Set<String> fingerprints = new TreeSet<>();
            if (signatures != null) for (Signature sig : signatures)
                fingerprints.add(DeviceInfo.hex(MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())));
            long version = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            String detail = info.packageName + "\n版本 " + Objects.toString(info.versionName, "未知") + " (" + version + ")\n证书 SHA-256\n"
                    + (fingerprints.isEmpty() ? "不可读取" : String.join("\n", fingerprints));
            return new Side(detail, null, fingerprints);
        } finally { store.release(node, file); }
    }
}
