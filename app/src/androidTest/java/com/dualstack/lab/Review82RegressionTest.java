package com.dualstack.lab;

import android.content.*;
import android.net.Uri;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.rosemoe.sora.text.Content;
import org.json.JSONObject;
import org.junit.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;
import static org.junit.Assert.*;

public final class Review82RegressionTest {
    Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
    FileStore store = new FileStore(app);
    File area;
    String prefs = "review082-" + UUID.randomUUID();
    Context isolate;
    @Before public void setup() throws Exception {
        area = Files.createTempDirectory(app.getCacheDir().toPath(), "review082-").toFile();
        isolate = new ContextWrapper(app) {
            @Override public File getFilesDir() { return area; }
            @Override public SharedPreferences getSharedPreferences(String name,int mode) {
                return app.getSharedPreferences(prefs,mode);
            }
        };
    }
    @After public void cleanup() throws Exception {
        ArchiveOps.testRewriteBoundary = null;
        app.deleteSharedPreferences(prefs);
        store.delete(FileStore.local(area));
    }
    @Test public void changedNewArchivePreservesOriginalEntry() throws Exception {
        assertChangedArchivePreservesOriginalEntry("zip", 0, "result.zip");
    }

    @Test public void changedSecondarySevenZVolumePreservesOriginalEntry() throws Exception {
        assertChangedArchivePreservesOriginalEntry("7z", 32, "result.7z.002");
    }

