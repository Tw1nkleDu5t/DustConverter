package com.stardust.musicconverter;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Auto-discovery of encrypted tracks inside a user-authorized folder or picked files. */
final class MediaLibrary {
    /** Extensions worth a magic sniff when the user turns on deep sniffing. */
    private static final java.util.Set<String> SNIFF_EXTS = new java.util.HashSet<>(
            java.util.Arrays.asList(".bin", ".dat", ".nc", ".mflac", ".mgg",
                    ".encrypted", ".bak", ".tmp"));
    /** Safety caps for the directory walk; exceeding them flags the list as truncated. */
    static final int MAX_DEPTH = 20;
    static final int MAX_NODES = 50000;

    static final class Item {
        Uri uri;
        Uri rootUri;          // authorized tree this item came from
        String name;
        String relPath = "";
        long size;
        NcmCore.Track track;
        Bitmap thumb;
        String status = "待转换";   // 待转换 / 已完成 / 已跳过 / 失败
        String detail = "";
        boolean selected = true;
        String outputHint = "";
        String originLabel = "";
        String sourceHash = "";   // first 256KB SHA-256, for renamed-file recognition
        String convertedKey = ""; // canonical key in ConvertedLog
        Uri outputUri;            // restored from ConvertedLog
        String outputPath = "";
        String outputMime = "audio/flac";
        String formatLabel = "";
        long outputSize;
        boolean enriched = false; // metadata/cover decoded
        boolean magicSniffed = false;
    }

    interface ScanProgress {
        void onProgress(String text);
    }

    static List<Item> scanTree(Context ctx, Uri treeUri, ScanProgress cb) throws Exception {
        return scanTree(ctx, treeUri, cb, false);
    }

    static List<Item> scanTree(Context ctx, Uri treeUri, ScanProgress cb, boolean deepSniff) throws Exception {
        List<Item> items = scanTreeFast(ctx, treeUri, cb, deepSniff);
        for (Item it : items) enrich(ctx, it);
        return items;
    }

    /** Phase 1: enumerate paths only — instant list even with thousands of tracks. */
    static List<Item> scanTreeFast(Context ctx, Uri treeUri, ScanProgress cb, boolean deepSniff) throws Exception {
        return scanTreeFast(ctx, treeUri, cb, deepSniff, null);
    }

    /** stats[0] = nodes visited, stats[1] = 1 when the safety cap truncated the walk. */
    static List<Item> scanTreeFast(Context ctx, Uri treeUri, ScanProgress cb, boolean deepSniff,
                                   int[] stats) throws Exception {
        List<Item> items = new ArrayList<>();
        String rootId = SafFs.rootId(treeUri);
        int[] counter = stats != null && stats.length >= 2 ? stats : new int[2];
        walk(ctx, treeUri, rootId, "", items, cb, 0, counter, deepSniff);
        return items;
    }

    /** Phase 2: decode metadata + cover for a single item, off the UI thread. */
    static void enrich(Context ctx, Item it) {
        if (it == null || it.enriched) return;
        try {
            it.track = inspectUri(ctx, it.uri);
            it.thumb = thumb(ctx, it.track, 140);
            if (!OtherFormats.isCandidateName(it.name)) {
                it.detail = "按文件头识别为加密音频";
                it.magicSniffed = true;
            }
        } catch (Exception e) {
            it.status = "读取失败";
            it.detail = e.getMessage();
        }
        it.enriched = true;
    }

    private static void walk(Context ctx, Uri treeUri, String dirId, String prefix,
                             List<Item> out, ScanProgress cb, int depth, int counter[],
                             boolean deepSniff) throws Exception {
        if (depth > MAX_DEPTH || counter[0] > MAX_NODES) {
            if (counter.length >= 2) counter[1] = 1;
            return;
        }
        for (SafFs.Node n : SafFs.list(ctx, treeUri, dirId)) {
            if (counter[0]++ > MAX_NODES) {
                if (counter.length >= 2) counter[1] = 1;
                return;
            }
            if (n.isDir()) {
                String nextPrefix = prefix.isEmpty() ? n.name : prefix + "/" + n.name;
                if (cb != null) cb.onProgress("正在发现：" + nextPrefix);
                walk(ctx, treeUri, n.docId, nextPrefix, out, cb, depth + 1, counter, deepSniff);
            } else if (n.name != null && isCandidate(ctx, n, deepSniff)) {
                Item it = new Item();
                it.uri = n.uri;
                it.rootUri = treeUri;
                it.name = n.name;
                it.relPath = prefix;
                it.size = n.size;
                out.add(it);
            }
        }
    }

