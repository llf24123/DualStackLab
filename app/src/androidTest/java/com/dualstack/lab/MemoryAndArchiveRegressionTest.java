package com.dualstack.lab;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.nio.file.Files;
import java.util.List;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.Test;
import static org.junit.Assert.*;

public class MemoryAndArchiveRegressionTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void concatenatedGzipCopiesBothMembers() throws Exception {
        FileStore store = new FileStore(context);
        File work = Files.createTempDirectory(context.getCacheDir().toPath(), "audit-concatenated-gzip-").toFile();
        try {
            File archive = new File(work, "notes.txt.gz");
            for (byte[] bytes : List.of(new byte[]{1, 2, 3}, new byte[]{4, 5, 6})) {
                try (var out = new java.util.zip.GZIPOutputStream(new FileOutputStream(archive, true))) {
                    out.write(bytes);
                }
            }
            var source = FileStore.archiveNode(FileStore.local(archive), "notes.txt", false, -1, 0);
            File target = new File(work, "target");
            assertTrue(target.mkdir());
            store.copyAll(List.of(source), FileStore.local(target), false);
            assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6}, Files.readAllBytes(new File(target, source.name).toPath()));
        } finally {
            store.delete(FileStore.local(work));
        }
    }

    @Test public void deviceInfoShowsTheEffectiveAppHeap() {
        String expected = Runtime.getRuntime().maxMemory() / DecoderMemory.MIB + " MiB";
        assertTrue(DeviceInfo.basic(context).stream().anyMatch(field -> field.name().equals("应用堆上限") && field.value().equals(expected)));
    }

    @Test public void editingDestinationDuringRebuildRetainsSource() throws Exception {
        verifyMoveRace(false);
        verifyMoveRace(true);
    }

    private void verifyMoveRace(boolean overwrite) throws Exception {
        FileStore store = new FileStore(context);
        File work = Files.createTempDirectory(context.getCacheDir().toPath(), "audit-move-7z-").toFile();
        try {
            File input = new File(work, "selected.txt"), keep = new File(work, "keep.txt");
            Files.write(input.toPath(), new byte[]{1, 2, 3});
            Files.write(keep.toPath(), new byte[]{7, 8, 9});
            File archive = new File(work, "origin.7z");
            ArchiveOps.pack(store, List.of(FileStore.local(input), FileStore.local(keep)), archive, "7z", new char[0], 1);
            File target = new File(work, "target");
            assertTrue(target.mkdir());
            File output = new File(target, input.getName());
            var source = FileStore.archiveNode(FileStore.local(archive), input.getName(), false, input.length(), input.lastModified());
            FileStore.Node destination = FileStore.local(target);
            TransferPlan plan = new TransferPlan();
            if (overwrite) {
                Files.write(output.toPath(), new byte[]{0});
                FileStore.Node existing = FileStore.local(output);
                plan.items.add(new TransferPlan.Item(source, destination, FileStore.ConflictPolicy.OVERWRITE, existing, store.identity(existing)));
                plan.directoryNames.put(destination.key(), java.util.Set.of(input.getName()));
            }
            ArchiveOps.testRewriteBoundary = path -> {
                assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(output.toPath()));
                Files.write(output.toPath(), new byte[]{4, 5, 6});
            };
            if (overwrite) assertThrows(IOException.class, () -> store.executePlan(plan, true));
            else assertThrows(IOException.class, () -> store.copyAll(List.of(source), destination, true));
            assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(output.toPath()));
            assertArrayEquals(new byte[]{1, 2, 3}, ArchiveOps.bytes(archive, input.getName(), 16));
            assertArrayEquals(new byte[]{7, 8, 9}, ArchiveOps.bytes(archive, keep.getName(), 16));
        } finally {
            ArchiveOps.testRewriteBoundary = null;
            store.delete(FileStore.local(work));
        }
    }

    @Test public void streamsLargeWebDavListingThroughFinalEntry() throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder().addSubjectAlternativeName("localhost").build();
        HandshakeCertificates serverTls = new HandshakeCertificates.Builder().heldCertificate(certificate).build();
        HandshakeCertificates clientTls = new HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate()).build();
        var client = new OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager());
        try (MockWebServer server = new MockWebServer()) {
            server.useHttps(serverTls.sslSocketFactory(), false);
            server.start();
            StringBuilder body = new StringBuilder("<d:multistatus xmlns:d=\"DAV:\">");
            int i = 0;
            for (; body.length() <= 8 * 1024 * 1024; i++) {
                body.append("<d:response><d:href>/share/report-").append(i).append(".txt</d:href>")
                        .append("<d:propstat><d:prop><d:getcontentlength>100</d:getcontentlength></d:prop>")
                        .append("<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>");
            }
            body.append("</d:multistatus>");
            server.enqueue(new MockResponse().setResponseCode(207).setBody(body.toString()));
            try (RemoteStorage remote = new RemoteStorage.Dav(server.url("/share").uri(), "", "", client)) {
                var entries = remote.list(List.of());
                assertEquals(i, entries.size());
                String last = "report-" + (i - 1) + ".txt";
                assertTrue(entries.stream().anyMatch(item -> item.name().equals(last) && item.size() == 100));
            }
        }
    }

    @Test public void decoderLeasesShareAndReleaseCapacity() throws Exception {
        long first;
        try (var a = DecoderMemory.acquire(DecoderMemory.MAX)) {
            first = a.bytes;
            assertTrue(first >= DecoderMemory.MIB);
            long spare = DecoderMemory.available();
            assertTrue(spare < first);
            if (spare >= 2 * DecoderMemory.MIB) {
                try (var b = DecoderMemory.acquire(spare)) {
                    assertTrue(b.bytes <= spare);
                    b.close();
                }
            }
        }
        try (var again = DecoderMemory.acquire(DecoderMemory.MAX)) {
            assertTrue(again.bytes >= first * 3 / 4);
        }
    }

    @Test public void xzWith192MiBDictionaryAndRarWith320MiBDictionaryDecodeCorrectly() throws Exception {
        org.junit.Assume.assumeTrue(Runtime.getRuntime().maxMemory() >= 480 * DecoderMemory.MIB);
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "large-codec-").toFile();
        FileStore store = new FileStore(context);
        byte[] data = "large-dictionary-test\n".repeat(200).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try {
            for (String name : List.of("sample.xz", "320m.rar")) {
                File archive = new File(dir, name);
                try (InputStream input = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("large-dictionary/" + name)) {
                    Files.copy(input, archive.toPath());
                }
                String entry = name.endsWith(".rar") ? "sample.txt" : "sample";
                assertArrayEquals(data, ArchiveOps.bytes(archive, entry, data.length));
            }
        } finally { store.delete(FileStore.local(dir)); }
    }

    @Test public void denseAndSingleLineTextUsePagingWithoutTruncation() {
        byte[] longLine = new byte[5 << 20], manyLines = new byte[1 << 20];
        java.util.Arrays.fill(manyLines, (byte) 10);
        assertTrue(EditorActivity.needsPaging(longLine, 32 << 20));
        assertTrue(EditorActivity.needsPaging(manyLines, 32 << 20));
        byte[] ordinary = new byte[20 << 20];
        for (int i = 128; i < ordinary.length; i += 128) ordinary[i] = 10;
        assertFalse(EditorActivity.needsPaging(ordinary, 32 << 20));
    }
    @Test public void concatenatedBzipXzAndLz4ReadThroughFinalFrame() throws Exception {
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "stream-frames-").toFile();
        FileStore store = new FileStore(context);
        try {
            for (String extension : List.of("bz2", "xz", "lz4")) {
                File file = new File(dir, "joined." + extension);
                for (byte[] bytes : List.of(new byte[]{1, 2, 3}, new byte[]{4, 5, 6})) {
                    try (OutputStream raw = new FileOutputStream(file, true);
                         OutputStream stream = switch (extension) {
                             case "bz2" -> new org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(raw);
                             case "xz" -> new org.tukaani.xz.XZOutputStream(raw, new org.tukaani.xz.LZMA2Options(0));
                             default -> new org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream(raw);
                         }) { stream.write(bytes); }
                }
                assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6}, ArchiveOps.bytes(file, "joined", 16));
            }
        } finally { store.delete(FileStore.local(dir)); }
    }

    @Test public void selectedTarSevenZAndRarExtractThroughFileManager() throws Exception {
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "extract-selection-").toFile();
        FileStore store = new FileStore(context);
        try {
            for (String extension : List.of("tar", "7z", "rar")) {
                File archive = new File(dir, "selected." + extension);
                if (extension.equals("rar")) {
                    try (InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("rar-fixtures/rar5.rar")) {
                        Files.copy(in, archive.toPath());
                    }
                } else {
                    File source = new File(dir, "source-" + extension);
                    assertTrue(source.mkdir());
                    Files.write(new File(source, "a.txt").toPath(), new byte[]{1, 2});
                    Files.write(new File(source, "b.txt").toPath(), new byte[]{3, 4, 5});
                    Files.write(new File(source, "not-selected.txt").toPath(), new byte[]{6});
                    ArchiveOps.pack(store, List.of(FileStore.local(source)), archive, extension, new char[0], 1);
                }
                FileStore.Node container = FileStore.local(archive);
                String prefix = extension.equals("rar") ? "" : "source-" + extension + "/";
                List<FileStore.Node> picked = store.list(FileStore.archiveNode(container, prefix, true, 0, 0)).subList(0, 2);
                FileStore.Node extracted = store.extract(picked, FileStore.local(dir), "out-" + extension);
                assertEquals(2, extracted.file.list().length);
                for (var node : picked) assertArrayEquals(ArchiveOps.bytes(archive, node.entry, 64),
                        Files.readAllBytes(new File(extracted.file, node.name).toPath()));
            }
        } finally { store.delete(FileStore.local(dir)); }
    }

    @Test public void extractionOverFourGiBUsesLongByteCounts() throws Exception {
        long expected = (4L << 30) + (16L << 20);
        org.junit.Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("largeDiskTest")));
        org.junit.Assume.assumeTrue(context.getCacheDir().getUsableSpace() > expected + (128L << 20));
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "extract-over-four-").toFile();
        FileStore store = new FileStore(context);
        try {
            var member = new ByteArrayOutputStream();
            byte[] zeros = new byte[128 * 1024];
            zeros[0] = 42;
            zeros[zeros.length - 1] = 17;
            try (var gzip = new java.util.zip.GZIPOutputStream(member)) {
                for (int i = 0; i < 128; i++) gzip.write(zeros);
            }
            File archive = new File(dir, "large.bin.gz");
            try (var out = new BufferedOutputStream(new FileOutputStream(archive))) {
                for (long offset = 0; offset < expected; offset += 16L << 20) member.writeTo(out);
            }
            File output = store.extract(List.of(FileStore.local(archive)), FileStore.local(dir), "out").file;
            try (var result = new RandomAccessFile(new File(output, "large.bin"), "r")) {
                assertEquals(expected, result.length());
                result.seek(4L << 30);
                assertEquals(42, result.read());
                result.seek(expected - 1);
                assertEquals(17, result.read());
            }
        } finally { store.delete(FileStore.local(dir)); }
    }

}