    private void assertChangedArchivePreservesOriginalEntry(String format, long splitSize, String changedPart) throws Exception {
        File origin = new File(area, "original.zip");
        File output = new File(area, changedPart);
        try(var zip = new ZipOutputStream(new FileOutputStream(origin))) {
            for(String n : List.of("only.txt","keep.txt")) {
                zip.putNextEntry(new ZipEntry(n)); zip.write(new byte[]{11}); zip.closeEntry();
            }
        }
        FileStore.Node container = FileStore.local(origin);
        var node = FileStore.archiveNode(container,"only.txt",false,1,0);
        boolean[] changed = {false};
        ArchiveOps.testRewriteBoundary = rewriting -> {
            assertTrue(output.isFile());
            Files.write(output.toPath(), new byte[]{44});
            changed[0] = true;
        };
        IOException error = assertThrows(IOException.class, () -> ArchiveCreation.create(app, store, List.of(node),
                FileStore.local(area), "result." + format, format, new char[0], 6, splitSize, true));
        assertTrue(error.getMessage(), error.getMessage().contains(changedPart));
        assertTrue(changed[0]); assertArrayEquals(new byte[]{44}, Files.readAllBytes(output.toPath()));
        try(var zip=new ZipFile(origin)){assertNotNull(zip.getEntry("only.txt"));assertNotNull(zip.getEntry("keep.txt"));}
    }
    @Test public void shaReportRejectsChangesBeforeAndAfterPreview() throws Exception {
        File l=new File(area,"left"), r=new File(area,"right"); assertTrue(l.mkdir()); assertTrue(r.mkdir());
        File src=new File(l,"note"), dst=new File(r,"note");
        Files.write(src.toPath(),new byte[]{1,1}); Files.write(dst.toPath(),new byte[]{2,2});
        long stamp=1700000000000L; assertTrue(src.setLastModified(stamp)); assertTrue(dst.setLastModified(stamp));
        var from=FileStore.local(l); var to=FileStore.local(r);
        var report=CompareReport.create(isolate,store,from,to,new DirectoryCompare.Options(false,true),new DirectoryCompare.Scan());
        var rows=report.page(0); assertEquals(1,rows.size());assertTrue(rows.get(0).detail().contains("SHA-256"));
        var preview = DirectorySync.preview(store,from,to,rows,true);
        assertEquals(1, preview.operations().size());
        Files.write(dst.toPath(),new byte[]{9,9}); assertTrue(dst.setLastModified(stamp));
        assertTrue(DirectorySync.preview(store,from,to,rows,true).operations().isEmpty());
        assertThrows(IOException.class, () -> DirectorySync.apply(store,preview,FileStore.ConflictPolicy.OVERWRITE));
        assertArrayEquals(new byte[]{9,9},Files.readAllBytes(dst.toPath()));
        Files.write(dst.toPath(),new byte[]{2,2}); assertTrue(dst.setLastModified(stamp));
        var fresh = DirectorySync.preview(store,from,to,rows,true);
        assertEquals(1,DirectorySync.apply(store,fresh,FileStore.ConflictPolicy.OVERWRITE));
        assertArrayEquals(new byte[]{1,1},Files.readAllBytes(dst.toPath()));
    }
    @Test public void prunePreservesKeptUnsavedDiskCopy() throws Exception {
        var draft=new EditorDrafts(isolate,null);
        long day=86400000L;
        var state=draft.remember("onlynote",new JSONObject().put("time",System.currentTimeMillis()-16*day).put("dirty",true),new Content("unsaved changes"));
        draft.persist(state).get(10,TimeUnit.SECONDS);
        EditorDocuments.remember(isolate,state,new Intent().putExtra("name","note"),null,"baseline");
        assertNotNull(EditorDrafts.read(isolate,draft.id)); assertNotNull(EditorDocuments.find(isolate,state.document()));
        EditorDrafts.prune(isolate,14*day);
        assertEquals("unsaved changes", EditorDrafts.read(isolate,draft.id).content().toString()); assertNotNull(EditorDocuments.find(isolate,state.document()));
    }
    @Test public void parallelXzReadersUseTheirActualDictionarySizes() throws Exception {
        File a=new File(area,"small.xz"), b=new File(area,"second.xz");
        for(File f : List.of(a,b)) {
            try(var in=InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("large-dictionary/"+f.getName())) {
                Files.copy(in,f.toPath());
            }
        }
        try(var byItself=ArchiveOps.openEntry(b,"second")){assertEquals(65, byItself.read());}
        try(var first=ArchiveOps.openEntry(a,"small")) {
            assertEquals(65,first.read());
            try (var second = ArchiveOps.openEntry(b, "second")) {
                assertEquals(65, second.read());
                assertEquals(65, first.read());
            }
        }
        try(var alone=ArchiveOps.openEntry(b,"second")){assertEquals(65,alone.read());}
    }
    @Test public void remoteShaDownloadsEachFileOnce() throws Exception {
        var server = new ArchiveNetworkRegressionTest.Server(); server.files.put("note",new byte[]{3,4});
        Uri uri=RemoteMount.attach(server,"review",List.of());
        File local=new File(area,"local"); assertTrue(local.mkdir()); Files.write(new File(local,"note").toPath(),new byte[]{3,5});
        try {
            var result=new DirectoryCompare.Scan().run(store,store.document(uri),FileStore.local(local),new DirectoryCompare.Options(false,true));
            assertEquals(DirectoryCompare.Kind.CONTENT,result.differences().get(0).kind());
            assertEquals(1,server.downloads);
        } finally {RemoteMount.close(uri.getAuthority());}
    }
    @Test public void unknownDocumentSizeStreamsToDav() throws Exception {
        var uri=Uri.parse("content://"+ExternalFixtureProvider.AUTHORITY+"/stream");
        var source=store.document(uri); assertEquals(-1,source.size);
        try(var input=store.read(source)){assertTrue(input.read()>=0);}
        var certificate=new okhttp3.tls.HeldCertificate.Builder().addSubjectAlternativeName("localhost").build();
        var serverTls=new okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(certificate).build();
        var clientTls=new okhttp3.tls.HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate()).build();
        var client=new okhttp3.OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(),clientTls.trustManager());
        try(var server=new okhttp3.mockwebserver.MockWebServer()) {
            server.useHttps(serverTls.sslSocketFactory(),false); server.start();
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(201));
            var remote=new RemoteStorage.Dav(server.url("/share").uri(),"","",client);
            var root=RemoteMount.attach(remote,"test",List.of());
            try {
                RemoteMount.get(root).upload(store,source,store.document(root),"test.zip",null,null);
                var request = server.takeRequest(10, TimeUnit.SECONDS);
                assertNotNull(request);
                assertArrayEquals(ExternalFixtureProvider.zipBytes(), request.getBody().readByteArray());
            } finally {RemoteMount.close(root.getAuthority());}
        }
    }
    @Test public void reportCleanupKeepsActiveAndRecentReportsAndDiscardsOldFragments() throws Exception {
        var root = new File(area, "comparison-reports");
        assertTrue(root.mkdir());
        long now = System.currentTimeMillis();
        String activeId = UUID.randomUUID().toString();
        File activeMeta = new File(root, activeId + ".json");
        Files.write(activeMeta.toPath(), "{\"heading\":\"test\",\"files\":0,\"count\":0}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var active = CompareReport.open(isolate, activeId);
        long expired = now - 9 * 86_400_000L;
        assertTrue(activeMeta.setLastModified(expired));
        File orphan = new File(root, UUID.randomUUID() + ".idx");
        assertTrue(orphan.createNewFile()); assertTrue(orphan.setLastModified(expired));
        List<File> reports = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String id = UUID.randomUUID().toString();
            for (String ext : List.of(".rows", ".idx", ".json")) {
                File file = new File(root, id + ext);
                assertTrue(file.createNewFile());
                assertTrue(file.setLastModified(now - i * 1000L));
                reports.add(file);
            }
        }
        CompareReport.prune(isolate);
        assertFalse(orphan.exists());
        assertTrue(activeMeta.isFile()); assertEquals(activeId, active.id);
        for (int i = 0; i < reports.size(); i++) assertEquals(i < 8 * 3, reports.get(i).exists());
    }
}
