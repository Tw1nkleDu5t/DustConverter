package com.stardust.musicconverter;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.util.ArrayList;
import java.util.List;

/** Storage Access Framework helper built on platform DocumentsContract (no AndroidX). */
final class SafFs {
    static final class Node {
        String docId;
        String name;
        String mime;
        long size;
        Uri uri;

        boolean isDir() { return DocumentsContract.Document.MIME_TYPE_DIR.equals(mime); }
    }

    static String rootId(Uri treeUri) {
        return DocumentsContract.getTreeDocumentId(treeUri);
    }

    static Uri docUri(Uri treeUri, String docId) {
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
    }

    static List<Node> list(Context ctx, Uri treeUri, String parentId) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId);
        List<Node> out = new ArrayList<>();
        String[] cols = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        };
        try (Cursor c = cr.query(children, cols, null, null, null)) {
            if (c == null) return out;
            while (c.moveToNext()) {
                Node n = new Node();
                n.docId = c.getString(0);
                n.name = c.getString(1);
                n.mime = c.getString(2);
                n.size = c.getLong(3);
                n.uri = docUri(treeUri, n.docId);
                out.add(n);
            }
        }
        return out;
    }

    static Node findChild(Context ctx, Uri treeUri, String parentId, String name) throws Exception {
        for (Node n : list(ctx, treeUri, parentId)) {
            if (name.equals(n.name)) return n;
        }
        return null;
    }

    static Node ensureDir(Context ctx, Uri treeUri, String parentId, String name) throws Exception {
        Node found = findChild(ctx, treeUri, parentId, name);
        if (found != null) return found.isDir() ? found : null;
        Uri created = DocumentsContract.createDocument(ctx.getContentResolver(),
                docUri(treeUri, parentId), DocumentsContract.Document.MIME_TYPE_DIR, name);
        if (created == null) return null;
        Node n = new Node();
        n.docId = DocumentsContract.getDocumentId(created);
        n.name = name;
        n.mime = DocumentsContract.Document.MIME_TYPE_DIR;
        n.uri = created;
        return n;
    }

    /** Create a new file; callers handle existing files explicitly. */
    static Node createFile(Context ctx, Uri treeUri, String parentId, String name, String mime) throws Exception {
        Uri created = DocumentsContract.createDocument(ctx.getContentResolver(),
                docUri(treeUri, parentId), mime, name);
        if (created == null) return null;
        Node n = new Node();
        n.docId = DocumentsContract.getDocumentId(created);
        n.name = name;
        n.mime = mime;
        n.uri = created;
        // Some providers silently rename on a name collision ("x (1).flac"); report the
        // real display name and size so records and reports match what is on disk.
        try (Cursor c = ctx.getContentResolver().query(created, new String[]{
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                if (!c.isNull(0)) {
                    String actual = c.getString(0);
                    if (actual != null && !actual.isEmpty()) n.name = actual;
                }
                if (!c.isNull(1)) n.size = c.getLong(1);
            }
        } catch (Exception ignored) {}
        return n;
    }

    /** Reported size of a document, or -1 when the provider does not expose it. */
    static long sizeOf(Context ctx, Uri docUri) {
        try (Cursor c = ctx.getContentResolver().query(docUri,
                new String[]{DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {}
        return -1;
    }

    static boolean delete(Context ctx, Uri docUri) {
        try {
            return DocumentsContract.deleteDocument(ctx.getContentResolver(), docUri);
        } catch (Exception e) {
            return false;
        }
    }
}
