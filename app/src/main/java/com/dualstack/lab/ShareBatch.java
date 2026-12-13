package com.dualstack.lab;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import androidx.core.content.FileProvider;
import java.io.*;
import java.util.*;

/** A share becomes the receiver's responsibility only after successful handoff. */
final class ShareBatch {
    private final Context context;
    private final List<File> staged = new ArrayList<>();
    ShareBatch(Context context) { this.context = context.getApplicationContext(); }

    Intent prepare(List<FileStore.Node> files) throws IOException {
        if (files.isEmpty()) throw new IOException("请先选择文件");
        ArrayList<Uri> streams = new ArrayList<>();
        try {
            for (FileStore.Node node : files) {
                File file = ApkInstall.stageShared(context, node, "-" + node.name, staged.isEmpty());
                staged.add(file);
                streams.add(FileProvider.getUriForFile(context, context.getPackageName() + ".files", file));
            }
            Intent intent = new Intent(streams.size() == 1 ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE)
                    .setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (streams.size() == 1) intent.putExtra(Intent.EXTRA_STREAM, streams.get(0));
            else intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams);
            ClipData clip = ClipData.newRawUri("files", streams.get(0));
            for (int i = 1; i < streams.size(); i++) clip.addItem(new ClipData.Item(streams.get(i)));
            intent.setClipData(clip);
            return intent;
        } catch (IOException | RuntimeException error) { discard(); throw error; }
    }
    void discard() {
        for (File file : staged) ApkInstall.discardStage(context, file);
        staged.clear();
    }
    static void send(Activity activity, List<FileStore.Node> files) {
        ShareBatch batch = new ShareBatch(activity);
        List<FileStore.Node> snapshot = List.copyOf(files);
        Tasks.IO.execute(() -> {
            try {
                Intent intent = batch.prepare(snapshot);
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || activity.isFinishing()) { Tasks.IO.execute(batch::discard); return; }
                    try { activity.startActivity(Intent.createChooser(intent, "分享文件")); }
                    catch (RuntimeException e) { Tasks.IO.execute(batch::discard); Tasks.showError(activity, e); }
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (!activity.isDestroyed() && !activity.isFinishing()) Tasks.showError(activity, e);
                });
            }
        });
    }
}
