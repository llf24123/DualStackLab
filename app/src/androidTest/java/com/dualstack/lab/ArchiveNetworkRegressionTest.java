package com.dualstack.lab;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class ArchiveNetworkRegressionTest {
    private final Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final FileStore store=new FileStore(context);
    private final Uri provider=Uri.parse("content://"+CountingDocumentsProvider.AUTHORITY);
    private Bundle call(String name,Bundle args){return context.getContentResolver().call(provider,name,null,args);}
    private void seed(String parent,String name,boolean directory){
        Bundle args=new Bundle();args.putString("parent",parent);args.putString("name",name);
        args.putBoolean("directory",directory);args.putString("text","sample");call("seed",args);
    }
    @Test public void archiveCleanupPreservesFilesCreatedAfterVerification()throws Exception {
        Uri root=Uri.parse(BatchCopyInstrumentedTest.grantFixture(context).getString("uri"));
        ExecutorService worker=Executors.newSingleThreadExecutor();
        File tmp=Files.createTempDirectory(context.getCacheDir().toPath(),"archive-race-").toFile();
        try{
            seed("root","album",true);seed("root/album","first.txt",false);
            Bundle gate=new Bundle();gate.putString("blockDeleteName","first.txt");call("configure",gate);
            var src=store.document(DocumentsContract.buildDocumentUriUsingTree(root,"root/album"));
            List<String> retained=new ArrayList<>();
            var task=worker.submit(()->ArchiveCreation.create(context,store,List.of(src),FileStore.local(tmp),
                    "save.zip","zip",new char[0],6,0,true,n->retained.add(n.name)));
            long until=SystemClock.uptimeMillis()+10000;
            while(!call("deleteState",null).getBoolean("opened")&&SystemClock.uptimeMillis()<until){
                if(task.isDone()){task.get();fail("删除未经过文件级校验");}Thread.sleep(30);
            }
            assertTrue(call("deleteState",null).getBoolean("opened"));
            seed("root/album","late.txt",false);call("releaseDelete",null);task.get(15,TimeUnit.SECONDS);
            try(ZipFile zip=new ZipFile(new File(tmp,"save.zip"))){
                assertNotNull(zip.getEntry("album/first.txt"));assertNull(zip.getEntry("album/late.txt"));
            }
            var paths=call("stats",null).getStringArrayList("paths");
            assertTrue(paths.contains("album/late.txt"));assertFalse(paths.contains("album/first.txt"));
            assertEquals(List.of("album"),retained);
        }finally{
            call("releaseDelete",null);worker.shutdownNow();worker.awaitTermination(10,TimeUnit.SECONDS);
            call("reset",null);store.delete(FileStore.local(tmp));
        }
    }
    @Test public void repackingMultipleArchiveEntriesKeepsUnselectedFiles()throws Exception {
        File tmp=Files.createTempDirectory(context.getCacheDir().toPath(),"repack-").toFile();
        try{
            File original=new File(tmp,"original.zip");
            try(var zip=new ZipOutputStream(new FileOutputStream(original))){
                for(String name:List.of("left","right","keep")){
                    zip.putNextEntry(new ZipEntry(name));zip.write(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));zip.closeEntry();
                }
            }
            var container=FileStore.local(original);
            var selected=List.of(FileStore.archiveNode(container,"left",false,4,0),FileStore.archiveNode(container,"right",false,5,0));
            var result=ArchiveCreation.create(context,store,selected,FileStore.local(tmp),"pair.zip","zip",new char[0],6,0,true);
            try(ZipFile source=new ZipFile(original);ZipFile output=new ZipFile(result.file)){
                assertEquals(1,source.size());assertNotNull(source.getEntry("keep"));assertEquals(2,output.size());
                assertNotNull(output.getEntry("left"));assertNotNull(output.getEntry("right"));
            }
            var dest=FileStore.archiveNode(container,"",true,0,0);
            ArchiveCreation.create(context,store,List.of(result),dest,"nested.zip","zip",new char[0],6,0,false);
            try(ZipFile source=new ZipFile(original)){assertNotNull(source.getEntry("nested.zip"));assertNotNull(source.getEntry("keep"));}
        }finally{store.delete(FileStore.local(tmp));}
    }
    @Test public void changedPrefixWithIdenticalRemoteVersionIsRebuilt()throws Exception {
        byte[] remote=new byte[4*SftpCheckpoint.BLOCK+3];new Random(1202).nextBytes(remote);
        class Channel implements SftpCheckpoint.Source{
            boolean partial=true;
            public SftpCheckpoint.Version version(){return new SftpCheckpoint.Version(remote.length,123);}
            public InputStream open(long offset){int end=partial?2*SftpCheckpoint.BLOCK+12:remote.length;
                return new ByteArrayInputStream(remote,(int)offset,end-(int)offset);}
        }
        var channel=new Channel();String key=UUID.randomUUID().toString();
        assertThrows(EOFException.class,()->SftpCheckpoint.copy(context,key,channel,new ByteArrayOutputStream()));
        remote[0]^=1;remote[remote.length-1]^=2;channel.partial=false;
        var out=new ByteArrayOutputStream();SftpCheckpoint.copy(context,key,channel,out);assertArrayEquals(remote,out.toByteArray());
    }
    static final class Server implements RemoteStorage {
        final Map<String,byte[]> files=new HashMap<>();
        int downloads;long modified=1700000000000L;
        String failUpload;
        public List<Entry> list(List<String> path){
            List<Entry> entries=new ArrayList<>();files.forEach((k,v)->entries.add(new Entry(k,false,v.length,modified)));return entries;
        }
        public void download(List<String> path,OutputStream out)throws IOException{
            downloads++;out.write(files.get(path.get(0)));
        }
        public void upload(List<String> path,InputStream in,long size)throws IOException{
            if(path.get(0).equals(failUpload))throw new IOException("测试传输中断");
            byte[] content=in.readAllBytes();if(files.putIfAbsent(path.get(0),content)!=null)throw new IOException("同名文件");
        }
        public void mkdir(List<String> path){throw new UnsupportedOperationException();}
        public void renameFile(List<String> a,List<String> b){throw new UnsupportedOperationException();}
        public void deleteFile(List<String> path){files.remove(path.get(0));}
    }
    @Test public void missingRemoteSessionAndCancellationAtEndOfDownloadAreReported() throws Exception {
        Uri unbound = Uri.parse("netpane:/Documents");
        assertEquals("网络存储/Documents", RemoteMount.display(unbound));
        assertThrows(IOException.class, () -> store.document(unbound));
        Server server = new Server();
        server.files.put("item", new byte[]{1, 2});
        Uri root = RemoteMount.attach(server, "测试", List.of());
        File file = File.createTempFile("download-", ".tmp", context.getCacheDir());
        try {
            FileStore.Node source = store.document(root.buildUpon().appendPath("item").build());
            assertThrows(InterruptedIOException.class,
                    () -> RemoteMount.get(root).downloadTo(context, source, file, () -> file.length() > 0));
        } finally { RemoteMount.close(root.getAuthority()); Files.deleteIfExists(file.toPath()); }
    }
    @Test public void compressedOutputInRemotePaneContainsSourceAndPreservesCollision()throws Exception {
        Server server=new Server();Uri root=RemoteMount.attach(server,"测试",List.of());
        File file=File.createTempFile("input",".txt",context.getCacheDir());
        try{
            Files.write(file.toPath(),new byte[]{9});
            var src=List.of(FileStore.local(file));var folder=store.document(root);
            ArchiveCreation.create(context,store,src,folder,"save.zip","zip",new char[0],6,0,false);
            byte[] result=server.files.get("save.zip");
            try(ZipInputStream zip=new ZipInputStream(new ByteArrayInputStream(result))){
                assertEquals(file.getName(),zip.getNextEntry().getName());assertEquals(9,zip.read());assertEquals(-1,zip.read());
            }
            assertThrows(IOException.class,()->ArchiveCreation.create(context,store,src,folder,"save.zip","zip",new char[0],6,0,true));
            assertTrue(file.isFile());assertArrayEquals(result,server.files.get("save.zip"));
        }finally{RemoteMount.close(root.getAuthority());Files.delete(file.toPath());}
    }
    @Test public void remoteSplitArchiveReadsEachPartOnceAndReportsInterruptedPublication()throws Exception{
        Server server=new Server();Uri root=RemoteMount.attach(server,"测试",List.of());
        File tmp=Files.createTempDirectory(context.getCacheDir().toPath(),"remote-volumes-").toFile();
        try{
            File input=new File(tmp,"sample.bin");byte[] bytes=new byte[200000];new Random(93).nextBytes(bytes);
            Files.write(input.toPath(),bytes);var selection=List.of(FileStore.local(input));
            File original=new File(tmp,"multi.zip");
            var parts=ArchiveOps.packSplit(store,selection,original,new char[0],6,65536);
            for(var part:parts)server.files.put(part.getName(),Files.readAllBytes(part.toPath()));
            var mount=RemoteMount.get(root);
            try(var comparison=new FileComparison(context,mount.stat(mount.uri(List.of("multi.zip"))),FileStore.local(original),()->false)){
                comparison.load("zip");assertTrue(comparison.differences.isEmpty());assertEquals(parts.size(),server.downloads);
            }
            server.failUpload="interrupted.zip";
            IOException err=assertThrows(IOException.class,()->ArchiveCreation.create(context,store,selection,store.document(root),
                    "interrupted.zip","zip",new char[0],6,65536,true));
            assertTrue(err.getMessage(),err.getMessage().contains("interrupted.z01"));assertTrue(input.isFile());
            assertFalse(server.files.containsKey("interrupted.zip"));assertTrue(server.files.get("interrupted.z01").length>0);
        }finally{RemoteMount.close(root.getAuthority());store.delete(FileStore.local(tmp));}
    }
    @Test public void remoteArchiveToolCopyUsesOneDownloadAndOneContentCheck() throws Exception {
        File folder = Files.createTempDirectory(context.getCacheDir().toPath(), "tool-read-").toFile();
        Server server = new Server();
        Uri root = RemoteMount.attach(server, "测试", List.of());
        try {
            File fixture = new File(folder, "fixture.zip");
            try (var zip = new ZipOutputStream(new FileOutputStream(fixture))) {
                zip.putNextEntry(new ZipEntry("entry.txt")); zip.write(42); zip.closeEntry();
            }
            server.files.put(fixture.getName(), Files.readAllBytes(fixture.toPath()));
            var mount = RemoteMount.get(root);
            var source = mount.stat(mount.uri(List.of(fixture.getName())));
            File output = new File(folder, "copied.zip");
            String revision = ArchiveCopies.copy(store, source, output, () -> false);
            assertEquals(2, server.downloads);
            assertArrayEquals(server.files.get(fixture.getName()), Files.readAllBytes(output.toPath()));
            assertEquals(store.fingerprint(source), revision);
        } finally { RemoteMount.close(root.getAuthority()); store.delete(FileStore.local(folder)); }
    }
    @Test public void comparingRemoteZipDownloadsItsPayloadOnce()throws Exception {
        Server server=new Server();File file=File.createTempFile("other",".zip",context.getCacheDir());
        try(ZipOutputStream zip=new ZipOutputStream(new FileOutputStream(file))){
            zip.putNextEntry(new ZipEntry("a.txt"));zip.write(1);zip.closeEntry();
        }
        server.files.put("other.zip",Files.readAllBytes(file.toPath()));Uri root=RemoteMount.attach(server,"测试",List.of());
        try(var diff=new FileComparison(context,store.list(store.document(root)).get(0),FileStore.local(file),()->false)){
            diff.load("zip");assertTrue(diff.differences.isEmpty());assertEquals(1,server.downloads);
        }finally{RemoteMount.close(root.getAuthority());Files.delete(file.toPath());}
    }
    @Test public void remoteMediaRendersMovingFrames()throws Exception {
        Server server=new Server();
        try(InputStream in=InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("video-motion.mp4")){
            server.files.put("movie.mp4",in.readAllBytes());
        }
        Uri root=RemoteMount.attach(server,"测试",List.of());
        try{MediaPlaybackInstrumentedTest.assertPlayback(store.list(store.document(root)).get(0));}
        finally{RemoteMount.close(root.getAuthority());}
    }
    @Test public void metadataSnapshotDetectsSameSizeRemoteEdit()throws Exception {
        Server server=new Server();server.files.put("one",new byte[]{1});
        Uri root=RemoteMount.attach(server,"测试",List.of(),"1".repeat(64));var folder=store.document(root);
        try(var timeline=new DirectoryTimeline(context)){
            long first=timeline.capture(store,folder,false);
            try{
                server.files.put("one",new byte[]{2});server.modified+=1000;
                long second=timeline.capture(store,folder,false);
                try{assertEquals(List.of("修改　one"),timeline.diff(first,second));assertEquals(0,server.downloads);}
                finally{timeline.remove(second);}
            }finally{timeline.remove(first);}
        }finally{RemoteMount.close(root.getAuthority());}
    }
}
