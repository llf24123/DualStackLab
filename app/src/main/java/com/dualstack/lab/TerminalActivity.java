package com.dualstack.lab;

import android.app.AlertDialog;
import android.content.*;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.*;
import android.view.*;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

public class TerminalActivity extends LabActivity {
    private TerminalView terminal;
    private TerminalSession session;
    private ExecutableFile.Prepared prepared;
    private File pidFile;
    private TerminalOutput outputLog;
    private TextView loading;
    private String cwd, arguments = "", introduction = "";
    private boolean useRoot, pipe, preparing, disposed, ctrl, alt, stopped;
    private float terminalTextSize;
    private TextView controlKey, altKey;
    private LinearLayout body, firstKeys, secondKeys;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Callbacks callbacks = new Callbacks();
    private final ExecutorService control = Executors.newSingleThreadExecutor();
    private long lastBack;
    private TerminalState retained;
    private String sessionId,sessionTitle;
    private boolean handedOff;

    public static final class TerminalState extends ViewModel {
        TerminalSession session;
        ExecutableFile.Prepared prepared;
        File marker;
        TerminalOutput outputLog;
        String cwd, arguments;
        boolean root, pipe, stopped;
        @Override protected void onCleared() {
            if (session != null) {
                outputLog.discard();
                DetachedTerminal.releaseWhenFinished(session, prepared, marker);
            }
        }
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        TerminalSessions.Entry parked=TerminalSessions.take(getIntent().getStringExtra("terminal-session"));
        if(parked!=null)setIntent(new Intent(parked.intent));
        sessionId=parked!=null?parked.id:saved!=null?saved.getString("terminal-id",UUID.randomUUID().toString()):UUID.randomUUID().toString();
        sessionTitle=parked!=null?parked.title:saved!=null?saved.getString("terminal-title","终端"):getIntent().getBooleanExtra("interactive",false)?"Shell":"执行终端";
        if (FileManagerSettings.prefs(this).getBoolean("terminal-awake", false)) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        retained = new ViewModelProvider(this).get(TerminalState.class);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        cwd = getIntent().getStringExtra("cwd");
        if (cwd == null) cwd = getFilesDir().getAbsolutePath();
        useRoot = getIntent().getBooleanExtra("executionRoot", getIntent().getBooleanExtra("root", false));
        pipe = getIntent().getBooleanExtra("pipe", false);
        body = Ui.column(this);
        FrameLayout display = new FrameLayout(this);
        terminal = new TerminalView(this, null);
        terminal.setTerminalViewClient(callbacks);
        terminal.setOnCreateContextMenuListener((contextMenu, view, info) -> {
            contextMenu.add("终端菜单").setOnMenuItemClickListener(item -> { menu(); return true; });
        });
        terminalTextSize = savedTerminalTextSize();
        applyTerminalTextSize();
        terminal.setTypeface(Typeface.MONOSPACE);
        terminal.setBackgroundColor(Color.BLACK);
        terminal.setContentDescription("终端输入与输出");
        terminal.setFocusableInTouchMode(true);
        terminal.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(view, info);
                info.setContentDescription("终端输入与输出");
                info.setText(terminalText());
            }
        });
        display.addView(terminal, new FrameLayout.LayoutParams(-1, -1));
        loading = Ui.text(this, "读取执行文件…", 15, 0xffdddddd);
        loading.setTypeface(Typeface.MONOSPACE);
        loading.setPadding(Ui.dp(this, 4), Ui.dp(this, 8), 0, 0);
        display.addView(loading, new FrameLayout.LayoutParams(-1, -2));
        body.addView(display, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout first = Ui.row(this), second = Ui.row(this);
        firstKeys = first; secondKeys = second;
        key(first, "Esc", "终端 Esc", KeyEvent.KEYCODE_ESCAPE);
        key(first, "Tab", "终端 Tab", KeyEvent.KEYCODE_TAB);
        key(first, "PgUp", "终端 Page Up", KeyEvent.KEYCODE_PAGE_UP);
        key(first, "Home", "终端 Home", KeyEvent.KEYCODE_MOVE_HOME);
        key(first, "▲", "终端向上", KeyEvent.KEYCODE_DPAD_UP);
        key(first, "End", "终端 End", KeyEvent.KEYCODE_MOVE_END);
        ImageView menu = Ui.icon(this, R.drawable.ic_more, "终端菜单", 0xffdddddd, () -> menu());
        first.addView(menu, new LinearLayout.LayoutParams(0, -1, 1));
        controlKey = button(second, "Ctrl", "终端 Ctrl", () -> { ctrl = !ctrl; modifiers(); });
        altKey = button(second, "Alt", "终端 Alt", () -> { alt = !alt; modifiers(); });
        key(second, "PgDn", "终端 Page Down", KeyEvent.KEYCODE_PAGE_DOWN);
        key(second, "◀", "终端向左", KeyEvent.KEYCODE_DPAD_LEFT);
        key(second, "▼", "终端向下", KeyEvent.KEYCODE_DPAD_DOWN);
        key(second, "▶", "终端向右", KeyEvent.KEYCODE_DPAD_RIGHT);
        button(second, "IM", "终端输入法", this::showKeyboard);
        body.addView(keyScroll(first), new LinearLayout.LayoutParams(-1, keyHeight()));
        body.addView(keyScroll(second), new LinearLayout.LayoutParams(-1, keyHeight()));
        Ui.install(this, body);
        styleChrome();
        if(parked!=null){
            session=parked.session;prepared=parked.prepared;pidFile=parked.marker;outputLog=parked.outputLog;cwd=parked.cwd;arguments=parked.arguments;
            useRoot=parked.root;pipe=parked.pipe;stopped=parked.stopped;session.updateTerminalSessionClient(callbacks);terminal.attachSession(session);loading.setVisibility(View.GONE);
            if(!running())finished(session);
        } else if (retained.session != null) {
            session = retained.session; prepared = retained.prepared; pidFile = retained.marker;
            outputLog = retained.outputLog; cwd = retained.cwd; arguments = retained.arguments;
            useRoot = retained.root; pipe = retained.pipe; stopped = retained.stopped;
            retained.session = null; retained.prepared = null;
            session.updateTerminalSessionClient(callbacks);
            terminal.attachSession(session); loading.setVisibility(View.GONE);
            if (!running()) finished(session);
        } else if (saved == null && getIntent().getBooleanExtra("interactive", false)) runFile();
        else if (saved == null) prepare();
        else loading.setText("原会话已离开此页面，可返回目录；需要重新执行时请使用终端菜单。");
    }

    private TextView button(LinearLayout row, String text, String description, Runnable action) {
        TextView key = Ui.text(this, text, 14, 0xffdddddd);
        key.setSingleLine(true);
        key.setGravity(Gravity.CENTER); key.setContentDescription(description); key.setTooltipText(description);
        key.setClickable(true); key.setFocusable(false);
        key.setOnClickListener(view -> { terminal.stopTextSelectionMode(); action.run(); });
        row.addView(key, new LinearLayout.LayoutParams(0, -1, 1));
        return key;
    }
    private void key(LinearLayout row, String text, String description, int keyCode) {
        button(row, text, description, () -> {
            terminal.requestFocus();
            terminal.onKeyDown(keyCode, new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            terminal.onKeyUp(keyCode, new KeyEvent(KeyEvent.ACTION_UP, keyCode));
        });
    }
    private void modifiers() {
        int ink=ToolAppearance.classic()?0xffdddddd:Ui.TEXT, active=ToolAppearance.classic()?0xff72cdb7:Ui.ACCENT;
        controlKey.setTextColor(ctrl ? active : ink); controlKey.setSelected(ctrl);
        altKey.setTextColor(alt ? active : ink); altKey.setSelected(alt);
    }
    private void styleChrome() {
        boolean classic=ToolAppearance.classic();int ink=classic?0xffdddddd:Ui.TEXT;
        for(LinearLayout row:new LinearLayout[]{firstKeys,secondKeys}){
            if(classic)row.setBackgroundColor(Color.TRANSPARENT);else ThemeMaterial.paint(row,ThemeMaterial.Surface.FOOTER);
            for(int n=0;n<row.getChildCount();n++){
                View key=row.getChildAt(n);
                if(key instanceof TextView text){text.setTextColor(ink);key.setBackground(new android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(classic?0xff444444:Ui.rippleColor()),null,null));}
                else if(key instanceof ImageView image)image.setImageTintList(android.content.res.ColorStateList.valueOf(ink));
            }
        }
        modifiers();
        // The terminal renderer owns ANSI colours. Only the key strips and window chrome use the file-manager material.
        terminal.setBackgroundColor(Color.BLACK);
        body.setBackgroundColor(classic?Color.BLACK:Ui.SURFACE);
        if(classic)body.getChildAt(0).setBackgroundColor(Color.BLACK);else ThemeMaterial.paint(body.getChildAt(0),ThemeMaterial.Surface.HEADER);
        getWindow().setStatusBarColor(classic?Color.BLACK:Ui.INK);getWindow().setNavigationBarColor(classic?Color.BLACK:Ui.SURFACE);
        boolean lightNav=!classic&&!Ui.dark;getWindow().getDecorView().setSystemUiVisibility(lightNav?View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR:0);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 30 && getWindow().getInsetsController()!=null) getWindow().getInsetsController().setSystemBarsAppearance(lightNav?WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS:0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }
    @Override protected void onPaletteChanged() { if (altKey!=null)styleChrome(); }
    private int keyHeight() {
        return Ui.dp(this, 48);
    }
    private android.widget.HorizontalScrollView keyScroll(LinearLayout keys) {
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        keys.setMinimumWidth(Ui.dp(this, 7 * 48));
        scroll.addView(keys, new android.widget.FrameLayout.LayoutParams(Math.max(Ui.dp(this, 7 * 48), getResources().getDisplayMetrics().widthPixels), keyHeight()));
        return scroll;
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration configuration) {
        super.onConfigurationChanged(configuration);
        firstKeys.getLayoutParams().height = secondKeys.getLayoutParams().height = keyHeight();
        firstKeys.getLayoutParams().width = secondKeys.getLayoutParams().width = Math.max(Ui.dp(this, 7 * 48), getResources().getDisplayMetrics().widthPixels);
        firstKeys.requestLayout(); secondKeys.requestLayout();
    }
    private void showKeyboard() {
        terminal.requestFocus();
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT);
    }

    private void prepare() {
        preparing = true;
        boolean requestedRoot = useRoot;
        Tasks.run(this, () -> {
            if (requestedRoot) RootShell.capabilities();
            ExecutableFile.Prepared file = ExecutableFile.prepare(this, new FileStore(this).fromIntent(getIntent()),
                    getIntent().getBooleanExtra("forceScript", false));
            synchronized (this) {
                if (disposed) { file.close(); return null; }
                prepared = file;
            }
            return file;
        }, file -> {
            if (file == null) return;
            // ELF detection changes the input mode, never the caller's execution privilege.
            if (file.elf() != null) pipe = false;
            preparing = false; runFile();
        }, error -> {
            preparing = false;
            MaterialDialogs.builder(this).setTitle("无法执行")
                    .setMessage(error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage())
                    .setPositiveButton("确定", (dialog, which) -> finish()).setOnDismissListener(dialog -> {
                        if (!isFinishing()) finish();
                    }).show();
        });
    }
    private void runPreparedOrPrepare() {
        if (preparing || running()) return;
        if (prepared == null && !getIntent().getBooleanExtra("interactive", false)) prepare();
        else runFile();
    }
    private void runFile() {
        if (getIntent().getBooleanExtra("interactive", false)) { if (!running()) startSession("exec /system/bin/sh -i", ""); return; }
        if (preparing || running() || prepared == null) return;
        if (prepared.elf() != null && prepared.elf().needsRoot() && !useRoot) {
            startSession("printf '%s\\n' " + FileStore.quote("此 ELF 需要 ROOT 权限，请在执行设置中开启 ROOT") + "; exit 1", "");
            return;
        }
        String command = prepared.command(useRoot, pipe) + arguments;
        startSession(command, prepared.originalPath() + arguments);
    }
    private void startSession(String command, String displayCommand) {
        try {
            if (pidFile != null) Files.deleteIfExists(pidFile.toPath());
            pidFile = File.createTempFile("terminal-pid-", ".txt", getCacheDir());
            String wrapper = "echo $$ > " + FileStore.quote(pidFile.getAbsolutePath()) + "\n"
                    + "export TERM=xterm-256color COLORTERM=truecolor LANG=C.UTF-8\n"
                    + "cd " + FileStore.quote(cwd) + " || exit\n" + command;
            String launch = useRoot ? "exec " + RootShell.shellCommand(wrapper) : wrapper;
            Map<String, String> env = new LinkedHashMap<>(System.getenv());
            env.put("PATH", "/system/bin:/system/xbin:" + env.getOrDefault("PATH", ""));
            env.put("TERM", "xterm-256color"); env.put("COLORTERM", "truecolor"); env.put("LANG", "C.UTF-8");
            File home=new File(getFilesDir(),"terminal-home");if(!home.isDirectory()&&!home.mkdirs())throw new IOException("无法创建终端目录");
            env.put("HOME",home.getAbsolutePath());env.put("ENV",new File(home,".shrc").getAbsolutePath());env.put("HISTFILE",new File(home,".sh_history").getAbsolutePath());
            String[] environment = env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new);
            stopped = false;
            if (outputLog != null) outputLog.discard();
            outputLog = new TerminalOutput(getFilesDir());
            introduction = displayCommand.isEmpty() ? "" : "$ " + displayCommand + "\r\n";
            session = new TerminalSession("/system/bin/sh", getFilesDir().getAbsolutePath(),
                    new String[]{"/system/bin/sh", "-c", launch}, environment, 10000, callbacks);
            terminal.attachSession(session);
            loading.setVisibility(View.GONE); terminal.requestFocus();
        } catch (Exception error) {
            loading.setText(getString(R.string.terminal_start_error, error.getMessage())); loading.setVisibility(View.VISIBLE);
        }
    }
    private boolean running() { return session != null && session.isRunning(); }
    private void append(String text) {
        if (session != null && session.getEmulator() != null) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            session.getEmulator().append(bytes, bytes.length); terminal.onScreenUpdated();
        }
    }
    String terminalText() {
        return session == null || session.getEmulator() == null ? "" : session.getEmulator().getScreen().getTranscriptText();
    }
    TerminalView terminalView() { return terminal; }
    int terminalTextSize() { return Math.round(terminalTextSize); }
    private void applyTerminalTextSize() {
        applyTerminalTextSize(Float.NaN, Float.NaN);
    }
    private void applyTerminalTextSize(float focusX, float focusY) {
        float pixels = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                terminalTextSize, getResources().getDisplayMetrics());
        terminal.setTextSize(pixels, focusX, focusY);
    }
    private float savedTerminalTextSize() {
        var preferences = getSharedPreferences("terminal-appearance", 0);
        int rounded = preferences.getInt("textSize", 13);
        float exact = preferences.getFloat("pinchTextSize", rounded);
        // An explicit font size from Settings takes precedence over the last gesture.
        return Math.max(10f, Math.min(30f, Math.round(exact) == rounded ? exact : rounded));
    }
    private void saveTerminalTextSize() {
        getSharedPreferences("terminal-appearance", 0).edit()
                .putInt("textSize", Math.round(terminalTextSize)).putFloat("pinchTextSize", terminalTextSize).apply();
    }
    private void finished(TerminalSession finished) {
        if (disposed || finished != session) return;
        TerminalSessions.localizeFinished(finished,stopped);terminal.onScreenUpdated();
        if (outputLog != null && outputLog.file() == null) outputLog.save(terminalText());
    }
    private void stopSession() {
        TerminalSession current = session;
        if (current == null || !current.isRunning()) return;
        stopped = true;
        File marker = pidFile;
        boolean root = useRoot;
        control.execute(() -> terminate(current, marker, root));
    }
    private void terminate(TerminalSession current, File marker, boolean root) {
        if (current == null || !current.isRunning()) return;
        try {
            for (int attempt = 0; marker != null && marker.length() == 0 && current.isRunning() && attempt < 10; attempt++)
                Thread.sleep(25);
            String pid = ShellRunner.markerPid(marker);
            int nativePid = current.getPid();
            if (nativePid > 0) {
                // Magisk and interactive shells can create separate groups. Capture descendants before killing leaders.
                String command = "table=$(/system/bin/toybox ps -A -o PID,PPID)\n"
                        + "collect() { echo \"$1\"; printf '%s\\n' \"$table\" | while read child parent; do "
                        + "if [ \"$parent\" = \"$1\" ]; then collect \"$child\"; fi; done; }\n"
                        + "pids=$(collect " + nativePid + (pid.isEmpty() || pid.equals("" + nativePid) ? "" : "; collect " + pid) + ")\n"
                        + "/system/bin/toybox kill -KILL -- -" + nativePid + " $pids 2>/dev/null; true";
                java.lang.Process killer = (root ? RootShell.command(command)
                        : new ProcessBuilder("/system/bin/sh", "-c", command)).start();
                killer.getOutputStream().close();
                if (!killer.waitFor(3, TimeUnit.SECONDS)) killer.destroyForcibly();
            }
        } catch (Exception ignored) { }
        current.finishIfRunning();
    }
    private void menu() {
        terminal.stopTextSelectionMode();
        MaterialDialogs.builder(this).setItems(new String[]{"执行设置", "重新执行", "停止", "结束输入", "复制输出", "粘贴", "清屏", "打开输出日志", "关闭", "会话列表", "新建 Shell 会话", "重命名会话", "终端设置", "编辑启动脚本", "过滤输出日志"},
                (dialog, index) -> {
                    switch (index) {
                        case 0 -> settings();
                        case 1 -> {
                            if (running()) Tasks.toast(this, "请先停止当前进程");
                            else runPreparedOrPrepare();
                        }
                        case 2 -> stopSession();
                        case 3 -> { if (running() && !pipe) session.writeCodePoint(false, 4); }
                        case 4 -> copy(terminalText());
                        case 5 -> paste();
                        case 6 -> append("\u001b[2J\u001b[H");
                        case 7 -> {
                            File log = outputLog == null ? null : outputLog.file();
                            if (log == null) { Tasks.toast(this, "进程结束后可打开输出日志"); return; }
                            Intent intent = new Intent(this, EditorActivity.class); FileStore.local(log).put(intent); startActivity(intent);
                        }
                        case 8 -> finish();
                        case 9 -> sessions();
                        case 10 -> switchSession(null);
                        case 11 -> renameSession();
                        case 12 -> startActivity(new Intent(this,SettingsActivity.class).putExtra("query","终端"));
                        case 13 -> startupScript();
                        case 14 -> {
                            File log=outputLog==null?null:outputLog.file();
                            if(log==null)Tasks.toast(this,"进程结束并保存输出后可过滤日志");
                            else startActivity(new Intent(this,LogReaderActivity.class).putExtra("node",log.getPath()));
                        }
                    }
                }).show();
    }
    private void startupScript(){Tasks.run(this,()->{File folder=new File(getFilesDir(),"terminal-home");if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("无法创建终端目录");File file=new File(folder,".shrc");if(!file.exists())Files.write(file.toPath(),"# 新建 Shell 会话时加载，可添加 alias 和环境变量\n".getBytes(StandardCharsets.UTF_8));return FileStore.local(file);},node->{Intent intent=new Intent(this,EditorActivity.class);node.put(intent);startActivity(intent);});}
    private void renameSession(){EditText input=Ui.input(this,"会话名称");input.setText(sessionTitle);MaterialDialogs.builder(this).setTitle("重命名会话").setView(input).setNegativeButton("取消",null).setPositiveButton("保存",(d,n)->{String value=input.getText().toString().trim();if(!value.isEmpty())sessionTitle=value;}).show();}
    private void sessions(){
        List<TerminalSessions.Entry> parked=TerminalSessions.list();List<String> labels=new ArrayList<>();labels.add("＋ 新建 Shell 会话");labels.add("当前 · "+sessionTitle+(running()?" · 运行中":" · 已结束"));
        for(var entry:parked)labels.add(entry.title+(entry.session.isRunning()?" · 运行中":" · 已结束")+"\n"+entry.cwd);
        ListView list=new ListView(this);list.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_list_item_1,labels));
        AlertDialog dialog=MaterialDialogs.builder(this).setTitle("终端会话").setView(list).setNegativeButton("关闭",null).create();
        list.setOnItemClickListener((p,v,at,id)->{dialog.dismiss();if(at!=1)switchSession(at==0?null:parked.get(at-2).id);});
        list.setOnItemLongClickListener((p,v,at,id)->{if(at<2)return true;var entry=parked.get(at-2);if(entry.session.isRunning()){Tasks.toast(this,"切换到该会话后可停止进程");return true;}TerminalSessions.forgetFinished(entry.id);dialog.dismiss();sessions();return true;});dialog.show();
    }
    private void park(){if(session==null||handedOff)return;handedOff=true;TerminalSessions.park(new TerminalSessions.Entry(sessionId,sessionTitle,getIntent(),session,prepared,pidFile,outputLog,cwd,arguments,useRoot,pipe,stopped));prepared=null;pidFile=null;}
    private void switchSession(String id){park();Intent intent=new Intent(this,TerminalActivity.class).putExtra("interactive",true).putExtra("cwd",cwd);if(id!=null)intent.putExtra("terminal-session",id);startActivity(intent);finish();}
    @Override protected void onSaveInstanceState(Bundle state){state.putString("terminal-id",sessionId);state.putString("terminal-title",sessionTitle);super.onSaveInstanceState(state);}
    @Override protected void onResume(){super.onResume();if(terminal!=null){terminalTextSize=savedTerminalTextSize();applyTerminalTextSize();if(FileManagerSettings.prefs(this).getBoolean("terminal-awake",false))getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);}}
    private void settings() {
        if (running()) { Tasks.toast(this, "请先停止当前进程"); return; }
        LinearLayout body = Ui.column(this); body.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
        EditText args = Ui.input(this, "执行参数"); args.setText(arguments.trim());
        EditText location = Ui.input(this, "工作目录"); location.setText(cwd);
        CheckBox root = new CheckBox(this); root.setText(R.string.root_run); root.setChecked(useRoot);
        body.addView(args); body.addView(location); body.addView(root);
        AlertDialog dialog = MaterialDialogs.builder(this).setTitle("执行设置").setView(body)
                .setNegativeButton("取消", null).setPositiveButton("执行", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(-1).setOnClickListener(view -> {
            String path = location.getText().toString().trim();
            if (!new File(path).isAbsolute()) { location.setError("请输入绝对路径"); return; }
            cwd = path; arguments = args.getText().toString().trim();
            if (!arguments.isEmpty()) arguments = " " + arguments;
            useRoot = root.isChecked(); dialog.dismiss(); runPreparedOrPrepare();
        }));
        dialog.show();
    }
    private void copy(String text) {
        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("终端", text));
    }
    private void paste() {
        if (!running() || pipe) return;
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        ClipData clip = clipboard.getPrimaryClip();
        if (clip != null && clip.getItemCount() > 0) session.getEmulator().paste(clip.getItemAt(0).coerceToText(this).toString());
    }
    @Override protected void handleBack() {
        if (terminal.isSelectingText()) { terminal.stopTextSelectionMode(); return; }
        long now = SystemClock.uptimeMillis();
        if (lastBack != 0 && now - lastBack <= 2000) { finish(); return; }
        lastBack = now;
        Tasks.toast(this, running() ? "再返回一次回到目录，进程继续运行" : "再返回一次回到目录");
    }
    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        ExecutableFile.Prepared file;
        synchronized (this) { disposed = true; file = prepared; prepared = null; }
        if (isChangingConfigurations() && session != null) {
            retained.session = session; retained.prepared = file; retained.marker = pidFile;
            retained.outputLog = outputLog;
            retained.cwd = cwd; retained.arguments = arguments;
            retained.root = useRoot; retained.pipe = pipe; retained.stopped = stopped;
        } else if(!handedOff&&session!=null) {
            handedOff=true;TerminalSessions.park(new TerminalSessions.Entry(sessionId,sessionTitle,getIntent(),session,file,pidFile,outputLog,cwd,arguments,useRoot,pipe,stopped));
        } else if(!handedOff) DetachedTerminal.releaseWhenFinished(session, file, pidFile);
        control.shutdown();
        super.onDestroy();
    }

    private final class Callbacks implements TerminalSessionClient, TerminalViewClient {
        @Override public void onTextChanged(TerminalSession changed) { if (!disposed) terminal.onScreenUpdated(); }
        @Override public void onTitleChanged(TerminalSession changed) { }
        @Override public void onSessionFinished(TerminalSession finishedSession) { finished(finishedSession); }
        @Override public void onCopyTextToClipboard(TerminalSession from, String text) { copy(text); }
        @Override public void onPasteTextFromClipboard(TerminalSession from) { paste(); }
        @Override public void onBell(TerminalSession from) { }
        @Override public void onColorsChanged(TerminalSession from) { if (!disposed) terminal.invalidate(); }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public void setTerminalShellPid(TerminalSession from, int pid) { }
        @Override public Integer getTerminalCursorStyle() { return 0; }
        @Override public float onScale(float scale) {
            float adjusted = onScale(scale, Float.NaN, Float.NaN);
            onScaleEnd();
            return adjusted;
        }
        @Override public float onScale(float scale, float focusX, float focusY) {
            if (!Float.isFinite(scale) || scale <= 0) return 1f;
            float next = Math.max(10f, Math.min(30f, terminalTextSize * scale));
            if (next != terminalTextSize) {
                terminalTextSize = next;
                applyTerminalTextSize(focusX, focusY);
            }
            return 1f;
        }
        @Override public void onScaleEnd() { saveTerminalTextSize(); }
        @Override public void onSingleTapUp(MotionEvent event) { showKeyboard(); }
        @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
        @Override public boolean shouldEnforceCharBasedInput() { return false; }
        @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
        @Override public boolean isTerminalViewSelected() { return true; }
        @Override public void copyModeChanged(boolean copying) { }
        @Override public boolean onKeyDown(int keyCode, KeyEvent event, TerminalSession from) {
            if (session != null && !running()) {
                if (keyCode == KeyEvent.KEYCODE_ENTER) finish();
                return keyCode != KeyEvent.KEYCODE_BACK;
            }
            return pipe && keyCode != KeyEvent.KEYCODE_BACK;
        }
        @Override public boolean onKeyUp(int keyCode, KeyEvent event) { ctrl = alt = false; modifiers(); return false; }
        @Override public boolean onLongPress(MotionEvent event) { return false; }
        @Override public boolean readControlKey() { return ctrl; }
        @Override public boolean readAltKey() { return alt; }
        @Override public boolean readShiftKey() { return false; }
        @Override public boolean readFnKey() { return false; }
        @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession from) {
            ctrl = alt = false; modifiers();
            if (!running()) {
                // IMEs can encode Enter as Ctrl+M or Ctrl+J before invoking this callback.
                if (codePoint == 10 || codePoint == 13 || ctrlDown && (codePoint == 'm' || codePoint == 'j')) finish();
                return true;
            }
            return pipe;
        }
        @Override public void onEmulatorSet() {
            if (!introduction.isEmpty()) { String text = introduction; introduction = ""; append(text); }
        }
        @Override public void logError(String tag, String message) { android.util.Log.e(tag, message); }
        @Override public void logWarn(String tag, String message) { android.util.Log.w(tag, message); }
        @Override public void logInfo(String tag, String message) { android.util.Log.i(tag, message); }
        @Override public void logDebug(String tag, String message) { android.util.Log.d(tag, message); }
        @Override public void logVerbose(String tag, String message) { android.util.Log.v(tag, message); }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception error) { android.util.Log.e(tag, message, error); }
        @Override public void logStackTrace(String tag, Exception error) { android.util.Log.e(tag, error.getMessage(), error); }
    }
}