    /** Extension match, plus magic sniff for renamed files when deep sniff is on. */
    private static boolean isCandidate(Context ctx, SafFs.Node n, boolean deepSniff) {
        if (OtherFormats.isCandidateName(n.name)) return true;
        if (!deepSniff) return false;
        String lower = n.name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String ext = dot < 0 ? "" : lower.substring(dot);
        if (!ext.isEmpty() && !SNIFF_EXTS.contains(ext)) return false;
        try (InputStream in = ctx.getContentResolver().openInputStream(n.uri)) {
            if (in == null) return false;
            byte[] head = new byte[16];
            int got = 0;
            while (got < head.length) {
                int r = in.read(head, got, head.length - got);
                if (r <= 0) break;
                got += r;
            }
            return got == head.length && OtherFormats.magicMatches(head);
        } catch (Exception ignored) {
            return false;
        }
    }

    static Item fromPickedFile(Context ctx, Uri uri) {
        Item it = new Item();
        it.uri = uri;
        it.name = displayName(ctx, uri);
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r")) {
            it.size = pfd != null ? pfd.getStatSize() : 0;
        } catch (Exception ignored) {}
        try {
            it.track = inspectUri(ctx, uri);
            it.thumb = thumb(ctx, it.track, 140);
        } catch (Exception e) {
            it.status = "读取失败";
            it.detail = e.getMessage();
        }
        it.enriched = true;
        return it;
    }

    static String displayName(Context ctx, Uri uri) {
        try (Cursor c = ctx.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {}
        return "未命名";
    }

    /** Zero-copy inspection via seekable file descriptor; falls back to cache copy. */
    static NcmCore.Track inspectUri(Context ctx, Uri uri) throws Exception {
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) throw new Exception("无法打开文件");
            try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                FileChannel ch = fis.getChannel();
                String name = displayName(ctx, uri);
                try {
                    return OtherFormats.inspectAny(ch, name);
                } catch (java.io.IOException seekFail) {
                    // Some providers expose a non-seekable pipe; buffer to private cache.
                    File tmp = File.createTempFile("ev-inspect-", ".bin", ctx.getCacheDir());
                    try {
                        try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                             OutputStream out = new FileOutputStream(tmp)) {
                            byte[] buf = new byte[64 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        }
                        try (FileInputStream tfis = new FileInputStream(tmp)) {
                            NcmCore.Track t = OtherFormats.inspectAny(tfis.getChannel(), name);
                            t.source = null;
                            return t;
                        }
                    } finally {
                        tmp.delete();
                    }
                }
            }
        }
    }

    static Bitmap thumb(Context ctx, NcmCore.Track t, int dp) {
        if (t == null || t.cover == null || t.cover.length < 16) return null;
        try {
            int px = Math.max(1, (int) (dp * ctx.getResources().getDisplayMetrics().density));
            // Decode near the target size instead of a fixed sample, so large covers do not
            // allocate multi-MB bitmaps per track across a long list.
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(t.cover, 0, t.cover.length, bounds);
            int sample = 1;
            int halfW = bounds.outWidth / 2, halfH = bounds.outHeight / 2;
            while (halfW / sample >= px && halfH / sample >= px) sample *= 2;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            Bitmap b = BitmapFactory.decodeByteArray(t.cover, 0, t.cover.length, o);
            if (b == null) return null;
            if (b.getWidth() > px || b.getHeight() > px) {
                float scale = Math.min((float) px / b.getWidth(), (float) px / b.getHeight());
                Bitmap scaled = Bitmap.createScaledBitmap(b, Math.max(1, (int) (b.getWidth() * scale)),
                        Math.max(1, (int) (b.getHeight() * scale)), true);
                if (scaled != b) b.recycle();
                b = scaled;
            }
            return b;
        } catch (OutOfMemoryError | Exception ignored) {
            return null;
        }
    }

}
