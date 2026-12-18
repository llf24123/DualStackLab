package com.dualstack.lab;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.Future;

/** Connection profiles and file operations for one remote share. */
public final class RemoteStorageActivity extends LabActivity {
    private static final int UPLOAD = 1, DOWNLOAD = 2, KEY = 3;
    private static final int REQUEST_LAN = 104;
    private Connection pendingLan;
    private static final int MAX_KEY_BYTES = 1024 * 1024;
    private static final List<String> SCHEMES = List.of("ftp", "sftp", "https", "smb");
    private static final List<String> PROTOCOLS = List.of("FTP", "SSH（SFTP）", "HTTPS WebDAV", "SMB");
    private record Profile(String name, String address, String user, String fingerprint) {
        String id(){return FileStore.hexDigest(FileStore.sha256Digest().digest(
                new JSONArray(List.of(address,user,fingerprint)).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
    }
    private record Connection(Profile profile, String secret, Uri key) { }
    private record RemoteFile(List<String> path, RemoteStorage.Entry entry) { }
    private record DownloadRequest(Profile profile, boolean keyLogin, RemoteFile file, Uri destination) { }
    private record UploadRequest(Profile profile, boolean keyLogin, List<String> folder, List<Uri> documents) { }
    private record LocalFile(Uri uri, String name, long size) { }

    private RemoteStorage remote;
    private Profile activeProfile;
    private List<String> path = List.of();
    private List<RemoteStorage.Entry> entries = List.of();
    private DownloadRequest pendingDownload;
    private UploadRequest pendingUpload;
    private boolean downloading;
    private Uri privateKey;
    private boolean usePrivateKey;
    private boolean choosingPrivateKey;
    private ScrollView formScroll;
    private LinearLayout commands, serverSection, credentialsSection, formActions;
    private TextView serverLabel, credentialsLabel;
    private TextView location, hint;
    private ListView list;
    private BaseAdapter adapter;
    private Button profiles, protocol, authentication, connect, save, key, parent, upload, more, disconnect, cancelDownload;
    private TextView downloadNotice;
    private EditText serverName, endpoint, account, password, fingerprint;
    private OperationProgressView progressView;
    private Tasks.Progress transfer;
    private String phase = "";
    private String selectedScheme = "sftp";
    private Future<?> work;
    private int generation;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout body = Ui.column(this);
        LinearLayout toolbar = Ui.toolbar(this, "网络存储", this::handleBack);
        disconnect = button("断开", this::disconnect);
        toolbar.addView(disconnect);
        body.addView(toolbar);
        int pad = Ui.dp(this, 16);
        LinearLayout form = Ui.column(this);
        form.setPadding(pad, pad, pad, pad);
        profiles = button("已保存的服务器", this::chooseProfile);
        form.addView(profiles);
        serverName = input("服务器名称（可选）");
        endpoint = input("服务器地址");
        endpoint.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        account = input("用户名");
        password = input("密码");
        password.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        fingerprint = input("SSH 主机指纹（可首次连接时核对）");
        authentication = button("登录方式 · 密码", this::chooseAuthentication);
        key = button("选择 SSH 私钥", this::launchKeyPicker);
        serverSection = SettingsDesign.card(this);
        serverLabel = SettingsDesign.label(this, "服务器");
        serverSection.addView(serverLabel);
        form.addView(serverSection);
        addField(serverSection, serverName);
        protocol = button("协议", this::chooseProtocol);
        addField(serverSection, protocol);
        addField(serverSection, endpoint);
        credentialsSection = SettingsDesign.card(this);
        credentialsLabel = SettingsDesign.label(this, "登录凭据");
        credentialsSection.addView(credentialsLabel);
        form.addView(credentialsSection);
        for (View field : List.of(account, authentication, key, password, fingerprint)) addField(credentialsSection, field);
        hint = Ui.text(this, "", 13, Ui.MUTED);
        hint.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        form.addView(hint);
        downloadNotice = Ui.text(this, "", 14, Ui.TEXT);
        downloadNotice.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        form.addView(downloadNotice, 1);
        cancelDownload = button("放弃待下载文件", () -> { pendingUpload = null; discardDownload(true); });
        form.addView(cancelDownload, 2);
        formActions = Ui.row(this);
        formActions.setPadding(pad, Ui.dp(this, 8), pad, Ui.dp(this, 8));
        ThemeMaterial.paint(formActions, ThemeMaterial.Surface.FOOTER);
        save = button("保存服务器", this::saveCurrentProfile);
        connect = button("连接", this::connect);
        formActions.addView(save, weighted());
        LinearLayout.LayoutParams primaryBounds = weighted();
        primaryBounds.setMarginStart(Ui.dp(this, 8));
        formActions.addView(connect, primaryBounds);
        formScroll = new ScrollView(this);
        formScroll.setFillViewport(true);
        formScroll.addView(form);
        body.addView(formScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        body.addView(formActions);

        location = Ui.text(this, "", 14, Ui.TEXT);
        location.setPadding(pad, Ui.dp(this, 8), pad, Ui.dp(this, 8));
        location.setTextIsSelectable(true);
        body.addView(location);
        progressView = new OperationProgressView(this);
        body.addView(progressView);
        commands = Ui.row(this);
        parent = button("上一级", () -> browse(path.subList(0, path.size() - 1)));
        upload = button("上传文件", this::chooseUpload);
        more = button("目录操作", this::directoryActions);
        for (Button control : List.of(parent, upload, more)) commands.addView(control, weighted());
        body.addView(commands);

        list = new ListView(this);
        list.setContentDescription("远程文件列表");
        adapter = new BaseAdapter() {
            @Override public int getCount() { return entries.size(); }
            @Override public RemoteStorage.Entry getItem(int position) { return entries.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View view, ViewGroup parent) {
                RemoteRow row = view instanceof RemoteRow existing ? existing : new RemoteRow();
                row.bind(getItem(position));
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((container, row, index, id) -> open(entries.get(index)));
        list.setOnItemLongClickListener((container, row, index, id) -> {
            RemoteStorage.Entry entry = entries.get(index);
            if (entry.directory()) return false;
            open(entry);
            return true;
        });
        body.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        Ui.install(this, body);
        SharedPreferences settings = getPreferences(MODE_PRIVATE);
        showProfile(new Profile(settings.getString("name", ""), settings.getString("endpoint", ""),
                settings.getString("account", ""), settings.getString("fingerprint", "")));
        MainActivity.watch(endpoint, this::updateForm);
        restoreDownload(state);
        restoreUpload(state);
        restoreKeyPicker(state);
        String requested=getIntent().getStringExtra("bookmarkProfile");
        if(requested!=null){
            Profile selected=readProfiles().stream().filter(p->p.id().equals(requested)).findFirst().orElse(null);
            if(selected==null){Tasks.toast(this,"此书签对应的服务器已移除，请重新保存连接和书签组");finish();return;}
            if(state==null)showProfile(selected);
        }
        onPaletteChanged();
        refresh();
    }

    private void addField(LinearLayout section, View field) {
        LinearLayout.LayoutParams bounds = new LinearLayout.LayoutParams(-1, -2);
        int inset = Ui.dp(this, 10);
        bounds.setMargins(inset, 0, inset, Ui.dp(this, 8));
        section.addView(field, bounds);
    }

    private EditText input(String hintText) {
        EditText field = Ui.input(this, hintText);
        field.setSingleLine(true);
        field.setMinHeight(Ui.dp(this, 48));
        return field;
    }
    private Button button(String label, Runnable action) {
        Button value = new Button(this);
        value.setText(label);
        value.setMinimumHeight(Ui.dp(this, 48));
        value.setMinHeight(Ui.dp(this, 48));
        value.setStateListAnimator(null);
        value.setAllCaps(false);
        value.setLetterSpacing(0);
        value.setTextSize(14);
        value.setOnClickListener(v -> action.run());
        return value;
    }
    private LinearLayout.LayoutParams weighted() { return new LinearLayout.LayoutParams(0, -2, 1); }
    private boolean busy() { return !phase.isEmpty(); }

    @Override protected void onPaletteChanged() {
        int card = SettingsDesign.card();
        for (LinearLayout section : List.of(serverSection, credentialsSection)) {
            section.setBackground(Ui.material.card(this, card, SettingsDesign.radius(20)));
            section.setElevation(Ui.dp(this, !Ui.dark && Ui.material != ThemeMaterial.CLASSIC ? 1 : 0));
        }
        for (TextView label : List.of(serverLabel, credentialsLabel)) label.setTextColor(Ui.accentText(card));
        for (EditText field : List.of(serverName, endpoint, account, password, fingerprint)) SettingsDesign.styleField(field, true);
        for (Button button : List.of(profiles, protocol, authentication, connect, save, key, parent, upload, more, disconnect, cancelDownload)) {
            boolean primary = button == connect;
            int fill = primary ? Ui.TINT : SettingsDesign.card();
            button.setBackgroundTintList(null);
            button.setBackground(SettingsDesign.ripple(this, fill, SettingsDesign.radius(12)));
            button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                    new int[]{Ui.blend(fill, Ui.MUTED, .65f), primary ? Ui.accentText(fill) : Ui.TEXT}));
        }
        list.setDivider(new android.graphics.drawable.ColorDrawable(SettingsDesign.line()));
        list.setDividerHeight(Ui.dp(this, 1));
        list.setSelector(SettingsDesign.ripple(this, android.graphics.Color.TRANSPARENT, SettingsDesign.radius(10)));
        adapter.notifyDataSetChanged();
    }

    private final class RemoteRow extends LinearLayout {
        private final ImageView icon;
        private final TextView name, detail;
        private final FileIconTheme.Binding art;

        RemoteRow() {
            super(RemoteStorageActivity.this);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(Ui.dp(getContext(), 56));
            int inset = Ui.dp(getContext(), 12);
            setPadding(inset, Ui.dp(getContext(), 7), inset, Ui.dp(getContext(), 7));
            icon = new ImageView(getContext());
            icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            art = new FileIconTheme.Binding(icon, new android.graphics.drawable.GradientDrawable(), 6, 8);
            addView(icon, new LayoutParams(Ui.dp(getContext(), 34), Ui.dp(getContext(), 34)));
            LinearLayout labels = Ui.column(getContext());
            LayoutParams bounds = new LayoutParams(0, -2, 1);
            bounds.setMarginStart(inset);
            addView(labels, bounds);
            name = Ui.single(getContext(), "", 15, Ui.TEXT);
            detail = Ui.text(getContext(), "", 12, Ui.MUTED);
            labels.addView(name);
            labels.addView(detail);
        }

        void bind(RemoteStorage.Entry entry) {
            art.bind(FileIconTheme.kind(entry.name(), entry.directory()), false);
            name.setText(entry.name());
            name.setTextColor(Ui.TEXT);
            FileIconTheme.nameWeight(name, entry.directory());
            detail.setTextColor(Ui.MUTED);
            detail.setText(entry.directory() ? "文件夹" : entry.size() >= 0 ? FileStore.size(entry.size()) : "");
            detail.setVisibility(detail.length() == 0 ? GONE : VISIBLE);
        }
    }

    private void chooseProtocol() {
        String previous = formScheme(endpoint.getText().toString().trim());
        MaterialDialogs.builder(this).setTitle("选择连接协议")
                .setSingleChoiceItems(PROTOCOLS.toArray(new String[0]), SCHEMES.indexOf(previous), (dialog, index) -> {
                    dialog.dismiss();
                    switchProtocol(SCHEMES.get(index), false);
                }).setNegativeButton("取消", null).show();
    }

    private String formScheme(String address) {
        int delimiter = address.indexOf("://");
        return delimiter < 0 ? selectedScheme : RemoteStorage.connectionScheme(address.substring(0, delimiter));
    }

    private void switchProtocol(String chosen, boolean keepPort) {
        String address = endpoint.getText().toString().trim();
        int delimiter = address.indexOf("://");
        String previous = formScheme(address);
        String rest = delimiter < 0 ? address : address.substring(delimiter + 3);
        if (!chosen.equals(previous)) {
            privateKey = null;
            usePrivateKey = false;
            fingerprint.setText("");
            password.setText("");
            if (!keepPort && !rest.isEmpty()) {
                try {
                    URI old = RemoteStorage.endpoint(previous + "://" + rest);
                    int previousDefault = switch (previous) {
                        case "ftp" -> 21;
                        case "sftp" -> 22;
                        case "https" -> 443;
                        case "smb" -> 445;
                        default -> -1;
                    };
                    if (old.getPort() == previousDefault) rest = old.getHost() + old.getRawPath();
                } catch (IOException incompleteAddress) { /* Keep the text so the user can finish editing. */ }
            }
        }
        selectedScheme = chosen;
        endpoint.setText(getString(R.string.server_address, chosen, rest));
        endpoint.setSelection(endpoint.length());
    }

    private void updateForm() {
        String address = endpoint.getText().toString().trim();
        String scheme = formScheme(address);
        int index = SCHEMES.indexOf(scheme);
        if (index >= 0) selectedScheme = scheme;
        protocol.setText(index < 0 ? "协议 · 请选择" : "协议 · " + PROTOCOLS.get(index));
        boolean sftp = scheme.equals("sftp");
        fingerprint.setVisibility(sftp ? View.VISIBLE : View.GONE);
        authentication.setVisibility(sftp ? View.VISIBLE : View.GONE);
        authentication.setText(usePrivateKey ? "登录方式 · SSH 私钥" : "登录方式 · 密码");
        key.setVisibility(sftp && usePrivateKey ? View.VISIBLE : View.GONE);
        key.setText(privateKey == null ? "选择 SSH 私钥文件" : "已选择 SSH 私钥 · 更换");
        password.setHint(sftp && usePrivateKey ? "私钥口令（可选）" : "密码");
        hint.setText(scheme.equals("ftp") ? "FTP 默认端口 21，使用被动模式。可填 ftp://服务器地址:端口/目录。FTP 以明文传输。"
                : sftp ? "SSH 文件连接默认使用 22 端口。可填服务器地址或 ssh://服务器地址:端口/目录。密码登录不需要私钥。"
                : scheme.equals("smb") ? "SMB 示例：smb://服务器/共享名。域账号可用「域\\用户名」。"
                : "请输入 HTTPS WebDAV 服务地址，包括共享目录路径。");
    }

    private void refresh() {
        boolean connected = remote != null;
        boolean busy = busy();
        boolean uploadWaiting = pendingUpload != null && !pendingUpload.documents().isEmpty();
        boolean waiting = !connected && (uploadWaiting || pendingDownload != null && pendingDownload.destination() != null);
        cancelDownload.setText(uploadWaiting ? "放弃待上传文件" : "放弃待下载文件");
        downloadNotice.setVisibility(waiting ? View.VISIBLE : View.GONE);
        cancelDownload.setVisibility(waiting ? View.VISIBLE : View.GONE);
        cancelDownload.setEnabled(!busy);
        if (uploadWaiting) downloadNotice.setText(getString(R.string.remote_upload_pending, pendingUpload.documents().size(), String.join("/", pendingUpload.folder())));
        else if (waiting) downloadNotice.setText(getString(R.string.remote_download_pending, pendingDownload.file().entry().name()));
        connect.setText(getIntent().hasExtra("bookmarkProfile")?"连接并恢复双窗":waiting ? "连接并继续" : "连接");
        formScroll.setVisibility(connected ? View.GONE : View.VISIBLE);
        formActions.setVisibility(connected ? View.GONE : View.VISIBLE);
        commands.setVisibility(connected ? View.VISIBLE : View.GONE);
        list.setVisibility(connected ? View.VISIBLE : View.GONE);
        location.setVisibility(connected || busy ? View.VISIBLE : View.GONE);
        disconnect.setVisibility(connected || busy ? View.VISIBLE : View.GONE);
        disconnect.setText(!busy ? "断开" : connected ? "停止并断开" : "取消连接");
        if (connected) {
            String folder = "/" + String.join("/", path);
            location.setText(getString(R.string.remote_location, activeProfile.name(), folder,
                    busy ? getString(R.string.remote_phase, phase) : entries.isEmpty() ? getString(R.string.remote_empty) : ""));
        } else location.setText(phase);
        parent.setEnabled(connected && !busy && !path.isEmpty());
        upload.setEnabled(connected && !busy);
        more.setEnabled(connected && !busy);
        list.setEnabled(!busy);
        for (View view : List.of(serverName, protocol, endpoint, account, authentication, password, fingerprint, key, profiles, save, connect)) {
            view.setEnabled(!busy);
        }
        updateForm();
    }

    private void setEntries(List<RemoteStorage.Entry> result) {
        entries = result;
        adapter.notifyDataSetChanged();
    }
    private Profile readForm() throws IOException {
        String inputAddress = endpoint.getText().toString().trim();
        if (inputAddress.isEmpty()) throw new IOException("请输入服务器地址");
        URI address = RemoteStorage.endpoint(inputAddress.contains("://") ? inputAddress : selectedScheme + "://" + inputAddress);
        String scheme = address.getScheme().toLowerCase(Locale.ROOT);
        if (!SCHEMES.contains(scheme)) throw new IOException("请选择 FTP、SSH（SFTP）、HTTPS WebDAV 或 SMB 地址");
        String user = account.getText().toString().trim();
        String pin = scheme.equals("sftp") ? fingerprint.getText().toString().trim().replaceFirst("=$", "") : "";
        if ((scheme.equals("sftp") || scheme.equals("ftp")) && user.isEmpty())
            throw new IOException(scheme.equals("sftp") ? "请填写 SSH 用户名" : "请填写 FTP 用户名");
        if (!pin.isEmpty() && !pin.matches("SHA256:[A-Za-z0-9+/]{43}")) throw new IOException("SFTP 主机指纹格式不正确");
        String name = serverName.getText().toString().trim();
        return new Profile(name.isEmpty() ? address.getHost() : name, address.toASCIIString(), user, pin);
    }
    private void showProfile(Profile profile) {
        selectedScheme = "sftp";
        privateKey = null;
        usePrivateKey = false;
        password.setText("");
        serverName.setText(profile.name());
        endpoint.setText(profile.address());
        account.setText(profile.user());
        fingerprint.setText(profile.fingerprint());
        updateForm();
    }
    private List<Profile> readProfiles() {
        List<Profile> values = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(getPreferences(MODE_PRIVATE).getString("servers", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item != null && !item.optString("address").isBlank())
                    values.add(new Profile(item.optString("name"), item.optString("address"),
                            item.optString("user"), item.optString("fingerprint")));
            }
        } catch (org.json.JSONException ignored) { }
        return values;
    }
    private void writeProfiles(List<Profile> values) {
        JSONArray array = new JSONArray();
        for (Profile profile : values) {
            try {
                array.put(new JSONObject().put("name", profile.name()).put("address", profile.address())
                        .put("user", profile.user()).put("fingerprint", profile.fingerprint()));
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        getPreferences(MODE_PRIVATE).edit().putString("servers", array.toString()).apply();
    }
    private static boolean sameServer(Profile a, Profile b) {
        return a.address().equals(b.address()) && a.user().equals(b.user());
    }
    private void saveProfile(Profile profile) {
        List<Profile> values = readProfiles();
        int existing = -1;
        for (int i = 0; i < values.size(); i++) if (sameServer(values.get(i), profile)) { existing = i; break; }
        if (existing >= 0) values.set(existing, profile); else values.add(0, profile);
        writeProfiles(values);
    }
    private void saveCurrentProfile() {
        try {
            Profile profile = readForm();
            saveProfile(profile);
            remember(profile);
            Tasks.toast(this, "服务器已保存");
        } catch (IOException error) { Tasks.showError(this, error); }
    }
    private void chooseProfile() {
        List<Profile> values = readProfiles();
        if (values.isEmpty()) { Tasks.toast(this, "填写地址后点按「保存服务器」"); return; }
        String[] names = values.stream().map(value -> value.name() + "\n" + value.address()
                + (value.user().isEmpty() ? "" : " · " + value.user())).toArray(String[]::new);
        MaterialDialogs.builder(this).setTitle("已保存的服务器")
                .setItems(names, (d, at) -> showProfile(values.get(at)))
                .setNeutralButton("移除记录", (d, w) -> MaterialDialogs.builder(this).setTitle("选择要移除的服务器记录")
                        .setItems(names, (dialog, at) -> {
                            values.remove(at);
                            writeProfiles(values);
                            Tasks.toast(this, "服务器记录已移除");
                        }).setNegativeButton("取消", null).show())
                .setNegativeButton("关闭", null).show();
    }
    private void chooseAuthentication() {
        MaterialDialogs.builder(this).setTitle("SSH 登录方式")
                .setSingleChoiceItems(new String[]{"账号密码", "SSH 私钥"}, usePrivateKey ? 1 : 0, (dialog, at) -> {
                    dialog.dismiss();
                    boolean next = at == 1;
                    if (next == usePrivateKey) return;
                    usePrivateKey = next;
                    privateKey = null;
                    password.setText("");
                    updateForm();
                }).setNegativeButton("取消", null).show();
    }
    private void launchKeyPicker() {
        if (remote != null || busy() || !usePrivateKey || choosingPrivateKey
                || !formScheme(endpoint.getText().toString().trim()).equals("sftp")) return;
        choosingPrivateKey = true;
        if (!openPicker(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), KEY)) choosingPrivateKey = false;
    }
    private void remember(Profile profile) {
        getPreferences(MODE_PRIVATE).edit().putString("name", profile.name()).putString("endpoint", profile.address())
                .putString("account", profile.user()).putString("fingerprint", profile.fingerprint()).apply();
    }
    private void connect() {
        if (busy() || remote != null) return;
        try {
            Profile profile = readForm();
            Profile origin = pendingUpload != null ? pendingUpload.profile() : pendingDownload == null ? null : pendingDownload.profile();
            String requested=getIntent().getStringExtra("bookmarkProfile");
            if(requested!=null&&!requested.equals(profile.id()))throw new IOException("请使用书签组中保存的服务器和账号");
            if (origin != null) {
                if (!sameServer(origin, profile) || !origin.fingerprint().equals(profile.fingerprint()))
                    throw new IOException("请使用原服务器地址、账号和主机指纹，或先放弃待传输文件");
            }
            boolean needsKey = profile.address().startsWith("sftp://") && usePrivateKey;
            if (needsKey && privateKey == null) throw new IOException("请先选择 SSH 私钥文件，或切换到账号密码登录");
            Uri identity = needsKey ? privateKey : null;
            connect(new Connection(profile, password.getText().toString(), identity));
        } catch (IOException error) { Tasks.showError(this, error); }
    }
    private void connect(Connection login) {
        int attempt = ++generation;
        List<String> initialFolder = pendingUpload == null ? List.of() : pendingUpload.folder();
        ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(endpoint.getWindowToken(), 0);
        phase = "正在连接…";
        refresh();
        work = Tasks.SHELL.submit(() -> {
            RemoteStorage connected = null;
            byte[] keyBytes = null;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 37 && getApplicationInfo().targetSdkVersion >= 37
                        && checkSelfPermission(android.Manifest.permission.ACCESS_LOCAL_NETWORK) != android.content.pm.PackageManager.PERMISSION_GRANTED
                        && NetworkScope.requiresLan(RemoteStorage.endpoint(login.profile().address()).getHost())) {
                    runOnUiThread(() -> {
                        if (!current(attempt)) return;
                        pendingLan = login;
                        phase = "等待局域网访问授权…";
                        refresh();
                        try { requestPermissions(new String[]{android.Manifest.permission.ACCESS_LOCAL_NETWORK}, REQUEST_LAN); }
                        catch (RuntimeException error) { pendingLan = null; failed(attempt, error); }
                    });
                    return;
                }
                if (login.key() != null) {
                    try (InputStream input = getContentResolver().openInputStream(login.key())) {
                        if (input == null) throw new IOException("无法读取 SSH 私钥");
                        keyBytes = FileStore.readBytes(input, MAX_KEY_BYTES + 1);
                    }
                    if (keyBytes.length == 0 || keyBytes.length > MAX_KEY_BYTES) throw new IOException("SSH 私钥文件为空或超过 1 MiB");
                }
                Profile profile = login.profile();
                connected = RemoteStorage.connect(profile.address(), profile.user(), login.secret(), profile.fingerprint(), keyBytes);
                Tasks.Progress.check();
                List<RemoteStorage.Entry> initial = connected.list(initialFolder);
                RemoteStorage ready = connected;
                runOnUiThread(() -> {
                    if (!current(attempt)) { Tasks.CONTROL.execute(() -> close(ready)); return; }
                    remote = ready;
                    activeProfile = profile;
                    path = initialFolder;
                    setEntries(initial);
                    if (readProfiles().stream().anyMatch(saved -> sameServer(saved, profile))) saveProfile(profile);
                    remember(profile);
                    password.setText("");
                    if(getIntent().hasExtra("bookmarkProfile")){
                        try{returnPane(false);}catch(IOException e){Tasks.showError(this,e);}
                        return;
                    }
                    phase = "";
                    refresh();
                    resumeDownload();
                    resumeUpload();
                });
            } catch (RemoteStorage.HostKeyRequired unknown) {
                close(connected);
                runOnUiThread(() -> confirmFingerprint(attempt, login, unknown.fingerprint));
            } catch (Exception error) {
                close(connected);
                runOnUiThread(() -> failed(attempt, error));
            } finally { if (keyBytes != null) Arrays.fill(keyBytes, (byte) 0); }
        });
    }
    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code != REQUEST_LAN) return;
        Connection resume = pendingLan;
        if (resume == null || isFinishing() || isDestroyed()) return;
        pendingLan = null;
        finishWork(); refresh();
        if (grants.length != 0 && grants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            connect(resume);
        } else {
            MaterialDialogs.builder(this).setTitle("未获得局域网访问权限")
                    .setMessage("连接本地 NAS 或其他局域网设备需要此权限。公网服务器仍可正常连接。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("打开设置", (dialog, which) -> startActivity(new Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))))
                    .show();
        }
    }
    private boolean current(int attempt) { return attempt == generation && !isFinishing() && !isDestroyed(); }
    private void confirmFingerprint(int attempt, Connection login, String observed) {
        if (!current(attempt)) return;
        phase = "";
        refresh();
        Profile profile = login.profile();
        MaterialDialogs.builder(this).setTitle("核对 SSH 主机指纹")
                .setMessage(profile.address() + "\n\n" + observed
                        + "\n\n请与云服务器控制台或管理员提供的主机指纹比较。一致后再继续连接。")
                .setNegativeButton("取消", null).setPositiveButton("指纹一致，连接", (d, w) -> {
                    if (!current(attempt) || busy()) return;
                    fingerprint.setText(observed);
                    connect(new Connection(new Profile(profile.name(), profile.address(), profile.user(), observed),
                            login.secret(), login.key()));
                }).show();
    }

