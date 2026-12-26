package com.stardust.musicconverter;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Remembers which source tracks have already been converted, so reopening the app
 * shows "已转换 · ▶ 试听" instead of "待转换", and one-tap conversion only picks up new files.
 * Supports configurable auto-expiry of records and per-track / bulk manual deletion.
 * Only records are removed — never the generated audio files.
 */
final class ConvertedLog {
    static final class Entry {
        String key;
        String sourceUri = "";
        String sourceName = "";
        long sourceSize;
        String sourceHash = "";
        String outputUri = "";
        String outputPath = "";
        String outputMime = "audio/flac";
        String formatLabel = "";
        long outputSize;
        long convertedAt;
    }

    static final int TTL_NEVER = 0;
    static final int[] TTL_OPTIONS = {0, 7, 30, 90, 180};
    private static final int DEFAULT_TTL_DAYS = 90;
    private static final String PREF = "chenzhuanyin_prefs";
    private static final String K_LOG = "converted_log_v1";
    private static final String K_TTL = "converted_ttl_days";
    private static final int MAX_ENTRIES = 1200;
    private static final long DAY_MS = 86_400_000L;

    static String fastKey(Uri uri, long size) {
        return uri.toString() + "|" + size;
    }

    static String contentKey(long size, String headHash) {
        return size + "|" + headHash;
    }

