package com.dualstack.lab;

import android.content.*;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.core.app.ActivityScenario;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class RemainingFeaturesInstrumentedTest {
    private final Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final FileStore store=new FileStore(c);
    private File folder;
    @Before public void start() throws Exception{folder=Files.createTempDirectory(c.getCacheDir().toPath(),"subfeatures-").toFile();}
    @After public void end()throws Exception{store.delete(FileStore.local(folder));}
    private File dir(String path)throws IOException{File f=new File(folder,path);Files.createDirectories(f.toPath());return f;}
    private File file(String path,String text)throws IOException{File f=new File(folder,path);Files.write(f.toPath(),text.getBytes(StandardCharsets.UTF_8));return f;}
    private File zip(String name,Map<String,String> entries)throws IOException{
        File f=new File(folder,name);try(var out=new ZipOutputStream(new FileOutputStream(f))){for(var e:entries.entrySet()){
            out.putNextEntry(new ZipEntry(e.getKey()));out.write(e.getValue().getBytes(StandardCharsets.UTF_8));out.closeEntry();}}return f;
    }
    @Test public void zipComparesTextPairsUnambiguousRenamesAndExportsOnlyChanges()throws Exception{
        File a=zip("old.zip",Map.of("dir/note.txt","原文","old.bin","unchanged bytes","keep","keep","deleted","d"));
        File b=zip("new.zip",Map.of("dir/note.txt","新文","new.bin","unchanged bytes","keep","keep","added","a"));
        try(var comparison=new FileComparison(c,FileStore.local(a),FileStore.local(b),()->false)){
            comparison.load("zip");assertTrue(comparison.differences.stream().anyMatch(d->d.label().equals("重命名")));
            var n=comparison.differences.stream().filter(d->d.name().equals("dir/note.txt")).findFirst().get();
            assertEquals("原文",comparison.content(n.left(),0));assertEquals("新文",comparison.content(n.right(),1));
            var bytes=new ByteArrayOutputStream();comparison.exportChanged(bytes);Set<String> entries=new HashSet<>();
            try(var in=new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))){ZipEntry entry;while((entry=in.getNextEntry())!=null)entries.add(entry.getName());}
            assertEquals(Set.of("dir/note.txt","new.bin","added"),entries);
        }
    }
    @Test public void snapshotsDetectSameSizeChangesAndSizeGrowth()throws Exception{
        try(var history=new DirectoryTimeline(c)){
            var root=FileStore.local(folder);File f=file("a.txt","abc");long timestamp=f.lastModified();
            long first=history.capture(store,root,true);file("a.txt","xyz");f.setLastModified(timestamp);file("b.txt","extra");
            long second=history.capture(store,root,true);
            try{var changes=history.diff(first,second);assertEquals(2,changes.size());assertTrue(changes.get(0).contains("修改"));assertTrue(changes.get(1).contains("新增"));
                assertEquals(8,history.list(root.key()).get(0).bytes());
            }finally{history.remove(first);history.remove(second);}
        }
    }
    @Test public void repeatedUsbImportsVerifyTheActualBackupAndPreserveCollisions()throws Exception{
        File src=dir("card"),dst=dir("device");dir("card/DCIM");file("card/DCIM/a.jpg","first");String volume=UUID.randomUUID().toString();
        var a=FileStore.local(src);var b=FileStore.local(dst);
        assertEquals(1,UsbImports.photos(store,a,b,volume).imported());assertEquals(1,UsbImports.photos(store,a,b,volume).unchanged());
        file("card/DCIM/a.jpg","changed");assertEquals(1,UsbImports.photos(store,a,b,volume).imported());assertEquals(1,UsbImports.photos(store,a,b,volume).unchanged());
        assertTrue(UsbImports.verify(store,volume).contains("校验通过 1 项"));
        var collision=new File(dst,"U盘照片-"+volume+"/DCIM/a (1).jpg");assertTrue(collision.delete());assertTrue(UsbImports.verify(store,volume).contains("变化 1 项"));
        var prefs=c.getSharedPreferences("usb-imports",0);prefs.edit().remove(volume+"\n"+b.key()).remove("last:"+volume).commit();
    }
    @Test public void logsReadTailAndPreviousWindowAndReportPermissions()throws Exception{
        String line="old\n"+"0123456789\n".repeat(30000)+"final\n";
        var n=FileStore.local(file("large.log",line));var last=LogReaderActivity.readWindow(store,n,-1,"v");
        assertTrue(last.start()>0);assertTrue(last.lines().contains("final"));assertFalse(last.lines().contains("old"));
        assertTrue(LogReaderActivity.readWindow(store,n,last.start(),"v").lines().contains("old"));
        assertTrue(AccessDiagnostics.describe(store,n,false).contains("可读"));
        assertTrue(AccessDiagnostics.denied(new IOException("open failed: EACCES")));
    }
    @Test public void interruptedSftpRestartsAtVerifiedBlockAndRebuildsChangedRevision()throws Exception{
        byte[] data=new byte[3*SftpCheckpoint.BLOCK+17];new Random(34).nextBytes(data);
        class Channel implements SftpCheckpoint.Source{
            boolean fail=true; long time=1; List<Long> offsets=new ArrayList<>();
            public SftpCheckpoint.Version version(){return new SftpCheckpoint.Version(data.length,time);}
            public InputStream open(long pos){offsets.add(pos);int size=fail?SftpCheckpoint.BLOCK+123:data.length-(int)pos;return new ByteArrayInputStream(data,(int)pos,size);}
        }
        var server=new Channel();String id=UUID.randomUUID().toString();
        try{SftpCheckpoint.copy(c,id,server,new ByteArrayOutputStream());fail();}catch(EOFException expected){}
        server.fail=false;server.offsets.clear();var full=new ByteArrayOutputStream();SftpCheckpoint.copy(c,id,server,full);
        assertArrayEquals(data,full.toByteArray());assertTrue(server.offsets.contains((long)SftpCheckpoint.BLOCK));
        server.fail=true;try{SftpCheckpoint.copy(c,id,server,new ByteArrayOutputStream());fail();}catch(EOFException expected){}
        data[0]^=1;server.time++;server.fail=false;server.offsets.clear();full.reset();SftpCheckpoint.copy(c,id,server,full);
        assertEquals(List.of(0L),server.offsets);assertArrayEquals(data,full.toByteArray());
    }
    @Test public void realSftpPaneSupportsUploadDownloadConflictAndParentNavigation()throws Exception{
        var args=InstrumentationRegistry.getArguments();String port=args.getString("sftpPort"),pin=args.getString("sftpFingerprint");
        Assume.assumeNotNull(port,pin);var client=RemoteStorage.connect("127.0.0.1:"+port,"fixture","fixture-password",pin);
        Uri uri=RemoteMount.attach(client,"测试 SFTP",List.of());var root=store.document(uri);
        try{
            byte[] data=new byte[4*SftpCheckpoint.BLOCK+127];new Random(12).nextBytes(data);
            File local=new File(folder,"block-"+UUID.randomUUID()+".bin");Files.write(local.toPath(),data);
            var uploaded=store.copy(FileStore.local(local),root,false);
            assertEquals(root.key(),store.parent(uploaded).key());assertTrue(store.list(root).stream().anyMatch(n->n.key().equals(uploaded.key())));
            var dest=FileStore.local(dir("out"));var downloaded=store.copy(uploaded,dest,false);assertArrayEquals(data,Files.readAllBytes(downloaded.file.toPath()));
            Files.write(local.toPath(),new byte[]{9});var plan=new TransferPlan();
            plan.items.add(new TransferPlan.Item(FileStore.local(local),root,FileStore.ConflictPolicy.OVERWRITE,uploaded,store.identity(uploaded)));
            plan.directoryNames.put(root.key(),new HashSet<>(Set.of(local.getName())));store.executePlan(plan,false);
            try(InputStream in=store.read(uploaded)){assertEquals(9,in.read());assertEquals(-1,in.read());}
            var renamed=store.rename(uploaded,"renamed-"+UUID.randomUUID()+".bin");
            var stat=new FileStatistics.Scan().run(store,List.of(renamed)).snapshot();
            assertTrue(stat.complete());assertEquals(1,stat.files());assertEquals(1,stat.bytes());
            assertTrue(store.list(root).stream().noneMatch(n->n.name.equals(local.getName())));
        }finally{RemoteMount.close(uri.getAuthority());}
    }
    private static <T>T field(Object object,String name,Class<T> type){
        try{var field=object.getClass().getDeclaredField(name);field.setAccessible(true);return type.cast(field.get(object));}
        catch(ReflectiveOperationException e){throw new AssertionError(e);}
    }
    @Test public void savedRemoteGroupReconnectsToRightPaneThroughLoginScreen()throws Exception{
        var runner=InstrumentationRegistry.getInstrumentation();var args=InstrumentationRegistry.getArguments();
        String port=args.getString("sftpPort"),pin=args.getString("sftpFingerprint");Assume.assumeNotNull(port,pin);
        var device=UiDevice.getInstance(runner);
        var monitor=runner.addMonitor(RemoteStorageActivity.class.getName(),null,false);
        var places=new PaneBookmarks(c);var before=places.groups();
        var profiles=c.getSharedPreferences("RemoteStorageActivity",0);var previous=profiles.getAll();
        var mainPrefs=c.getSharedPreferences("MainActivity",0);var mainBefore=mainPrefs.getAll();
        try(var screen=ActivityScenario.launch(MainActivity.class)){
            screen.onActivity(a->a.startActivityForResult(new Intent(a,RemoteStorageActivity.class),MainActivity.REMOTE_PANE));
            var remote=(RemoteStorageActivity)runner.waitForMonitorWithTimeout(monitor,8000);assertNotNull(remote);
            runner.runOnMainSync(()->{
                field(remote,"serverName",android.widget.EditText.class).setText("书签测试");
                field(remote,"endpoint",android.widget.EditText.class).setText("sftp://127.0.0.1:"+port);
                field(remote,"account",android.widget.EditText.class).setText("fixture");
                field(remote,"fingerprint",android.widget.EditText.class).setText(pin);
                field(remote,"password",android.widget.EditText.class).setText("fixture-password");
                field(remote,"connect",android.widget.Button.class).performClick();
            });
            assertTrue(device.wait(Until.hasObject(By.textStartsWith("fixture.txt")),15000));
            device.findObject(By.text("目录操作")).click();device.wait(Until.findObject(By.text("在主界面右窗打开")),5000).click();
            assertTrue(device.wait(Until.hasObject(By.text("fixture.txt")),10000));
            var loginMonitor=runner.addMonitor(RemoteStorageActivity.class.getName(),null,false);
            PaneBookmarks.Group[] saved={null};String[] firstSession={null};
            screen.onActivity(a->{
                var pane=field(a,"right",Object.class);var node=field(pane,"location",FileStore.Node.class);
                firstSession[0]=RemoteMount.sessionId(node);assertNotNull(firstSession[0]);
                try{
                    var bookmark=new PaneBookmarks.Side(RemoteMount.bookmarkKey(node),"",false,1);
                    saved[0]=new PaneBookmarks.Group("测试双窗 "+UUID.randomUUID(),new PaneBookmarks.Side(folder.getPath(),"",false,0),bookmark,true);
                    var all=new ArrayList<>(before);all.add(saved[0]);places.save(all);
                }catch(Exception e){throw new AssertionError(e);}
                a.disconnectMount(firstSession[0]);
                a.openPaneGroup(saved[0]);
            });
            var login=(RemoteStorageActivity)runner.waitForMonitorWithTimeout(loginMonitor,10000);assertNotNull(login);
            runner.runOnMainSync(()->{
                var password=field(login,"password",android.widget.EditText.class);assertEquals("",password.getText().toString());
                password.setText("fixture-password");field(login,"connect",android.widget.Button.class).performClick();
            });
            assertTrue(device.wait(Until.hasObject(By.text("fixture.txt")),15000));
            screen.onActivity(a->{
                var right=field(a,"right",Object.class);var node=field(right,"location",FileStore.Node.class);
                assertNotNull(RemoteMount.sessionId(node));assertNotEquals(firstSession[0],RemoteMount.sessionId(node));
                assertEquals(1,(int)field(right,"sort",Integer.class));assertEquals(folder.getPath(),field(field(a,"left",Object.class),"location",FileStore.Node.class).path());
            });
        }finally{
            runner.removeMonitor(monitor);places.save(before);
            var restore=profiles.edit().clear();previous.forEach((k,v)->{if(v instanceof String s)restore.putString(k,s);});restore.commit();
            var main=mainPrefs.edit().clear();mainBefore.forEach((k,v)->{
                if(v instanceof String s)main.putString(k,s);else if(v instanceof Boolean b)main.putBoolean(k,b);
                else if(v instanceof Integer n)main.putInt(k,n);else if(v instanceof Long n)main.putLong(k,n);
                else if(v instanceof Float n)main.putFloat(k,n);else if(v instanceof Set<?> s)main.putStringSet(k,(Set<String>)s);
            });main.commit();
        }
    }
    @Test public void imageAndLogToolsLaunchAndLogFilteringShowsContext()throws Exception{
        File first=new File(folder,"a.png");var bitmap=android.graphics.Bitmap.createBitmap(20,20,android.graphics.Bitmap.Config.ARGB_8888);
        try(var out=new FileOutputStream(first)){bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out);}bitmap.recycle();
        var device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        try(var screen=ActivityScenario.launch(new Intent(c,ImageCompareActivity.class).putExtra("left",first.getPath()).putExtra("right",first.getPath()))){
            var split=device.wait(Until.findObject(By.desc("图片分界线")),5000);assertNotNull(split);
            device.findObject(By.text("只看右图")).click();device.findObject(By.text("复位")).click();
            var canvas=device.findObject(By.descStartsWith("双指同步缩放")).getVisibleBounds();
            device.swipe(canvas.centerX(),canvas.centerY(),canvas.left+canvas.width()/4,canvas.centerY(),16);
            screen.onActivity(a->assertTrue(field(a,"slider",android.widget.SeekBar.class).getProgress()<35));
        }
        File log=file("context.log","before\nmatch me\nafter");
        try(var screen=ActivityScenario.launch(new Intent(c,LogReaderActivity.class).putExtra("node",log.getPath()))){
            var pause=device.wait(Until.findObject(By.text("暂停跟随")),5000);assertNotNull(pause);pause.click();
            var query=device.findObject(By.clazz(android.widget.EditText.class));query.setText("match");
            assertTrue(device.wait(Until.hasObject(By.text("match me")),5000));
            screen.onActivity(a->{
                android.widget.ListView rows=a.findViewById(android.R.id.list);
                assertEquals(1,rows.getAdapter().getCount());assertEquals("match me",rows.getAdapter().getItem(0));
                rows.performItemClick(rows.getChildAt(0),0,rows.getItemIdAtPosition(0));
            });
            assertNotNull(device.wait(Until.findObject(By.text("上下文 · 前后各 20 行")),5000));
        }
    }
}
