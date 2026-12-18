package com.dualstack.lab;

import android.net.Uri;
import android.provider.DocumentsContract;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.dualstack.lab.ExternalTreeMove.Grant;
import com.dualstack.lab.FileStore.Node;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class ExternalTreeMoveInstrumentedTest {
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final String FROM = "primary:Android/data/org.example/files";
    private static final String TO = "primary:Download";
    private static final String NAME = "video 1.mp4";
    private static final String SOURCE = FROM + "/" + NAME;

    private static Uri tree(String id) { return DocumentsContract.buildTreeDocumentUri(AUTHORITY, id); }
    private static Uri doc(String tree, String id) {
        return DocumentsContract.buildDocumentUriUsingTree(tree(tree), id);
    }
    private static Grant rw(String id) { return new Grant(tree(id), true, true); }

    @Test public void keepsSameTreeAndHandlesVolumeRootParent() {
        Uri source = doc("primary:", "primary:" + NAME);
        var route = ExternalTreeMove.resolve("primary:" + NAME, source, TO, doc("primary:", TO), List.of());
        assertNotNull(route);
        assertEquals(source, route.source());
        assertEquals(doc("primary:", "primary:"), route.parent());
        assertEquals(doc("primary:", TO), route.target());
    }

    @Test public void twoGrantsCanMoveInBothDirectionsWithAFileEndpoint() {
        var grants = List.of(rw("primary:"), rw(TO), rw(FROM));
        var intoDownloads = ExternalTreeMove.resolve(SOURCE, doc(FROM, SOURCE), TO, null, grants);
        assertNotNull(intoDownloads);
        assertEquals(doc(TO, TO), intoDownloads.target());
        assertEquals(doc(FROM, FROM), intoDownloads.parent());
        String download = TO + "/" + NAME;
        var back = ExternalTreeMove.resolve(download, null, FROM, doc(FROM, FROM), grants);
        assertNotNull(back);
        assertEquals(doc(TO, download), back.source());
        assertEquals(doc(TO, TO), back.parent());
        assertEquals(doc(FROM, FROM), back.target());
    }

    @Test public void requiresReadAndWriteOnBothPersistedTrees() {
        Uri source = doc(FROM, SOURCE), target = doc(TO, TO);
        for (boolean read : new boolean[]{true, false}) {
            assertNull(ExternalTreeMove.resolve(SOURCE, source, TO, target,
                    List.of(new Grant(tree(FROM), read, !read), rw(TO))));
            assertNull(ExternalTreeMove.resolve(SOURCE, source, TO, null,
                    List.of(rw(FROM), new Grant(tree(TO), read, !read))));
        }
        assertNull(ExternalTreeMove.resolve(SOURCE, source, TO, target, List.of(rw(TO))));
        assertNull(ExternalTreeMove.resolve(SOURCE, source, TO, null, List.of(rw(FROM))));
        assertNull(ExternalTreeMove.resolve(SOURCE, source, TO, target, List.of(rw("primary:"), rw(FROM))));
        assertNull(ExternalTreeMove.resolve(SOURCE, null, TO, target, List.of(rw(SOURCE), rw(TO))));
    }

    @Test public void neverUsesAPrefixLookalikeOrEscapesTheGrantedParent() {
        var grants = List.of(rw(FROM), rw(TO));
        assertNull(ExternalTreeMove.resolve(SOURCE, doc(FROM, SOURCE), TO + "s", null, grants));
        assertNull(ExternalTreeMove.resolve(SOURCE, doc(FROM, SOURCE), TO, doc(FROM, TO), grants));
        assertNull(ExternalTreeMove.resolve(FROM, doc(FROM, FROM), TO, doc(TO, TO), grants));
        assertNull(ExternalTreeMove.resolve(SOURCE, doc(FROM, SOURCE), SOURCE + "/inside", null, grants));
        String other = "ABCD-1234:Download";
        assertNull(ExternalTreeMove.resolve(SOURCE, doc(FROM, SOURCE), other, doc(other, other),
                List.of(rw(FROM), rw(other))));
        for (String invalid : List.of("/../x", "/./x", "//x", "/x/", "/a\\b", "/x\0y")) {
            assertNull(ExternalTreeMove.resolve(SOURCE, doc(FROM, SOURCE), TO + invalid, null, grants));
        }
    }

    @Test public void rejectsOtherUsersAndNonTreePermissions() {
        Uri source = doc(FROM, SOURCE);
        var grants = List.of(rw(FROM), rw(TO));
        for (String authority : List.of("10@" + AUTHORITY, "other.documents.provider")) {
            Uri other = source.buildUpon().encodedAuthority(authority).build();
            assertNull(ExternalTreeMove.resolve(SOURCE, other, TO, null, grants));
            Uri permission = tree(TO).buildUpon().encodedAuthority(authority).build();
            assertNull(ExternalTreeMove.resolve(SOURCE, source, TO, null,
                    List.of(rw(FROM), new Grant(permission, true, true))));
        }
        assertNull(ExternalTreeMove.resolve(SOURCE, source, TO, null,
                List.of(rw(FROM), new Grant(doc(TO, TO), true, true))));
        assertNull(ExternalTreeMove.resolve(SOURCE, source, TO, null,
                List.of(rw(FROM), new Grant(DocumentsContract.buildDocumentUri(AUTHORITY, TO), true, true))));
    }

    @Test public void resultUsesDestinationGrantAndAmbiguousResultsAreErrors() throws Exception {
        var route = ExternalTreeMove.resolve(SOURCE, doc(FROM, SOURCE), TO, doc(TO, TO), List.of(rw(FROM), rw(TO)));
        assertNotNull(route);
        String output = TO + "/" + NAME;
        assertEquals(doc(TO, output), ExternalTreeMove.confirmedUri(route, NAME, doc(FROM, output)));
        assertThrows(IOException.class, () -> ExternalTreeMove.confirmedUri(route, NAME, null));
        assertThrows(IOException.class, () -> ExternalTreeMove.confirmedUri(route, NAME, tree(output)));
        assertThrows(IOException.class, () -> ExternalTreeMove.confirmedUri(route, NAME, doc(FROM, SOURCE)));
        assertThrows(IOException.class, () -> ExternalTreeMove.confirmedUri(route, NAME,
                DocumentsContract.buildDocumentUri("other.documents.provider", output)));
    }

    @Test public void ineligiblePrivateAndRootInputsAreLeftAlone() throws Exception {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var store = new FileStore(context);
        var path = Files.createTempFile(context.getCacheDir().toPath(), "move-guard-", ".txt");
        byte[] bytes = {2, 5, 8};
        try {
            Files.write(path, bytes);
            Node target = new Node("Download", null, doc(TO, TO), true, false, 0, 0);
            assertNull(ExternalTreeMove.tryMove(store, FileStore.local(path.toFile()), target));
            assertNull(ExternalTreeMove.tryMove(store, FileStore.local(path.toFile(), true), target));
            assertArrayEquals(bytes, Files.readAllBytes(path));
        } finally {
            Files.deleteIfExists(path);
        }
    }
}