    static int ttlDays(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_TTL, DEFAULT_TTL_DAYS);
    }

    static void setTtlDays(Context ctx, int days) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(K_TTL, days).apply();
        purgeExpired(ctx);
    }

    static String ttlLabel(int days) {
        return days <= 0 ? "永不过期" : days + " 天后自动过时";
    }

    private static long cutoffOf(int days) {
        return days <= 0 ? 0L : System.currentTimeMillis() - days * DAY_MS;
    }

    /** Canonical entries keyed by sourceUri|size, without derived content keys. */
    private static Map<String, Entry> loadCanonical(Context ctx) {
        return loadCanonical(ctx, null);
    }

    /** loadFailed[0] is set when stored JSON exists but could not be parsed at all. */
    private static Map<String, Entry> loadCanonical(Context ctx, boolean[] loadFailed) {
        Map<String, Entry> out = new LinkedHashMap<>();
        String raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_LOG, null);
        if (raw == null) return out;
        try {
            Object parsed = JsonLite.parse(raw);
            if (!(parsed instanceof List)) return out;
            for (Object o : (List<?>) parsed) {
                if (!(o instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) o;
                String u = JsonLite.str(m, "sourceUri");
                if (u.isEmpty()) continue;
                Entry e = new Entry();
                e.key = fastKey(Uri.parse(u), JsonLite.num(m, "sourceSize"));
                e.sourceUri = u;
                e.sourceName = JsonLite.str(m, "sourceName");
                e.sourceSize = JsonLite.num(m, "sourceSize");
                e.sourceHash = JsonLite.str(m, "sourceHash");
                e.outputUri = JsonLite.str(m, "outputUri");
                e.outputPath = JsonLite.str(m, "outputPath");
                e.outputMime = JsonLite.str(m, "outputMime");
                e.formatLabel = JsonLite.str(m, "formatLabel");
                e.outputSize = JsonLite.num(m, "outputSize");
                e.convertedAt = JsonLite.num(m, "convertedAt");
                out.put(e.key, e);
            }
        } catch (Exception e) {
            if (loadFailed != null) loadFailed[0] = true;
        }
        return out;
    }

    /** Never overwrite a log we failed to parse — that would destroy every record. */
    private static void saveIfReadable(Context ctx, Map<String, Entry> canon, boolean[] loadFailed) {
        if (loadFailed != null && loadFailed[0]) return;
        saveCanonical(ctx, canon);
    }

    /** Loads records and silently drops those past the configured retention period. */
    static Map<String, Entry> load(Context ctx) {
        boolean[] failed = new boolean[1];
        Map<String, Entry> canon = loadCanonical(ctx, failed);
        long cutoff = cutoffOf(ttlDays(ctx));
        boolean changed = false;
        if (cutoff > 0) {
            Iterator<Map.Entry<String, Entry>> it = canon.entrySet().iterator();
            while (it.hasNext()) {
                Entry e = it.next().getValue();
                if (e.convertedAt > 0 && e.convertedAt < cutoff) {
                    it.remove();
                    changed = true;
                }
            }
        }
        if (changed) saveIfReadable(ctx, canon, failed);
        Map<String, Entry> merged = new LinkedHashMap<>(canon);
        for (Entry e : canon.values()) {
            if (!e.sourceHash.isEmpty()) merged.put(contentKey(e.sourceSize, e.sourceHash), e);
        }
        return merged;
    }

    static int expiredCount(Context ctx) {
        long cutoff = cutoffOf(ttlDays(ctx));
        if (cutoff <= 0) return 0;
        int n = 0;
        for (Entry e : loadCanonical(ctx).values()) {
            if (e.convertedAt > 0 && e.convertedAt < cutoff) n++;
        }
        return n;
    }

    /** Deletes expired records only; returns number removed. */
    static int purgeExpired(Context ctx) {
        boolean[] failed = new boolean[1];
        Map<String, Entry> canon = loadCanonical(ctx, failed);
        long cutoff = cutoffOf(ttlDays(ctx));
        int before = canon.size();
        if (cutoff > 0) {
            Iterator<Map.Entry<String, Entry>> it = canon.entrySet().iterator();
            while (it.hasNext()) {
                Entry e = it.next().getValue();
                if (e.convertedAt > 0 && e.convertedAt < cutoff) it.remove();
            }
        }
        int removed = before - canon.size();
        if (removed > 0) saveIfReadable(ctx, canon, failed);
        return removed;
    }

    /** Deletes a single track's conversion record (audio file untouched). */
    static void forget(Context ctx, Uri sourceUri, long size) {
        forget(ctx, fastKey(sourceUri, size));
    }

    /** Deletes by canonical record key, works even when the source was renamed. */
    static void forget(Context ctx, String canonicalKey) {
        boolean[] failed = new boolean[1];
        Map<String, Entry> canon = loadCanonical(ctx, failed);
        if (canon.remove(canonicalKey) != null) saveIfReadable(ctx, canon, failed);
    }

    /** Fast path by URI+size; fallback by content fingerprint for renamed/moved files. */
    static Entry find(Map<String, Entry> log, MediaLibrary.Item it) {
        if (log == null || it == null) return null;
        Entry e = log.get(fastKey(it.uri, it.size));
        if (e != null) return e;
        if (it.sourceHash != null && !it.sourceHash.isEmpty()) {
            return log.get(contentKey(it.size, it.sourceHash));
        }
        return null;
    }

    static void remember(Context ctx, MediaLibrary.Item it, ConvertEngine.Result r) {
        List<Pending> one = new ArrayList<>();
        one.add(new Pending(it, r));
        rememberAll(ctx, one);
    }

    /** One finished conversion waiting to be written into the log. */
    static final class Pending {
        final MediaLibrary.Item item;
        final ConvertEngine.Result result;
        Pending(MediaLibrary.Item item, ConvertEngine.Result result) {
            this.item = item;
            this.result = result;
        }
    }

    /**
     * Batch variant: parse and persist the whole log once instead of once per track.
     * Per-track saving made a batch O(N²) in JSON parsing/serialising plus one full
     * SharedPreferences write per file.
     */
    static void rememberAll(Context ctx, List<Pending> pending) {
        if (pending == null || pending.isEmpty()) return;
        Map<String, Entry> canon = null;
        boolean[] failed = new boolean[1];
        for (Pending p : pending) {
            MediaLibrary.Item it = p.item;
            ConvertEngine.Result r = p.result;
            if (it == null || r == null || r.outputUri == null) continue;
            if (!"已完成".equals(r.status) && !"已跳过".equals(r.status)) continue;
            if (canon == null) canon = loadCanonical(ctx, failed);
            Entry e = new Entry();
            e.key = fastKey(it.uri, it.size);
            e.sourceUri = it.uri.toString();
            e.sourceName = it.name;
            e.sourceSize = it.size;
            e.sourceHash = it.sourceHash == null || it.sourceHash.isEmpty()
                    ? sourceHash(ctx, it.uri)      // worker thread: enables renamed-file recognition
                    : it.sourceHash;
            e.outputUri = r.outputUri.toString();
            e.outputPath = r.outputPath;
            e.outputMime = r.outputMime;
            e.formatLabel = r.formatLabel;
            e.outputSize = r.outputSize;
            e.convertedAt = System.currentTimeMillis();
            if (it.convertedKey != null && !it.convertedKey.isEmpty() && !it.convertedKey.equals(e.key)) {
                canon.remove(it.convertedKey);
            }
            canon.put(e.key, e);
        }
        if (canon != null) saveIfReadable(ctx, canon, failed);
    }

    /** Distinct source sizes in the log: cheap pre-filter before hashing a file. */
    static java.util.Set<Long> sourceSizes(Map<String, Entry> log) {
        java.util.Set<Long> out = new java.util.HashSet<>();
        if (log != null) for (Entry e : log.values()) out.add(e.sourceSize);
        return out;
    }

    static void setSourceHash(Context ctx, MediaLibrary.Item it, String hash) {
        if (it == null || hash == null || hash.isEmpty()) return;
        it.sourceHash = hash;
        boolean[] failed = new boolean[1];
        Map<String, Entry> canon = loadCanonical(ctx, failed);
        Entry e = canon.get(fastKey(it.uri, it.size));
        if (e == null) return;
        e.sourceHash = hash;
        saveIfReadable(ctx, canon, failed);
    }

    static int size(Context ctx) {
        return loadCanonical(ctx).size();
    }

    static void clear(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(K_LOG).apply();
    }

    private static void saveCanonical(Context ctx, Map<String, Entry> canon) {
        List<Entry> entries = new ArrayList<>(canon.values());
        if (entries.size() > MAX_ENTRIES) {
            // Evict the oldest conversions, not the oldest insertions: re-converting a
            // track keeps its original map position but refreshes convertedAt.
            java.util.Collections.sort(entries, new java.util.Comparator<Entry>() {
                @Override public int compare(Entry a, Entry b) {
                    return Long.compare(a.convertedAt, b.convertedAt);
                }
            });
            while (entries.size() > MAX_ENTRIES) entries.remove(0);
        }

        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) sb.append(',');
            Entry e = entries.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", e.key);
            m.put("sourceUri", e.sourceUri);
            m.put("sourceName", e.sourceName);
            m.put("sourceSize", e.sourceSize);
            m.put("sourceHash", e.sourceHash);
            m.put("outputUri", e.outputUri);
            m.put("outputPath", e.outputPath);
            m.put("outputMime", e.outputMime);
            m.put("formatLabel", e.formatLabel);
            m.put("outputSize", e.outputSize);
            m.put("convertedAt", e.convertedAt);
            sb.append(toJson(m));
        }
        sb.append(']');
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_LOG, sb.toString()).apply();
    }

    /** First 256KB SHA-256 of a source file; used to recognize renamed/moved files. */
    static String sourceHash(Context ctx, Uri uri) {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return "";
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[32 * 1024];
            long total = 0;
            int n;
            while (total < 256 * 1024 && (n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
                total += n;
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String toJson(Map<String, Object> m) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : m.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append("\":");
            Object v = e.getValue();
            if (v instanceof Boolean || v instanceof Number) sb.append(v);
            else sb.append('"').append(esc(String.valueOf(v))).append('"');
        }
        return sb.append('}').toString();
    }

    private static String esc(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') sb.append("\\\\");
            else if (c == '"') sb.append("\\\"");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }
}
