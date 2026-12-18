package com.dualstack.lab;

import android.content.ContentResolver;
import android.content.UriPermission;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import com.dualstack.lab.FileStore.Node;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** A null verdict is possible only before asking ExternalStorageProvider to move anything. */
final class ExternalTreeMove {
    private ExternalTreeMove() {}
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final String[] COLUMNS = { Document.COLUMN_DOCUMENT_ID, Document.COLUMN_FLAGS,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE };

    record Grant(Uri tree, boolean read, boolean write) {}
    record Route(Uri source, Uri parent, Uri target) {}

    static Node tryMove(FileStore store, Node source, Node target) throws IOException {
        if (source.root || target.root || source.container != null || target.container != null
                || !target.directory || source.uri == null && target.uri == null) return null;
        ContentResolver resolver = store.context().getContentResolver();
        Route route;
        try {
            String id = documentId(store, source), to = documentId(store, target);
            if (id == null || to == null || !leaf(id).equals(source.name)) return null;
            List<Grant> grants = new ArrayList<>();
            if (!sameTree(source.uri, target.uri)) {
                for (UriPermission permission : resolver.getPersistedUriPermissions())
                    grants.add(new Grant(permission.getUri(), permission.isReadPermission(), permission.isWritePermission()));
            }
            route = resolve(id, source.uri, to, target.uri, grants);
            if (route == null) return null;
            if (DocumentsContract.getDocumentId(route.parent).equals(to)) return source;
            if (!matches(resolver, route.source, source, Document.FLAG_SUPPORTS_MOVE)
                    || !matches(resolver, route.target, null, Document.FLAG_DIR_SUPPORTS_CREATE)) return null;
            if (!sameTree(source.uri, target.uri) && !matches(resolver, route.parent, null, 0)) return null;
            if (source.file != null && !source.directory
                    && !store.sameStorageObject(source, asDocument(source, route.source))) return null;
        } catch (IOException | RuntimeException unavailable) {
            // Expired grants, offline media and missing provider metadata can use the ordinary copy path.
            return null;
        }
        if (source.file != null) TransferGuard.requireSelection(source);
        if (target.file != null) TransferGuard.directory(target);
        Tasks.Progress.step(source.name);
        try {
            Uri result = DocumentsContract.moveDocument(resolver, route.source, route.parent, route.target);
            Uri output = confirmedUri(route, source.name, result);
            if (!matches(resolver, output, source, 0)) throw new IOException("移动后的文件信息不符");
            if (target.file == null) return asDocument(source, output);
            TransferGuard.directory(target);
            Node local = FileStore.local(new File(target.file, source.name));
            if (local.identity == null || local.directory != source.directory
                    || !local.directory && source.size >= 0 && local.size != source.size)
                throw new IOException("目标目录内的文件与移动结果不符");
            return local;
        } catch (IOException | RuntimeException ambiguous) {
            // A provider may have renamed the file before failing to report the new document.
            throw new IOException("系统未确认移动结果，请刷新来源与目标目录：" + source.name, ambiguous);
        }
    }

    private static Node asDocument(Node source, Uri uri) {
        return new Node(source.name, null, uri, source.directory, false, source.size, source.modified);
    }

    private static boolean matches(ContentResolver resolver, Uri uri, Node expected, int flag) {
        try (var row = resolver.query(uri, COLUMNS, null, null, null)) {
            if (row == null || !row.moveToFirst() || !DocumentsContract.getDocumentId(uri).equals(row.getString(0))
                    || (row.getInt(1) & flag) != flag || row.isNull(2)) return false;
            boolean folder = Document.MIME_TYPE_DIR.equals(row.getString(2));
            if (expected == null) return folder;
            return folder == expected.directory && expected.name.equals(row.getString(3))
                    && (folder || expected.size < 0 || !row.isNull(4) && expected.size == row.getLong(4));
        }
    }

    private static String documentId(FileStore store, Node node) throws IOException {
        if (node.uri != null) {
            if (node.file != null || !treeUri(node.uri, true)) return null;
            String id = DocumentsContract.getDocumentId(node.uri);
            return valid(id) ? id : null;
        }
        File file = node.file;
        if (file == null || !file.isAbsolute() || StorageNavigation.otherUserStorage(file)) return null;
        File exact = file.getCanonicalFile();
        if (StorageNavigation.otherUserStorage(exact)
                || !exact.getPath().equals(StorageNavigation.primaryPath(file))) return null;
        StorageManager manager = store.context().getSystemService(StorageManager.class);
        StorageVolume volume = manager == null ? null : manager.getStorageVolume(file);
        if (volume == null || !Environment.MEDIA_MOUNTED.equals(volume.getState())) return null;
        File root = volume.isPrimary() ? Environment.getExternalStorageDirectory()
                : Build.VERSION.SDK_INT >= 30 ? volume.getDirectory() : null;
        String volumeId = volume.isPrimary() ? "primary" : volume.getUuid();
        if (volumeId == null || root == null || !exact.toPath().startsWith(root.toPath())) return null;
        String id = volumeId + ":" + root.toPath().relativize(exact.toPath());
        return valid(id) ? id : null;
    }

