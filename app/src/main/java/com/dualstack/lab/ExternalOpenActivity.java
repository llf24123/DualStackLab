package com.dualstack.lab;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** End the caller-side entry immediately. Only the new document owns the browsing UI. */
public final class ExternalOpenActivity extends Activity {
    private static final int GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
    private static final int DOCUMENT = Intent.FLAG_ACTIVITY_NEW_TASK
            | Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        try {
            if (saved == null) open(this, getIntent());
        } finally {
            finish();
        }
    }

    static boolean isDocument(Intent intent) {
        return intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null && (intent.getFlags() & DOCUMENT) == DOCUMENT;
    }

    static Intent document(Context context, Intent incoming) {
        Uri uri = ExternalFiles.uri(incoming);
        if (uri == null || !("file".equals(uri.getScheme()) || "content".equals(uri.getScheme())))
            throw new IllegalArgumentException("没有可打开的文件");
        // SEND also needs a data URI so a desktop launch (no data) cannot match this task.
        // Never forward another app's navigation extras, task flags or unrelated ClipData.
        return new Intent(context, MainActivity.class).setAction(Intent.ACTION_VIEW)
                .setDataAndType(uri, incoming.getType())
                .setFlags(DOCUMENT | (incoming.getFlags() & GRANTS));
    }

    static void open(Activity activity, Intent incoming) {
        try {
            activity.startActivity(document(activity, incoming));
        } catch (RuntimeException error) {
            Tasks.toast(activity, "无法打开外部文件，请检查文件和读取权限");
        }
    }
}
