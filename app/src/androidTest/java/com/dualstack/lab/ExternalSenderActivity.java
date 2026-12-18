package com.dualstack.lab;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Separate test APK and task. Only the temporary read grant makes its provider accessible. */
public final class ExternalSenderActivity extends Activity {
    public static final class PrivateProvider extends ExternalFixtureProvider {}

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("来源任务 " + getTaskId());
        body.addView(title);
        for (String label : new String[]{"外部打开", "外部分享", "剪贴数据分享", "打开只读流"}) {
            Button button = new Button(this);
            button.setText(label);
            body.addView(button);
            button.setOnClickListener(v -> {
                Uri.Builder uri = new Uri.Builder().scheme("content").authority(getPackageName() + ".sender");
                if (label.equals("打开只读流")) uri.path("/pipe");
                else uri.path("/disk").appendQueryParameter("path",
                        "/storage/emulated/0/Download/dualstack-external-069/from-sender.zip");
                Uri file = uri.build();
                Intent request;
                if (label.endsWith("分享")) {
                    request = new Intent(Intent.ACTION_SEND).setType("application/zip");
                    request.setClipData(ClipData.newRawUri("shared", file));
                    if (label.equals("外部分享")) request.putExtra(Intent.EXTRA_STREAM, file);
                } else request = new Intent(Intent.ACTION_VIEW).setDataAndType(file, "application/zip");
                startActivity(request.setPackage(getPackageName().replaceFirst("[.]test$", ""))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .putExtra("searchResult", "/").putExtra("navigatePath", "/"));
            });
        }
        setContentView(body);
    }

    @Override public void onBackPressed() { finishAndRemoveTask(); }
}
