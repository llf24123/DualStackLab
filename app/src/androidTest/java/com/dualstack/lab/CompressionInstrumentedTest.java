package com.dualstack.lab;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.*;
import org.junit.runner.RunWith;

import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.ZipEntry;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class CompressionInstrumentedTest {
    private File work, output;
    private FileStore store;
    private FileStore.Node first, second, target;

    @Before public void setup() throws Exception {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        work = Files.createTempDirectory(app.getCacheDir().toPath(), "pack-077-").toFile();
        store = new FileStore(app);
        output = new File(work, "out");
        assertTrue(output.mkdir());
        target = FileStore.local(output);
        first = file("first.txt", 8192);
        second = file("second.bin", 180000);
    }
    private FileStore.Node file(String name, int length) throws IOException {
        byte[] data = new byte[length];
        new Random(length).nextBytes(data);
        return FileStore.local(Files.write(work.toPath().resolve(name), data).toFile());
    }
    @After public void cleanup() throws Exception {
        if (work != null) try (var files = Files.walk(work.toPath())) {
            for (var path : files.sorted(Comparator.reverseOrder()).toList()) {
                ArchiveOps.clearPassword(path.toFile());
                Files.deleteIfExists(path);
            }
        }
    }
    private ArchiveCreation.Options batch(String format, int level, long split, boolean remove) {
        return new ArchiveCreation.Options("", format, level, split, true, remove, true);
    }
    @Test public void checksAllNamesBeforeDeletingAnySource() throws Exception {
        for (String collision : List.of("second.bin.zip", "second.bin.z01", "second.bin.7z.001")) {
            File old = new File(output, collision);
            Files.write(old.toPath(), new byte[]{42});
            char[] password = "test".toCharArray();
            assertThrows(IOException.class, () -> ArchiveCreation.run(store, List.of(first, second), target,
                    batch(collision.endsWith(".001") ? "7z" : "zip", 6, 65536, true), password, null));
            assertArrayEquals(new char[4], password);
            assertTrue(first.file.isFile()); assertTrue(second.file.isFile());
            assertArrayEquals(new String[]{collision}, output.list());
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(old.toPath()));
            Files.delete(old.toPath());
        }
    }
    @Test public void individualZipAndFolderRoundTripWithVerifiedRemoval() throws Exception {
        File folder = new File(work, "照片.12");
        assertTrue(folder.mkdir());
        byte[] data = Files.readAllBytes(first.file.toPath());
        Files.write(new File(folder, ".hidden").toPath(), data);
        var outputs = ArchiveCreation.run(store, List.of(first, FileStore.local(folder)), target,
                batch("zip", 3, 0, true), new char[0], null);
        assertEquals(2, outputs.size());
        assertEquals("first.txt.zip", outputs.get(0).name);
        assertEquals("照片.12.zip", outputs.get(1).name);
        assertArrayEquals(data, ArchiveOps.bytes(outputs.get(0).file, "first.txt", 9000));
        assertArrayEquals(data, ArchiveOps.bytes(outputs.get(1).file, "照片.12/.hidden", 9000));
        assertFalse(first.file.exists()); assertFalse(folder.exists());
        assertTrue(second.file.exists());
    }
    @Test public void splitEncryptedAndSingleStreamUseEachInputName() throws Exception {
        for (String format : List.of("gz", "zip", "7z")) {
            boolean secure = !format.equals("gz");
            char[] secret = secure ? "test".toCharArray() : new char[0];
            var outputs = ArchiveCreation.run(store, List.of(first, second), target,
                    batch(format, 3, secure ? 65536 : 0, false), secret, null);
            if (secure) assertArrayEquals(new char[4], secret);
            assertEquals(2, outputs.size());
            File zip = outputs.get(1).file;
            assertEquals("second.bin." + format + (format.equals("7z") ? ".001" : ""), zip.getName());
            if (secure) {
                assertTrue(new File(output, format.equals("7z") ? "second.bin.7z.002" : "second.bin.z01").exists());
                ArchiveOps.setPassword(zip, "test".toCharArray());
            }
            assertArrayEquals(Files.readAllBytes(second.file.toPath()), ArchiveOps.bytes(zip, second.name, 200000));
        }
        assertTrue(first.file.exists()); assertTrue(second.file.exists());
    }
    @Test public void completeRangeOfZipLevelsRoundTripsWithAndWithoutPasswords() throws Exception {
        for (int level : new int[]{0, 1, 3, 6, 8, 9}) for (boolean encrypted : new boolean[]{true, false}) {
            File archive = new File(output, level + "-" + encrypted + ".zip");
            ArchiveOps.pack(store, List.of(first), archive, "zip", encrypted ? "test".toCharArray() : new char[0], level);
            assertArrayEquals(Files.readAllBytes(first.file.toPath()), ArchiveOps.bytes(archive, first.name, 10000));
        }
    }
    @Test public void apkModeStoresAlignedResourcesAndPreservesAllContents() throws Exception {
        var resources = file("resources.arsc", 873);
        var library = file("example.so", 211);
        var out = ArchiveCreation.run(store, List.of(first, resources, library), target,
                new ArchiveCreation.Options("example.apk", "zip", ArchiveOps.APK_MODE, 0, false, false, true),
                new char[0], null).get(0);
        try (var zip = org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(out.file).get()) {
            assertEquals(ZipEntry.DEFLATED, zip.getEntry(first.name).getMethod());
            for (var node : List.of(resources, library)) {
                var entry = zip.getEntry(node.name);
                assertEquals(ZipEntry.STORED, entry.getMethod());
                assertEquals(0, entry.getDataOffset() % (node == resources ? 4 : 16384));
                assertArrayEquals(Files.readAllBytes(node.file.toPath()), ArchiveOps.bytes(out.file, node.name, 1000));
            }
        }
    }
}
