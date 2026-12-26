package com.stardust.musicconverter;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Persists multiple user-authorized SAF directory trees (internal storage + MicroSD).
 * Migrates legacy single-tree prefs from v1.0.0 transparently.
 */
final class DirectoryPrefs {
    static final class Dir {
        Uri uri;
        String label;
        boolean enabled = true;
        boolean output = false;

        String storageLabel() {
            String id = "";
            try { id = DocumentsContract.getTreeDocumentId(uri); } catch (Exception ignored) {}
            int colon = id.indexOf(':');
            String vol = colon > 0 ? id.substring(0, colon) : "?";
            String path = colon > 0 ? id.substring(colon + 1) : id;
            boolean sd = !"primary".equalsIgnoreCase(vol) && !"?".equals(vol);
            String base = sd ? "SD 卡" : "内部存储";
            return path.isEmpty() ? base : base + " / " + path;
        }
    }

    private static final String PREF = "chenzhuanyin_prefs";
    private static final String K_DIRS = "scan_dirs_v2";
    private static final String K_LEGACY_TREE = "scan_tree_uri";
    private static final String K_LEGACY_OUT = "output_tree_uri";
    private static final String K_LAST_SELECTED = "last_selected_dir";
    private static final String K_CORRUPT_BACKUP = "scan_dirs_v2_corrupt_backup";
    /** UI-thread only: true when the last load() could not parse the stored list. */
    private static boolean lastLoadFailed = false;

    static List<Dir> load(Context ctx) {
        lastLoadFailed = false;
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String raw = p.getString(K_DIRS, null);
        List<Dir> out = new ArrayList<>();
        if (raw != null) {
            try {
                Object parsed = JsonLite.parse(raw);
                if (parsed instanceof List) {
                    for (Object o : (List<?>) parsed) {
                        if (!(o instanceof Map)) continue;
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = (Map<String, Object>) o;
                        String u = JsonLite.str(m, "uri");
                        if (u.isEmpty()) continue;
                        Dir d = new Dir();
                        d.uri = Uri.parse(u);
                        d.label = JsonLite.str(m, "label");
                        d.enabled = !Boolean.FALSE.equals(m.get("enabled"));
                        d.output = Boolean.TRUE.equals(m.get("output"));
                        out.add(d);
                    }
                }
            } catch (Exception e) {
                lastLoadFailed = true;
            }
        } else {
            // migrate v1.0.0 single directory
            String oldTree = p.getString(K_LEGACY_TREE, null);
            String oldOut = p.getString(K_LEGACY_OUT, null);
            if (oldTree != null) {
                Dir d = new Dir();
                d.uri = Uri.parse(oldTree);
                d.label = d.storageLabel();
                // Legacy "output == source tree" means in-place restore, i.e. no unified output.
                d.output = false;
                out.add(d);
            }
            if (oldOut != null && !oldOut.equals(oldTree)) {
                Dir d = new Dir();
                d.uri = Uri.parse(oldOut);
                d.label = d.storageLabel();
                d.output = true;
                out.add(d);
            }
        }
        // Auto-recover the last chosen directory when the system still holds its grant
        // but the remembered list lost it (e.g. an interrupted prefs write).
        Uri last = lastSelected(ctx);
        if (last != null && isGranted(ctx, last)) {
            boolean found = false;
            for (Dir d : out) if (d.uri.equals(last)) { found = true; break; }
            if (!found) {
                Dir d = new Dir();
                d.uri = last;
                d.label = d.storageLabel();
                out.add(d);
            }
        }
        return out;
    }

    static void save(Context ctx, List<Dir> dirs) {
        // Never silently wipe an unreadable list, but also never lock the user out of
        // re-authorizing: preserve the raw bytes once, then let the fresh list be saved.
        if (lastLoadFailed) {
            SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String raw = p.getString(K_DIRS, null);
            if (raw != null && !p.contains(K_CORRUPT_BACKUP)) {
                p.edit().putString(K_CORRUPT_BACKUP, raw).apply();
            }
            lastLoadFailed = false;
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < dirs.size(); i++) {
            Dir d = dirs.get(i);
            if (i > 0) sb.append(',');
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("uri", d.uri.toString());
            m.put("label", d.label == null ? "" : d.label);
            m.put("enabled", d.enabled);
            m.put("output", d.output);
            sb.append(toJson(m));
        }
        sb.append(']');
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(K_DIRS, sb.toString()).apply();
    }