    private <T> void perform(String label, boolean showProgress, Tasks.Job<T> job, Tasks.Done<T> done) {
        if (busy() || remote == null) return;
        int attempt = generation;
        phase = label;
        Tasks.Progress meter = showProgress ? new Tasks.Progress() : null;
        transfer = meter;
        if (meter != null) {
            progressView.bind(meter, () -> Tasks.CONTROL.execute(meter::abortActive));
        }
        refresh();
        work = Tasks.SHELL.submit(() -> {
            try {
                T result = meter == null ? job.run() : meter.run(() ->
                        TransferLog.network(getApplicationContext(), label.contains("上传") ? "上传" : "下载", job));
                runOnUiThread(() -> {
                    if (!current(attempt)) return;
                    finishWork();
                    done.accept(result);
                    refresh();
                });
            } catch (Exception error) { runOnUiThread(() -> failed(attempt, error)); }
        });
    }
    private void finishWork() {
        phase = "";
        downloading = false;
        transfer = null;
        progressView.clear();
    }
    private void failed(int attempt, Exception error) {
        if (!current(attempt)) return;
        boolean cancelled = transfer != null && transfer.cancelled.get();
        String logId = transfer == null ? "" : transfer.logId;
        boolean reconnect = remote != null && remote.reconnectRequired();
        finishWork();
        if (reconnect) disconnect();
        else refresh();
        if (cancelled || error instanceof Tasks.CancelledException) {
            if (error instanceof RemoteStorage.InterruptedUpload) {
                var dialog = MaterialDialogs.builder(this).setTitle("已停止上传").setMessage(error.getMessage())
                        .setPositiveButton("确定", null);
                TransferLogActivity.addLink(this, dialog, logId);
                dialog.show();
            } else {
                String message = error instanceof RemoteDownload.RetainedDestination
                        ? "已停止传输，已保留目标文件" : "已停止传输";
                Tasks.toast(this, reconnect ? message + "，请重新连接服务器" : message);
            }
            if (remote != null) browse(path);
        } else if (error instanceof javax.net.ssl.SSLException) {
            Tasks.showError(this, new IOException("HTTPS 连接验证失败，请检查域名和服务器证书", error), logId);
        } else if (error instanceof RemoteStorage.SshServiceDetected) {
            MaterialDialogs.builder(this).setTitle("检测到 SSH 服务").setMessage(error.getMessage())
                    .setNegativeButton("关闭", null).setPositiveButton("切换到 SSH", (d, w) -> switchProtocol("sftp", true)).show();
        } else if (error instanceof jcifs.smb.SmbException
                && Objects.toString(error.getMessage(), "").contains("Signature validation failed")) {
            Tasks.showError(this, new IOException("SMB 会话签名验证失败，请检查服务器的 SMB2/SMB3 和签名配置", error), logId);
        } else Tasks.showError(this, error, logId);
    }
    private void browse(List<String> requested) {
        if (busy() || remote == null) return;
        List<String> destination = List.copyOf(requested);
        RemoteStorage client = remote;
        perform("正在读取目录…", false, () -> client.list(destination), result -> {
            boolean changed = !path.equals(destination);
            path = destination;
            setEntries(result);
            if (changed) list.setSelection(0);
        });
    }
    private void directoryActions() {
        String[] options=getCallingActivity()==null?new String[]{"刷新目录","新建文件夹"}:
                new String[]{"刷新目录","新建文件夹","在主界面左窗打开","在主界面右窗打开"};
        MaterialDialogs.builder(this).setTitle("目录操作").setItems(options, (d, at) -> {
            if (at == 0) browse(path);
            else if(at==1) changeName("新建文件夹", "", true);
            else if(remote!=null&&!busy())try{
                returnPane(at==3);
            }catch(IOException e){Tasks.showError(this,e);}
        }).show();
    }
    private void open(RemoteStorage.Entry entry) {
        if (busy() || remote == null) return;
        try {
            RemoteFile selected = new RemoteFile(RemoteStorage.child(path, entry.name()), entry);
            if (entry.directory()) { browse(selected.path()); return; }
            MaterialDialogs.builder(this).setTitle(entry.name())
                    .setItems(new String[]{"下载到设备", "重命名", "删除文件"}, (d, at) -> {
                        if (at == 0) download(selected);
                        else if (at == 1) changeName("重命名文件", entry.name(), false);
                        else confirmDelete(selected);
                    }).setNegativeButton("关闭", null).show();
        } catch (IOException error) { Tasks.showError(this, error); }
    }
    private void changeName(String title, String old, boolean directory) {
        EditText input = input("名称");
        input.setText(old);
        AlertDialog dialog = MaterialDialogs.builder(this).setTitle(title).setView(input)
                .setPositiveButton("确定", null).setNegativeButton("取消", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = input.getText().toString();
            try {
                List<String> target = RemoteStorage.child(path, value);
                List<String> source = directory ? null : RemoteStorage.child(path, old);
                dialog.dismiss();
                if (source != null && source.equals(target)) return;
                RemoteStorage client = remote;
                perform(directory ? "正在新建目录…" : "正在重命名…", false, () -> {
                    if (directory) client.mkdir(target); else client.renameFile(source, target);
                    return null;
                }, ignored -> changed(directory ? "文件夹已创建" : "已重命名"));
            } catch (IOException invalid) { input.setError(invalid.getMessage()); }
        });
    }
    private void confirmDelete(RemoteFile selected) {
        MaterialDialogs.builder(this).setTitle("删除服务器文件？").setMessage(selected.entry().name())
                .setNegativeButton("取消", null).setPositiveButton("删除", (d, w) -> {
                    RemoteStorage client = remote;
                    perform("正在删除…", false, () -> { client.deleteFile(selected.path()); return null; },
                            ignored -> changed("文件已删除"));
                }).show();
    }
    private void changed(String message) {
        Tasks.toast(this, message);
        browse(path);
    }
    private void download(RemoteFile selected) {
        pendingDownload = new DownloadRequest(activeProfile, usePrivateKey, selected, null);
        String name = selected.entry().name();
        int dot = name.lastIndexOf('.');
        String mime = dot < 0 ? null : MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        if (!openPicker(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime == null ? "application/octet-stream" : mime).putExtra(Intent.EXTRA_TITLE, name), DOWNLOAD)) {
            pendingDownload = null;
        }
    }
    private boolean openPicker(Intent intent, int request) {
        try { startActivityForResult(intent, request); return true; }
        catch (RuntimeException error) { Tasks.showError(this, error); return false; }
    }
    private void returnPane(boolean right)throws IOException{
        var profile=activeProfile;
        Uri mount=RemoteMount.attach(remote,profile.name(),path,profile.id());
        saveProfile(profile);remote=null;
        setResult(RESULT_OK,new Intent().setData(mount).putExtra("right",right));finish();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == DOWNLOAD) {
            DownloadRequest requested = pendingDownload;
            if (requested == null) return;
            Uri destination = result == RESULT_OK && data != null ? data.getData() : null;
            pendingDownload = destination == null ? null
                    : new DownloadRequest(requested.profile(), requested.keyLogin(), requested.file(), destination);
            refresh();
            resumeDownload();
            return;
        }
        if (request == KEY) {
            boolean awaitingResult = choosingPrivateKey;
            choosingPrivateKey = false;
            Uri document = result == RESULT_OK && data != null ? data.getData() : null;
            if (awaitingResult && remote == null && !busy() && usePrivateKey
                    && formScheme(endpoint.getText().toString().trim()).equals("sftp")
                    && document != null && "content".equals(document.getScheme())) {
                privateKey = document;
                password.setText("");
                updateForm();
            }
            return;
        }
        if (request == UPLOAD && pendingUpload != null) {
            if (result == RESULT_OK && data != null) uploadResult(data);
            else { pendingUpload = null; refresh(); }
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (choosingPrivateKey) {
            Bundle picker = new Bundle();
            picker.putString("server", serverName.getText().toString());
            String address = endpoint.getText().toString();
            // The connection form rejects addresses with embedded credentials or query tokens.
            int delimiter = address.indexOf("://");
            int authorityStart = delimiter < 0 ? 0 : delimiter + 3;
            int pathStart = address.indexOf('/', authorityStart);
            String authority = pathStart < 0 ? address.substring(authorityStart) : address.substring(authorityStart, pathStart);
            if (authority.indexOf('@') < 0 && address.indexOf('?') < 0 && address.indexOf('#') < 0)
                picker.putString("address", address);
            picker.putString("user", account.getText().toString());
            picker.putString("fingerprint", fingerprint.getText().toString());
            state.putBundle("remoteKeyPicker", picker);
        }
        if (pendingUpload != null) {
            Bundle saved = transferState(pendingUpload.profile(), pendingUpload.keyLogin());
            saved.putStringArrayList("folder", new ArrayList<>(pendingUpload.folder()));
            saved.putParcelableArrayList("documents", new ArrayList<>(pendingUpload.documents()));
            state.putBundle("remoteUpload", saved);
        }
        DownloadRequest request = pendingDownload;
        if (request == null) return;
        Bundle download = transferState(request.profile(), request.keyLogin());
        download.putStringArrayList("path", new ArrayList<>(request.file().path()));
        download.putLong("size", request.file().entry().size());
        if (request.destination() != null) download.putString("destination", request.destination().toString());
        state.putBundle("remoteDownload", download);
    }

    private static Bundle transferState(Profile profile, boolean keyLogin) {
        Bundle state = new Bundle();
        state.putString("server", profile.name());
        state.putString("address", profile.address());
        state.putString("user", profile.user());
        state.putString("fingerprint", profile.fingerprint());
        state.putBoolean("keyLogin", keyLogin);
        return state;
    }
    private static Profile transferProfile(Bundle state) {
        return new Profile(state.getString("server", ""), state.getString("address", ""),
                state.getString("user", ""), state.getString("fingerprint", ""));
    }
    private void restoreUpload(Bundle state) {
        Bundle saved = state == null ? null : state.getBundle("remoteUpload");
        if (saved == null) return;
        List<String> folder = saved.getStringArrayList("folder");
        List<Uri> documents = saved.getParcelableArrayList("documents");
        if (folder == null || documents == null) return;
        Profile profile = transferProfile(saved);
        pendingUpload = new UploadRequest(profile, saved.getBoolean("keyLogin"), List.copyOf(folder), List.copyOf(documents));
        showProfile(profile);
        usePrivateKey = pendingUpload.keyLogin();
    }
    private void restoreKeyPicker(Bundle state) {
        Bundle picker = state == null ? null : state.getBundle("remoteKeyPicker");
        if (picker == null) return;
        showProfile(new Profile(picker.getString("server", ""), picker.getString("address", ""),
                picker.getString("user", ""), picker.getString("fingerprint", "")));
        choosingPrivateKey = true;
        usePrivateKey = true;
        updateForm();
    }

    private void restoreDownload(Bundle state) {
        Bundle download = state == null ? null : state.getBundle("remoteDownload");
        if (download == null) return;
        List<String> source = download.getStringArrayList("path");
        String address = download.getString("address");
        if (address == null || source == null || source.isEmpty()) return;
        Profile profile = transferProfile(download);
        String destination = download.getString("destination");
        long size = download.getLong("size", -1);
        pendingDownload = new DownloadRequest(profile, download.getBoolean("keyLogin"),
                new RemoteFile(List.copyOf(source), new RemoteStorage.Entry(source.get(source.size() - 1), false, size)),
                destination == null ? null : Uri.parse(destination));
        showProfile(profile);
        usePrivateKey = pendingDownload.keyLogin();
    }

    private void resumeDownload() {
        DownloadRequest request = pendingDownload;
        if (request == null || request.destination() == null || remote == null || busy()) return;
        pendingDownload = null;
        downloadResult(request.file(), request.destination());
    }

    private void discardDownload(boolean reportError) {
        DownloadRequest request = pendingDownload;
        pendingDownload = null;
        if (reportError) refresh();
        if (reportError && request != null && request.destination() != null)
            Tasks.toast(this, "已放弃下载，预留文件仍在保存位置");
    }
    private void chooseUpload() {
        if (busy() || remote == null) return;
        pendingUpload = new UploadRequest(activeProfile, usePrivateKey, List.copyOf(path), List.of());
        if (!openPicker(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true).setType("*/*"), UPLOAD)) pendingUpload = null;
    }
    private void uploadResult(Intent data) {
        Set<Uri> documents = new LinkedHashSet<>();
        if (data.getData() != null) documents.add(data.getData());
        if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) {
            Uri uri = data.getClipData().getItemAt(i).getUri();
            if (uri != null) documents.add(uri);
        }
        UploadRequest request = pendingUpload;
        pendingUpload = documents.isEmpty() ? null : new UploadRequest(request.profile(), request.keyLogin(),
                request.folder(), List.copyOf(documents));
        refresh();
        resumeUpload();
    }
    private void resumeUpload() {
        UploadRequest request = pendingUpload;
        if (request == null || request.documents().isEmpty() || remote == null || busy()) return;
        if (!sameServer(request.profile(), activeProfile) || !request.profile().fingerprint().equals(activeProfile.fingerprint())) return;
        pendingUpload = null;
        RemoteStorage client = remote;
        List<String> folder = request.folder();
        perform("正在上传文件…", true, () -> {
            List<LocalFile> sources = new ArrayList<>();
            for (Uri uri : request.documents()) { Tasks.Progress.check(); sources.add(localFile(uri)); }
            long total = 0;
            for (LocalFile file : sources) total = ArchiveOps.addSize(total, file.size());
            Tasks.Progress.budget("上传传输", total);
            int sent = 0;
            try {
                for (LocalFile file : sources) {
                    TransferLog.networkFile(file.name(), sent, sources.size());
                    TransferLog.stage("读取上传来源");
                    Tasks.Progress.step(file.name());
                    try (InputStream in = getContentResolver().openInputStream(file.uri())) {
                        if (in == null) throw new IOException("无法读取 " + file.name());
                        TransferLog.stage("上传文件");
                        client.upload(RemoteStorage.child(folder, file.name()), in, file.size());
                    }
                    sent++;
                }
                return sent;
            } catch (Exception error) {
                if (sent == 0 || error instanceof Tasks.CancelledException || error instanceof RemoteStorage.InterruptedUpload)
                    throw error;
                throw new IOException("已上传 " + sent + " 项，其余未完成：" + error.getMessage(), error);
            }
        }, sent -> changed("已上传 " + sent + " 项"));
    }
    private void downloadResult(RemoteFile selected, Uri document) {
        RemoteStorage client = remote;
        downloading = true;
        perform("正在下载文件…", true, () -> {
            TransferLog.networkFile(selected.entry().name(), 0, 1);
            TransferLog.stage("下载文件");
            RemoteDownload.receive(getApplicationContext(), client, selected.path(), selected.entry(), document);
            return true;
        }, done -> Tasks.toast(this, "下载完成"));
    }
    private LocalFile localFile(Uri uri) throws IOException {
        try (var row = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (row != null && row.moveToFirst()) {
                int name = row.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int size = row.getColumnIndex(OpenableColumns.SIZE);
                if (name >= 0 && !row.isNull(name))
                    return new LocalFile(uri, RemoteStorage.component(row.getString(name)),
                            size >= 0 && !row.isNull(size) ? Math.max(-1L, row.getLong(size)) : -1);
            }
            throw new IOException("无法读取待上传文件的名称");
        }
    }

    private void disconnect() {
        generation++;
        pendingLan = null;
        if (transfer != null) {
            Tasks.Progress meter = transfer;
            if (meter.cancelled.compareAndSet(false, true)) Tasks.CONTROL.execute(meter::abortActive);
        }
        // Let the download job enter its cleanup path even if disconnect happens before it starts.
        if (work != null && !downloading) work.cancel(true);
        RemoteStorage previous = remote;
        remote = null;
        activeProfile = null;
        path = List.of();
        finishWork();
        setEntries(List.of());
        if (previous != null) Tasks.CONTROL.execute(() -> close(previous));
        refresh();
    }
    private static void close(RemoteStorage client) {
        if (client != null) try { client.close(); } catch (Exception ignored) { }
    }
    @Override protected void handleBack() {
        if (remote != null && !busy() && !path.isEmpty()) browse(path.subList(0, path.size() - 1));
        else finish();
    }
    @Override protected void onDestroy() {
        if (isFinishing()) discardDownload(false);
        disconnect();
        super.onDestroy();
    }
}