    /** Existing tree documents keep their own grant. A file path needs a covering persisted tree. */
    static Route resolve(String id, Uri source, String to, Uri target, List<Grant> grants) {
        if (!valid(id) || !valid(to) || source == null && target == null
                || !volume(id).equals(volume(to)) || leaf(id).isEmpty() || contains(id, to)) return null;
        int slash = id.lastIndexOf('/');
        String from = slash < 0 ? volume(id) : id.substring(0, slash);
        boolean shared = sameTree(source, target);
        Uri fromTree = grantFor(source, id, from, grants, shared);
        Uri toTree = grantFor(target, to, to, grants, shared);
        if (fromTree == null || toTree == null) return null;
        return new Route(DocumentsContract.buildDocumentUriUsingTree(fromTree, id),
                DocumentsContract.buildDocumentUriUsingTree(fromTree, from),
                DocumentsContract.buildDocumentUriUsingTree(toTree, to));
    }

    private static Uri grantFor(Uri document, String id, String directory, List<Grant> grants, boolean shared) {
        String required = null;
        if (document != null) {
            if (!treeUri(document, true) || !id.equals(DocumentsContract.getDocumentId(document))) return null;
            required = DocumentsContract.getTreeDocumentId(document);
            if (!valid(required) || !contains(required, directory)) return null;
            if (shared) return document;
        }
        Uri best = null;
        int length = -1;
        for (Grant grant : grants) {
            if (!grant.read || !grant.write || !treeUri(grant.tree, false)) continue;
            String tree = DocumentsContract.getTreeDocumentId(grant.tree);
            if (valid(tree) && (required == null || required.equals(tree)) && contains(tree, directory)
                    && tree.length() > length) {
                best = grant.tree;
                length = tree.length();
            }
        }
        return best;
    }

    private static boolean treeUri(Uri uri, boolean document) {
        if (uri == null || !"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getAuthority())
                || uri.getQuery() != null || uri.getFragment() != null) return false;
        List<String> parts = uri.getPathSegments();
        return parts.size() == (document ? 4 : 2) && "tree".equals(parts.get(0))
                && (!document || "document".equals(parts.get(2)));
    }

    private static boolean sameTree(Uri a, Uri b) {
        return treeUri(a, true) && treeUri(b, true)
                && DocumentsContract.getTreeDocumentId(a).equals(DocumentsContract.getTreeDocumentId(b));
    }

    private static boolean valid(String id) {
        if (id == null || id.indexOf(':') <= 0 || id.indexOf('\\') >= 0 || id.indexOf('\0') >= 0) return false;
        String volume = volume(id);
        if (!volume.matches("[a-zA-Z0-9_-]+:")) return false;
        if (id.equals(volume)) return true;
        for (String part : id.substring(volume.length()).split("/", -1))
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        return true;
    }

    private static String volume(String id) { return id.substring(0, id.indexOf(':') + 1); }
    private static String leaf(String id) { return id.substring(Math.max(id.indexOf(':'), id.lastIndexOf('/')) + 1); }
    private static boolean contains(String parent, String id) {
        return parent.equals(id) || id.startsWith(parent.equals(volume(parent)) ? parent : parent + "/");
    }

    static Uri confirmedUri(Route route, String name, Uri result) throws IOException {
        String parent = DocumentsContract.getDocumentId(route.target);
        String expected = parent + (parent.equals(volume(parent)) ? "" : "/") + name;
        if (result == null || !"content".equals(result.getScheme()) || !AUTHORITY.equals(result.getAuthority())
                || result.getQuery() != null || result.getFragment() != null)
            throw new IOException("系统未返回有效的移动结果");
        List<String> path = result.getPathSegments();
        if (!(treeUri(result, true) || path.size() == 2 && "document".equals(path.get(0)))
                || !expected.equals(DocumentsContract.getDocumentId(result))) throw new IOException("系统返回的目标路径不符");
        // DocumentsProvider builds a move result using the source tree, even across grants.
        return DocumentsContract.buildDocumentUriUsingTree(route.target, expected);
    }
}