    static Dir grant(Context ctx, Uri uri, boolean asOutput) {
        try {
            ctx.getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception e) {
            return null;
        }
        List<Dir> dirs = load(ctx);
        for (Dir d : dirs) {
            if (d.uri.equals(uri)) {
                if (asOutput) {
                    for (Dir x : dirs) x.output = false;
                    d.output = true;
                }
                d.enabled = true;
                save(ctx, dirs);
                setLastSelected(ctx, uri);
                return d;
            }
        }
        Dir d = new Dir();
        d.uri = uri;
        d.label = d.storageLabel();
        d.output = asOutput;
        if (asOutput) for (Dir x : dirs) x.output = false;
        dirs.add(d);
        save(ctx, dirs);
        setLastSelected(ctx, uri);
        return d;
    }

    /** Refresh a persisted grant while keeping the remembered entry's flags. */
    static void replace(Context ctx, Uri oldUri, Uri newUri) {
        List<Dir> dirs = load(ctx);
        boolean enabled = true;
        boolean output = false;
        for (Dir d : dirs) {
            if (d.uri.equals(oldUri) || d.uri.equals(newUri)) {
                enabled = d.enabled && enabled;
                output = output || d.output;
            }
        }
        List<Dir> keep = new ArrayList<>();
        for (Dir d : dirs) if (!d.uri.equals(oldUri) && !d.uri.equals(newUri)) keep.add(d);
        Dir d = new Dir();
        d.uri = newUri;
        d.label = d.storageLabel();
        d.enabled = enabled;
        d.output = output;
        keep.add(d);
        save(ctx, keep);
        setLastSelected(ctx, newUri);
        grant(ctx, newUri, output);
    }

    static void remove(Context ctx, Uri uri) {
        List<Dir> dirs = load(ctx);
        List<Dir> keep = new ArrayList<>();
        for (Dir d : dirs) if (!d.uri.equals(uri)) keep.add(d);
        save(ctx, keep);
        Uri last = lastSelected(ctx);
        if (last != null && last.equals(uri)) {
            Uri next = null;
            for (Dir d : keep) {
                if (d.enabled && isGranted(ctx, d.uri)) { next = d.uri; break; }
            }
            setLastSelected(ctx, next);
        }
        // Release the persisted grant so it does not occupy a permission slot.
        try {
            ctx.getContentResolver().releasePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {}
    }

    static void setOutput(Context ctx, Uri uri) {
        List<Dir> dirs = load(ctx);
        for (Dir d : dirs) d.output = d.uri.equals(uri);
        save(ctx, dirs);
        if (uri != null) setLastSelected(ctx, uri);
    }

    static Uri outputUri(Context ctx) {
        for (Dir d : load(ctx)) if (d.output) return d.uri;
        return null;
    }

    /** Check whether the system still grants persistent access to this tree. */
    static boolean isGranted(Context ctx, Uri uri) {
        for (android.content.UriPermission p : ctx.getContentResolver().getPersistedUriPermissions()) {
            if (p.getUri().equals(uri) && p.isReadPermission()) return true;
        }
        return false;
    }

    /** Last directory the user explicitly chose / set as output / re-authorized. */
    static Uri lastSelected(Context ctx) {
        String s = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_LAST_SELECTED, null);
        if (s == null || s.isEmpty()) return null;
        try { return Uri.parse(s); } catch (Exception ignored) { return null; }
    }

    static void setLastSelected(Context ctx, Uri uri) {
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit();
        if (uri == null) ed.remove(K_LAST_SELECTED);
        else ed.putString(K_LAST_SELECTED, uri.toString());
        ed.apply();
    }

    /** Reset remembered directories and last selection; never deletes any audio file. */
    static void clearAll(Context ctx) {
        List<Dir> dirs = load(ctx);
        List<Uri> uris = new ArrayList<>();
        for (Dir d : dirs) uris.add(d.uri);
        Uri last = lastSelected(ctx);
        if (last != null && !uris.contains(last)) uris.add(last);
        for (Uri u : uris) {
            try {
                ctx.getContentResolver().releasePersistableUriPermission(u,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .remove(K_DIRS).remove(K_LAST_SELECTED).remove(K_CORRUPT_BACKUP)
                .remove(K_LEGACY_TREE).remove(K_LEGACY_OUT).apply();
        lastLoadFailed = false;
    }

    private static String toJson(Map<String, Object> m) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : m.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append("\":");
            Object v = e.getValue();
            if (v instanceof Boolean) sb.append(v);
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
