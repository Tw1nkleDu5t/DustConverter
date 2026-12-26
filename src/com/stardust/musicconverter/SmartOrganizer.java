package com.stardust.musicconverter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local "AI" layer: semantic cleanup, safe naming, archive planning & dedupe. */
final class SmartOrganizer {

    static final class Plan {
        public int mode = 1;                 // 0=原地, 1=音乐库(歌手/专辑), 2=按歌手, 3=单目录
        public boolean keepSource = true;
        public boolean embedCover = true;
        public boolean smartName = true;
        public boolean dedupe = true;
        public String template = "{artist} - {title}";
        public String customLabel = "";
    }

    private static final Pattern ILLEGAL = Pattern.compile("[\\\\/:*?\"<>|\\x00-\\x1F]");
    private static final Pattern FEAT = Pattern.compile("(?i)\\s*[（(]?\\s*(feat\\.?|ft\\.?|with)\\s+");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final String[] MODE_NAMES = {"原地还原", "整理进音乐库", "按歌手归档", "单目录智能命名"};

    static String modeName(int mode) {
        return MODE_NAMES[Math.max(0, Math.min(MODE_NAMES.length - 1, mode))];
    }

    /** Normalize full-width chars, strip control chars, collapse whitespace. */
    static String clean(String s) {
        if (s == null) return "";
        String t = Normalizer.normalize(s, Normalizer.Form.NFKC).trim();
        t = ILLEGAL.matcher(t).replaceAll("_");
        t = SPACES.matcher(t).replaceAll(" ");
        if (t.equals(".") || t.equals("..")) t = "_";
        return t;
    }

    /** Local semantic title cleanup: keep feat. info but remove redundant brackets. */
    static String smartTitle(String raw) {
        String t = clean(raw);
        t = t.replaceAll("\\s*[（(]\\s*正版\\s*[）)]", "");
        t = t.replaceAll("\\s*[（(]\\s*无损\\s*[）)]", "");
        t = t.replaceAll("\\s*[-–—]\\s*", " - ");
        return SPACES.matcher(t).replaceAll(" ").trim();
    }

    static String smartArtist(String raw) {
        String t = clean(raw);
        // Multiple artists joined by '/' -> keep readable '&' for filenames
        t = t.replace('/', '&');
        return SPACES.matcher(t).replaceAll(" ").trim();
    }

    static String buildFileName(NcmCore.Track t, Plan plan) {
        String title = plan.smartName ? smartTitle(t.displayTitle()) : clean(t.displayTitle());
        String artist = plan.smartName ? smartArtist(t.displayArtist()) : clean(t.displayArtist());
        String album = clean(t.displayAlbum());
        String ext = t.ext();
        String name;
        if (plan.smartName) {
            String tpl = plan.template == null ? "{artist} - {title}" : plan.template;
            name = tpl.replace("{title}", title)
                      .replace("{artist}", artist)
                      .replace("{album}", album)
                      .replace("{format}", t.formatLabel());
            name = clean(name);
        } else {
            String srcName = t.source != null ? t.source.getName() : t.fallbackName;
            name = clean(NcmCore.stripExt(srcName == null ? "" : srcName));
        }
        if (name.isEmpty()) name = "未命名歌曲";
        if (name.length() > 120) name = name.substring(0, 120).trim();
        return name + ext;
    }

    /** Returns relative folder segments (empty = same folder as source). */
    static List<String> archiveFolders(NcmCore.Track t, Plan plan) {
        List<String> parts = new ArrayList<>();
        if (plan.mode == 1) {
            String artist = clean(t.displayArtist());
            String album = clean(t.displayAlbum());
            if (!artist.isEmpty()) parts.add(artist);
            if (!album.isEmpty()) parts.add(album);
        } else if (plan.mode == 2) {
            String artist = clean(t.displayArtist());
            if (!artist.isEmpty()) parts.add(artist);
        }
        return parts;
    }

    static String previewPath(NcmCore.Track t, Plan plan) {
        StringBuilder sb = new StringBuilder();
        if (plan.mode == 0) sb.append("源文件同目录 / ");
        else if (plan.customLabel != null && !plan.customLabel.isEmpty()) sb.append(plan.customLabel).append(" / ");
        else sb.append("音乐库根 / ");
        for (String p : archiveFolders(t, plan)) sb.append(p).append(" / ");
        sb.append(buildFileName(t, plan));
        return sb.toString();
    }

    /**
     * Dedupe rule: identical head fingerprint, and identical byte length when both sides
     * actually reported one. Some SAF providers return 0/NULL for COLUMN_SIZE, so an
     * unknown size must never disable dedupe.
     */
    static boolean isDuplicate(long aSize, String aHash, long bSize, String bHash) {
        if (aHash == null || !aHash.equals(bHash)) return false;
        return aSize <= 0 || bSize <= 0 || aSize == bSize;
    }

    /** Short content fingerprint for local dedupe check. */
    static String fingerprint(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hex(md.digest(data));
        } catch (Exception e) {
            return "";
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xFF));
        return sb.toString();
    }

    /** Human-friendly explanation of what local intelligence decided. */
    static String explainDecision(NcmCore.Track t, Plan plan) {
        List<String> notes = new ArrayList<>();
        if (t == null) {
            // Unparsed items can still be reported; never dereference a missing track.
            notes.add("文件未能解析，暂无智能决策说明");
            if (plan.keepSource) notes.add("源文件默认保留，转换失败自动回滚");
            return String.join(" · ", notes);
        }
        if (t.isLossless()) notes.add("检测到 " + t.formatLabel() + " 无损音频流，优先原样保留");
        else if ("mp3".equals(t.format)) notes.add("检测到 MP3 音频流，将写入 ID3v2.3 标签");
        else notes.add("检测到 " + t.formatLabel() + " 音频流，原样保留（暂不写标签）");
        if (FEAT.matcher(t.title).find()) notes.add("识别到合作艺人信息，命名时保留");
        if (!t.warnings.isEmpty()) notes.add(String.join("；", t.warnings));
        if (plan.smartName) notes.add("已按「" + plan.template + "」规范化文件名并过滤非法字符");
        if (plan.mode == 1 || plan.mode == 2) notes.add("按歌手 / 专辑自动归档，便于系统音乐播放器识别");
        if (plan.keepSource) notes.add("源文件默认保留，转换失败自动回滚");
        return String.join(" · ", notes);
    }
}
