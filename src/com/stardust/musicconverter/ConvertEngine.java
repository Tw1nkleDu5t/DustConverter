package com.stardust.musicconverter;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Background conversion queue with byte-level progress, explainable trace and transactional writes. */
final class ConvertEngine {
    static final class Step {
        final String title;
        final String detail;
        final boolean ok;
        final long ms;
        Step(String title, String detail, boolean ok, long ms) {
            this.title = title; this.detail = detail; this.ok = ok; this.ms = ms;
        }
    }

    static final class Result {
        MediaLibrary.Item item;
        String status = "已完成";
        String message = "";
        String outputPath = "";
        Uri outputUri;
        String outputMime = "audio/flac";
        String formatLabel = "";
        long outputSize;
        final List<Step> steps = new ArrayList<>();
    }

    static final class Report {
        int ok, skipped, failed;
        final List<Result> results = new ArrayList<>();
    }

    interface Listener {
        void onStart(int index, int total, String name);
        void onProgress(int index, int total, String name, int itemPercent,
                        int totalPercent, long speedBps, long etaSec);
        void onItem(Result r, int done, int total);
        void onFinish(Report report);
    }

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();

    static void run(final Context ctx, final List<MediaLibrary.Item> items,
                    final SmartOrganizer.Plan plan, final Uri fallbackRoot,
                    final Uri overrideRoot, final Listener listener) {
        final Handler ui = new Handler(Looper.getMainLooper());
        POOL.execute(new Runnable() {
            @Override public void run() {
                final Report report = new Report();
                final List<ConvertedLog.Pending> pending = new ArrayList<>();
                final List<MediaLibrary.Item> queue = new ArrayList<>();
                final List<Long> weights = new ArrayList<>();
                long sumBytes = 0;
                for (MediaLibrary.Item it : items) {
                    if (!it.selected) continue;
                    // Unparsed items stay in the queue so they are reported as failures
                    // instead of silently disappearing from the batch.
                    queue.add(it);
                    long w = it.track != null ? Math.max(1L, it.track.audioSize) : 1L;
                    weights.add(w);
                    sumBytes += w;
                }
                final int total = queue.size();
                final long totalBytes = sumBytes;
                long doneBytes = 0;
                for (int i = 0; i < total; i++) {
                    final MediaLibrary.Item it = queue.get(i);
                    final int idx = i + 1;
                    final long baseBytes = doneBytes;
                    final long itemBytes = weights.get(i);
                    final String title = it.track != null ? it.track.displayTitle() : it.name;
                    ui.post(new Runnable() {
                        @Override public void run() { listener.onStart(idx, total, title); }
                    });
                    if (it.track == null) {
                        // Never let an unparsed track vanish from the report.
                        final Result fr = new Result();
                        fr.item = it;
                        fr.status = "失败";
                        fr.message = !it.enriched ? "文件尚未解析完成，请稍后重试"
                                : (it.detail == null || it.detail.isEmpty() ? "无法解析此文件" : it.detail);
                        fr.steps.add(new Step("① 识别容器与密钥", fr.message, false, 0));
                        report.results.add(fr);
                        report.failed++;
                        doneBytes += itemBytes;
                        it.status = fr.status;
                        it.detail = fr.message;
                        final int failedCount = idx;
                        ui.post(new Runnable() {
                            @Override public void run() { listener.onItem(fr, failedCount, total); }
                        });
                        continue;
                    }
                    final long[] started = {System.currentTimeMillis()};
                    final long[] lastEmit = {0};
                    final ProgressBridge bridge = new ProgressBridge() {
                        @Override public void onItemProgress(final int itemPct) {
                            final long now = System.currentTimeMillis();
                            if (lastEmit[0] != 0 && now - lastEmit[0] < 70 && itemPct < 100) return;
                            final long elapsed = Math.max(1, now - started[0]);
                            lastEmit[0] = now;
                            final double curBytes = baseBytes + itemBytes * (itemPct / 100.0);
                            final int totalPct = (int) Math.min(100, Math.round(curBytes * 100.0 / Math.max(1, totalBytes)));
                            final long speed = Math.max(1L, (long) ((curBytes - baseBytes) * 1000.0 / elapsed));
                            final long eta = Math.max(0L, (long) ((totalBytes - curBytes) / speed));
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    listener.onProgress(idx, total, title,
                                            itemPct, totalPct, speed, eta);
                                }
                            });
                        }
                    };
                    Uri root = overrideRoot != null ? overrideRoot
                            : (it.rootUri != null ? it.rootUri : fallbackRoot);
                    final Result r = process(ctx, it, plan, root, bridge);
                    report.results.add(r);
                    if ("已完成".equals(r.status) || "已跳过".equals(r.status)) {
                        pending.add(new ConvertedLog.Pending(it, r));
                        // Flush periodically so a kill mid-batch cannot lose the whole log,
                        // while still cutting the number of full-log writes by ~20x.
                        if (pending.size() >= 20) {
                            try { ConvertedLog.rememberAll(ctx, pending); } catch (Exception ignored) {}
                            pending.clear();
                        }
                    }
                    if ("已完成".equals(r.status)) report.ok++;
                    else if ("已跳过".equals(r.status)) report.skipped++;
                    else report.failed++;
                    doneBytes += itemBytes;
                    it.status = r.status;
                    it.detail = r.message;
                    it.outputHint = r.outputPath;
                    final int doneCount = idx;
                    ui.post(new Runnable() {
                        @Override public void run() { listener.onItem(r, doneCount, total); }
                    });
                }
                // Persist the whole batch once, before the UI reloads the log.
                try { ConvertedLog.rememberAll(ctx, pending); } catch (Exception ignored) {}
                ui.post(new Runnable() {
                    @Override public void run() { listener.onFinish(report); }
                });
            }
        });
    }

    interface ProgressBridge {
        void onItemProgress(int percent);
    }

    private static Result process(Context ctx, MediaLibrary.Item item,
                                  SmartOrganizer.Plan plan, Uri treeUri, ProgressBridge bridge) {
        Result r = new Result();
        r.item = item;
        NcmCore.Track t = item.track;
        long t0 = System.nanoTime();

        // Step 1: container & key
        r.steps.add(new Step("① 识别容器与密钥", containerDetail(t), true, ms(t0)));
        if (bridge != null) bridge.onItemProgress(2);

        // Step 2: metadata & cover
        String metaDetail = String.format(Locale.ROOT, "%s / %s · %s · %s",
                t.displayTitle(), t.displayArtist(), t.qualityLabel(),
                t.cover != null ? "含封面 " + (t.cover.length / 1024) + "KB" : "无内嵌封面");
        long t1 = System.nanoTime();
        r.steps.add(new Step("② 解析元数据与封面", metaDetail, t.warnings.isEmpty(), ms(t1)));
        if (bridge != null) bridge.onItemProgress(5);

        if (treeUri == null) {
            r.status = "失败";
            r.message = "没有可用的输出目录，请先在设置中授权";
            r.steps.add(new Step("⑤ 归档入库", r.message, false, 0));
            return r;
        }

        File cache = null;
        try {
            // Resolve destination folder rooted at the selected tree
            String parentId = SafFs.rootId(treeUri);
            List<String> folders = new ArrayList<>();
            if (plan.mode == 0) {
                // Same directory as source when source came from the authorized tree
                String[] segs = item.relPath == null ? new String[0] : item.relPath.split("/");
                for (String s : segs) {
                    if (s.isEmpty()) continue;
                    SafFs.Node d = SafFs.ensureDir(ctx, treeUri, parentId, s);
                    if (d == null) throw new Exception("无法在目标位置创建目录：" + s);
                    parentId = d.docId;
                }
            } else {
                folders = SmartOrganizer.archiveFolders(t, plan);
                for (String f : folders) {
                    SafFs.Node d = SafFs.ensureDir(ctx, treeUri, parentId, f);
                    if (d == null) throw new Exception("无法创建归档目录：" + f);
                    parentId = d.docId;
                }
            }

            String baseName = SmartOrganizer.buildFileName(t, plan);
            String ext = t.ext();
            String stem = baseName.substring(0, baseName.length() - ext.length());
            String finalName = baseName;
            String mime = t.mime();
            r.outputMime = mime;
            r.formatLabel = t.qualityLabel();

            // Step 3: decrypt audio into private cache (5% -> 82%)
            long t2 = System.nanoTime();
            cache = new File(ctx.getCacheDir(), "ev-" + System.nanoTime() + ext);
            try (InputStream in = ctx.getContentResolver().openInputStream(item.uri)) {
                if (in == null) throw new Exception("无法读取源文件");
                OtherFormats.convertAny(in, t, cache, plan.embedCover, new NcmCore.Progress() {
                    @Override public void onBytes(long done, long total) {
                        if (bridge != null && total > 0) {
                            int pct = 5 + (int) (77L * done / total);
                            bridge.onItemProgress(Math.min(82, pct));
                        }
                    }
                });
            }
            long audioMs = ms(t2);
            r.outputSize = cache.length();
            r.steps.add(new Step("③ 还原音频流",
                    r.formatLabel + " · " + (cache.length() / 1024) + " KB · " + restoreDetail(t),
                    true, audioMs));
            if (bridge != null) bridge.onItemProgress(84);

            // Step 4: tags & smart naming
            long t3 = System.nanoTime();
            boolean taggable = "flac".equals(t.format) || "mp3".equals(t.format);
            String tagInfo = t.preserveTags ? "保留音频自带标签"
                    : !taggable ? "仅音频（该容器不写标签）"
                    : (plan.embedCover && t.cover != null ? "ID3v2.3 / Vorbis Comment + 封面" : "ID3v2.3 / Vorbis Comment");
            r.steps.add(new Step("④ 智能命名与标签封装",
                    SmartOrganizer.smartTitle(t.displayTitle()) + " · " + tagInfo + " · " + baseName,
                    true, ms(t3)));
            if (bridge != null) bridge.onItemProgress(86);

            // Step 5: dedupe check & atomic commit (86% -> 100%)
            long t4 = System.nanoTime();
            java.util.Map<String, SafFs.Node> siblings = new java.util.HashMap<>();
            for (SafFs.Node n : SafFs.list(ctx, treeUri, parentId)) {
                if (n.name != null) siblings.put(n.name, n);
            }
            String fingerprint = quickHash(cache);
            for (int attempt = 0; attempt < 12; attempt++) {
                SafFs.Node existing = siblings.get(finalName);
                if (existing == null) break;
                if (plan.dedupe && SmartOrganizer.isDuplicate(cache.length(), fingerprint,
                        existing.size, quickHash(ctx, existing.uri))) {
                    r.status = "已跳过";
                    r.message = "目标位置已存在相同内容的音频，已自动去重";
                    r.outputPath = finalName;
                    r.outputUri = existing.uri;
                    r.outputSize = existing.size;
                    r.steps.add(new Step("⑤ 归档入库", "内容指纹一致，跳过重复写入", true, ms(t4)));
                    if (cache != null) cache.delete();
                    if (bridge != null) bridge.onItemProgress(100);
                    return r;
                }
                finalName = stem + " (" + (attempt + 2) + ")" + ext;
            }
            SafFs.Node existing = siblings.get(finalName);
            if (existing != null) {
                // Never silently overwrite a user's file after exhausting rename attempts.
                throw new Exception("目标目录同名文件过多，请清理后重试");
            }
            SafFs.Node target = SafFs.createFile(ctx, treeUri, parentId, finalName, mime);
            if (target == null) throw new Exception("无法在目标目录创建文件（请检查空间与权限）");
            // A provider may have renamed on collision; always report the real name.
            String writtenName = target.name == null || target.name.isEmpty() ? finalName : target.name;
            long expectSize = cache.length();
            try (OutputStream out = ctx.getContentResolver().openOutputStream(target.uri);
                 FileInputStream fin = new FileInputStream(cache)) {
                if (out == null) throw new Exception("无法写入目标文件");
                byte[] buf = new byte[64 * 1024];
                int n;
                long written = 0;
                long total = Math.max(1L, expectSize);
                while ((n = fin.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    written += n;
                    if (bridge != null) bridge.onItemProgress(86 + (int) (14L * written / total));
                }
                out.flush();
                if (written != expectSize) throw new Exception("写入字节数与预期不符");
            } catch (Exception we) {
                SafFs.delete(ctx, target.uri); // roll back the partial file
                throw we;
            }
            // Read back the committed size to confirm the provider persisted every byte.
            long committed = SafFs.sizeOf(ctx, target.uri);
            if (committed >= 0 && committed != expectSize) {
                SafFs.delete(ctx, target.uri);
                throw new Exception("写入校验失败，已回滚，请重试");
            }
            String sourceHint = " · 源文件保留";
            if (!plan.keepSource) {
                boolean removed = false;
                try { removed = DocumentsContract.deleteDocument(ctx.getContentResolver(), item.uri); }
                catch (Exception ignored) {}
                sourceHint = removed ? " · 已清理源文件" : " · 源文件清理失败（可手动删除）";
            }
            r.steps.add(new Step("⑤ 归档入库", "已写入：" + writtenName + sourceHint, true, ms(t4)));
            r.status = "已完成";
            r.message = "转换完成";
            r.outputPath = writtenName;
            r.outputUri = target.uri;
            if (bridge != null) bridge.onItemProgress(100);
        } catch (Exception e) {
            String msg = humanError(e.getMessage());
            r.status = "失败";
            r.message = msg;
            if (r.steps.isEmpty()) {
                r.steps.add(new Step("① 识别容器与密钥", msg, false, 0));
            } else {
                r.steps.add(new Step("⑤ 归档入库", msg, false, 0));
            }
            if (bridge != null) bridge.onItemProgress(100);
        } finally {
            if (cache != null) cache.delete();
        }
        return r;
    }

    /** Step ① text, per container. */
    private static String containerDetail(NcmCore.Track t) {
        String c = t.container;
        if (OtherFormats.C_NCM.equals(c))
            return "CTENFDAM 头校验通过 · AES-128-ECB 解封 · 生成 256 字节循环流";
        if (OtherFormats.C_KWM.equals(c)) return "yeelion-kuwo 头校验通过 · 8 字节密钥派生 32 字节掩码";
        if (OtherFormats.C_XM.equals(c)) return "ifmt 头校验通过 · 类型标记 " + t.formatLabel() + " · 逐字节减法还原";
        if (OtherFormats.C_MG3D.equals(c)) return "头部密钥搜索命中 · 32 字节十六进制密钥 · 逐字节相减";
        if (OtherFormats.C_UC.equals(c)) return "网易云缓存 · 全文件异或 0xA3";
        if (OtherFormats.C_TM.equals(c)) return "QQ iOS m4a · 还原被抹掉的 ftyp 文件头";
        return "QQ iOS mp3 · 明文透传";
    }

    /** Step ③ text, per transform. */
    private static String restoreDetail(NcmCore.Track t) {
        String c = t.container;
        if (OtherFormats.C_XM.equals(c)) return "(b - key) ^ 0xFF 还原";
        if (OtherFormats.C_MG3D.equals(c)) return "按密钥逐字节相减还原";
        if (OtherFormats.C_RAW.equals(c)) return "明文直接写出";
        return "256 字节掩码异或还原";
    }

    private static String humanError(String msg) {
        if (msg == null) return "发生未知错误，请重试";
        if (msg.contains("不是有效的 NCM")) return "这不是标准的 NCM 文件，或文件已损坏";
        if (msg.contains("不是受支持的加密音频")) return "暂不支持这种加密格式（QMC / KGM 等需要额外的密钥表）";
        if (msg.contains("密钥") || msg.contains("AES")) return "文件密钥区损坏，无法还原音频";
        if (msg.contains("音频格式")) return "音频流格式不受支持，可能是不兼容的新版本";
        if (msg.contains("权限") || msg.contains("无法创建") || msg.contains("无法写入"))
            return "没有写入权限或存储空间不足，请重新授权输出目录";
        return msg;
    }

    private static long ms(long t0) {
        return Math.max(1, (System.nanoTime() - t0) / 1_000_000L);
    }

    /** Fast content fingerprint: first 256KB SHA-256 (enough for tagged audio dedupe). */
    private static String quickHash(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            return hashHead(in);
        }
    }

    private static String quickHash(Context ctx, Uri uri) {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            return in == null ? "" : hashHead(in);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String hashHead(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[32 * 1024];
        long total = 0;
        int n;
        while (total < 256 * 1024 && (n = in.read(buf)) > 0) {
            md.update(buf, 0, n); total += n;
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }
}
