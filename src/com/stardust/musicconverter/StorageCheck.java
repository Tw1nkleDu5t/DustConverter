package com.stardust.musicconverter;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.net.Uri;
import android.os.StatFs;
import android.provider.DocumentsContract;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pre-flight storage check for SAF directory trees. Maps a tree document id
 * (e.g. "primary:Music" or "1234-ABCD:Music") to its mount point and reads free space.
 * When the mapping is unavailable, returns -1 and never blocks conversion.
 */
final class StorageCheck {
    static final class Space {
        long available = -1;
        String label = "";
        boolean known() { return available >= 0; }
    }

    static Space inspect(Context ctx, Uri treeUri) {
        Space s = new Space();
        if (treeUri == null) return s;
        String id = "";
        try { id = DocumentsContract.getTreeDocumentId(treeUri); } catch (Exception ignored) {}
        int colon = id.indexOf(':');
        String vol = colon > 0 ? id.substring(0, colon) : "";
        String path = colon > 0 ? id.substring(colon + 1) : id;
        s.label = ("primary".equalsIgnoreCase(vol) ? "内部存储" : vol.isEmpty() ? "目标存储" : "SD 卡 " + vol)
                + (path.isEmpty() ? "" : " / " + path);

        List<String> cands = new ArrayList<>();
        if ("primary".equalsIgnoreCase(vol)) {
            cands.add("/storage/emulated/0");
        } else if (!vol.isEmpty()) {
            cands.add("/storage/" + vol);
            cands.add("/mnt/media_rw/" + vol);
            File[] externals = ctx.getExternalFilesDirs(null);
            if (externals != null) {
                for (File f : externals) {
                    if (f == null) continue;
                    String p = f.getAbsolutePath();
                    int idx = p.indexOf("/storage/" + vol);
                    if (idx >= 0) {
                        String root = p.substring(0, idx + ("/storage/" + vol).length());
                        if (!cands.contains(root)) cands.add(root);
                    }
                }
            }
        }
        for (String c : cands) {
            long avail = statAvailable(c);
            if (avail > 0) {
                s.available = avail;
                return s;
            }
        }
        return s;
    }

    private static long statAvailable(String path) {
        try {
            StatFs st = new StatFs(path);
            return st.getAvailableBytes();
        } catch (Exception ignored) {
            return -1;
        }
    }

    /** Estimated bytes needed for a batch, including tag/cover overhead. */
    static long estimate(List<MediaLibrary.Item> items) {
        long sum = 0;
        for (MediaLibrary.Item it : items) {
            if (!it.selected || it.track == null) continue;
            long audio = Math.max(1L, it.track.audioSize);
            sum += (long) (audio * 1.06) + 128 * 1024L;
        }
        return sum;
    }

    /** Returns true if a confirmation dialog was shown; otherwise proceeds immediately. */
    static boolean confirmIfTight(Activity act, long need, Uri outUri, final Runnable proceed) {
        Space sp = inspect(act.getApplicationContext(), outUri);
        if (!sp.known()) return false;
        long safeAvail = (long) (sp.available * 0.95);
        if (need <= safeAvail) return false;
        new AlertDialog.Builder(act)
                .setTitle("存储空间可能不足")
                .setMessage("本次预计需要 " + fmt(need) + "，\n" + sp.label
                        + " 当前仅剩 " + fmt(sp.available)
                        + "。\n\n建议先清理空间或改选另一张存储卡，否则可能在写入中途失败。仍要继续吗？")
                .setNegativeButton("先不转换", null)
                .setPositiveButton("仍然继续", new AlertDialog.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        proceed.run();
                    }
                }).show();
        return true;
    }

    /** Pre-flight check when outputs stay in each track's own remembered root. */
    static boolean confirmIfTightSplit(Activity act, List<MediaLibrary.Item> items,
                                       Uri fallbackRoot, final Runnable proceed) {
        Map<Uri, Long> needByRoot = new HashMap<>();
        for (MediaLibrary.Item it : items) {
            if (!it.selected || it.track == null) continue;
            Uri root = it.rootUri != null ? it.rootUri : fallbackRoot;
            if (root == null) continue;
            long audio = Math.max(1L, it.track.audioSize);
            long need = (long) (audio * 1.06) + 128 * 1024L;
            Long prev = needByRoot.get(root);
            needByRoot.put(root, (prev == null ? 0L : prev) + need);
        }
        Uri worstUri = null;
        long worstMargin = Long.MAX_VALUE;
        long worstNeed = 0;
        for (Map.Entry<Uri, Long> e : needByRoot.entrySet()) {
            Space sp = inspect(act.getApplicationContext(), e.getKey());
            if (!sp.known()) continue;
            long margin = (long) (sp.available * 0.95) - e.getValue();
            if (margin < worstMargin) {
                worstMargin = margin;
                worstUri = e.getKey();
                worstNeed = e.getValue();
            }
        }
        if (worstUri == null || worstMargin >= 0) return false;
        Space sp = inspect(act.getApplicationContext(), worstUri);
        new AlertDialog.Builder(act)
                .setTitle("存储空间可能不足")
                .setMessage("本次预计需要 " + fmt(worstNeed) + "，\n" + sp.label
                        + " 当前仅剩 " + fmt(sp.available)
                        + "。\n\n建议先清理空间或改选另一张存储卡，否则可能在写入中途失败。仍要继续吗？")
                .setNegativeButton("先不转换", null)
                .setPositiveButton("仍然继续", new AlertDialog.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        proceed.run();
                    }
                }).show();
        return true;
    }

    static String fmt(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024)
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
