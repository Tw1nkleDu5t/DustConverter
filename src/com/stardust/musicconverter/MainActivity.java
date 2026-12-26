package com.stardust.musicconverter;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 尘转音 — AI-era human-friendly NCM converter. 100% offline by design. */
public class MainActivity extends Activity {
    private static final int REQ_FILES = 102;
    private static final int REQ_OUT = 103;
    private static final int REQ_ADD_DIR = 104;
    private static final int REQ_REAUTH = 105;
    private static final String PREF = "chenzhuanyin_prefs";
    private static final String K_TTS = "tts_enabled";
    private static final String K_AUTO = "auto_convert";
    private static final String K_DEEP = "deep_sniff";
    private static final String K_THEME = "theme_mode";
    private static final String K_PRESET = "preset_index";
    private static final String K_PLAN_MODE = "plan_mode";
    private static final String K_PLAN_KEEP = "plan_keep_source";
    private static final String K_PLAN_EMBED = "plan_embed_cover";
    private static final String K_PLAN_SMART = "plan_smart_name";
    private static final String K_PLAN_DEDUPE = "plan_dedupe";
    private static final String K_PLAN_TPL = "plan_template";
    private static final int THEME_SYSTEM = 0, THEME_LIGHT = 1, THEME_DARK = 2;

    // Cobalt × starlight palette: #9999FF × #FFFF00
    private int themeMode = THEME_SYSTEM;
    private boolean dark = false;
    private int C_BG, C_INK, C_MUTED, C_BRAND, C_BRAND_BTN, C_BRAND_DARK, C_CARD;
    private int C_GREEN, C_AMBER, C_RED, C_BORDER, C_BRAND_SOFT, C_COVER_BG;
    private int C_HEADER_SUB, C_HEADER_BADGE_BG, C_HEADER_ACCENT;
    private int C_PREVIEW_BG, C_PREVIEW_SUB, C_LOG_OK_BG, C_LOG_ERR_BG, C_CHIP_BORDER;

    private SharedPreferences prefs;
    private List<DirectoryPrefs.Dir> dirs = new ArrayList<>();
    private SmartOrganizer.Plan plan = new SmartOrganizer.Plan();
    private List<MediaLibrary.Item> items = new ArrayList<>();
    private Map<String, ConvertedLog.Entry> converted = new LinkedHashMap<>();
    private int presetIndex = 0;
    private int filterMode = 0;      // 0 全部 / 1 待转换 / 2 已转换
    private int scanGen = 0;         // cancels stale background scans
    private boolean busy = false;
    private float density = 0f;   // cached display density for dp()
    private boolean autoConvert = false;
    private boolean deepSniff = false;

    private LinearLayout presetRow;
    private LinearLayout dirSummary;
    private LinearLayout dirSummaryCard;
    private TextView dirSummaryText;
    private TextView dirSummaryBadge;
    private AlertDialog settingsDialog;
    private LinearLayout filterRow;
    private LinearLayout trackList;
    private LinearLayout guideBox;
    private LinearLayout previewBox;
    private TextView previewTitle;
    private TextView previewStatus;
    private Button previewToggle;
    private SeekBar previewSeek;
    private Uri previewUri;
    private String lastOutputMime = "audio/flac";
    private String lastOutputName = "";
    private Uri pendingReauth;
    private TextView sectionTitle;
    private TextView planSummary;
    private Button startBtn;
    private Button rescanBtn;
    private ProgressBar progress;
    private TextView progressText;
    private TextView progressDetail;
    private LinearLayout liveLog;
    private TextToSpeech tts;
    private final AudioPreview preview = new AudioPreview();
    private final AudioPreview.Listener previewListener = new AudioPreview.Listener() {
        @Override public void onState(boolean playing, int position, int duration, String message) {
            if (previewToggle != null) previewToggle.setText(playing ? "暂停" : "播放");
            if (previewStatus != null) previewStatus.setText(message.isEmpty()
                    ? (playing ? "播放中 · 本机音频输出" : "已就绪") : message);
            if (previewSeek != null) {
                if (duration > 0) {
                    if (previewSeek.getMax() != duration) previewSeek.setMax(duration);
                    previewSeek.setEnabled(true);
                    if (!previewSeek.isPressed()) {
                        previewSeek.setProgress(Math.max(0, Math.min(duration, position)));
                    }
                } else {
                    previewSeek.setProgress(0);
                }
            }
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        autoConvert = prefs.getBoolean(K_AUTO, false);
        deepSniff = prefs.getBoolean(K_DEEP, false);
        themeMode = prefs.getInt(K_THEME, THEME_SYSTEM);
        applyTheme();
        dirs = DirectoryPrefs.load(this);
        converted = ConvertedLog.load(this);
        installCrashGuard();
        presetIndex = prefs.getInt(K_PRESET, 0);
        plan = loadPlan();
        buildUi();
        if (hasGrantedDir()) rescanAll();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        preview.release();
        if (tts != null) { try { tts.shutdown(); } catch (Exception ignored) {} }
    }

    /** Turn unexpected path/provider errors into a readable hint instead of a crash. */
    private void installCrashGuard() {
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(final Thread t, final Throwable e) {
                android.util.Log.e("ChenZhuanYin", "caught on " + t.getName(), e);
                final boolean main = Looper.myLooper() == Looper.getMainLooper();
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() {
                        String msg = e.getMessage() == null ? "存储路径或权限异常" : e.getMessage();
                        try {
                            Toast.makeText(MainActivity.this, "已拦截异常：" + msg, Toast.LENGTH_LONG).show();
                        } catch (Exception ignored) {}
                        busy = false;
                        if (startBtn != null) { startBtn.setEnabled(true); startBtn.setText("一键转换"); }
                        clearProgressNotification();
                        if (main) finish();
                    }
                });
            }
        });
    }

    /** Resolves all theme colors from the Stardust cobalt-blue / star-yellow palette. */
    private void applyTheme() {
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        dark = themeMode == THEME_DARK || (themeMode == THEME_SYSTEM && night == Configuration.UI_MODE_NIGHT_YES);
        if (dark) {
            C_BG = 0xFF121226; C_INK = 0xFFECEBFF; C_MUTED = 0xFFA9A6D4;
            C_BRAND = 0xFF9999FF; C_BRAND_BTN = 0xFF7474D3; C_BRAND_DARK = 0xFF1B1838;
            C_CARD = 0xFF1D1D3A; C_GREEN = 0xFF5EE0A8; C_AMBER = 0xFFFFC857; C_RED = 0xFFFF7B8A;
            C_BORDER = 0xFF34325C; C_BRAND_SOFT = 0xFF2D2A5A; C_COVER_BG = 0xFF302E58;
            C_HEADER_SUB = 0xFFB9B5E8; C_HEADER_BADGE_BG = 0xFF2B2854; C_HEADER_ACCENT = 0xFFFFE45E;
            C_PREVIEW_BG = 0xFF232146; C_PREVIEW_SUB = 0xFFB9B5E8;
            C_LOG_OK_BG = 0xFF1A3A3A; C_LOG_ERR_BG = 0xFF402235; C_CHIP_BORDER = 0xFF3B3966;
        } else {
            C_BG = 0xFFF5F5FD; C_INK = 0xFF1A1A38; C_MUTED = 0xFF6E6C96;
            C_BRAND = 0xFF6355D6; C_BRAND_BTN = 0xFF6355D6; C_BRAND_DARK = 0xFF2A2654;
            C_CARD = 0xFFFFFFFF; C_GREEN = 0xFF12A67A; C_AMBER = 0xFFD98218; C_RED = 0xFFDC4C4C;
            C_BORDER = 0xFFE2E1F4; C_BRAND_SOFT = 0xFFEEECFF; C_COVER_BG = 0xFFE5E2FA;
            C_HEADER_SUB = 0xFFC5C2E8; C_HEADER_BADGE_BG = 0xFF3A366E; C_HEADER_ACCENT = 0xFFFFE45E;
            C_PREVIEW_BG = 0xFF2A2654; C_PREVIEW_SUB = 0xFFC5C2E8;
            C_LOG_OK_BG = 0xFFF0F9F5; C_LOG_ERR_BG = 0xFFFFF0F0; C_CHIP_BORDER = 0xFFDAD8F0;
        }
        try {
            android.view.Window win = getWindow();
            if (win != null) {
                win.setStatusBarColor(C_BRAND_DARK);
                win.setNavigationBarColor(C_CARD);
                win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(C_BG));
            }
        } catch (Exception ignored) {}
    }

    private void setThemeMode(int mode) {
        if (busy) {
            toast("转换中暂不切换外观，请完成后再试");
            return;
        }
        themeMode = mode;
        prefs.edit().putInt(K_THEME, mode).apply();
        applyTheme();
        preview.release();
        buildUi();
        if (previewUri != null) {
            showPreviewFrom(previewUri, lastOutputMime, lastOutputName, "", 0);
        }
    }

    // ---------------- UI construction ----------------

    private void buildUi() {
        LinearLayout root = vbox(this);
        root.setBackgroundColor(C_BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = vbox(this);
        content.addView(header());

        // One-line path summary; all directory/path management lives in Settings
        dirSummary = buildDirSummary();
        content.addView(dirSummary);

        // Intent presets (compact)
        content.addView(compactLabel("你想怎么整理？", "选一个意图，剩下的交给尘转音"));
        presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.addView(presetRow);
        hs.setPadding(dp(16), dp(2), dp(16), dp(2));
        content.addView(hs);
        renderPresets();

        // Discovered tracks
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        headRow.setPadding(dp(16), dp(16), dp(16), dp(6));
        sectionTitle = new TextView(this);
        sectionTitle.setText("发现的音乐 (0)");
        sectionTitle.setTextSize(16);
        sectionTitle.setTypeface(null, Typeface.BOLD);
        sectionTitle.setTextColor(C_INK);
        headRow.addView(sectionTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        rescanBtn = smallBtn("重新扫描", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (hasGrantedDir()) rescanAll(); else showSettings();
            }
        });
        headRow.addView(rescanBtn);
        headRow.addView(space(dp(8)));
        headRow.addView(smallBtn("+ 选文件", new View.OnClickListener() {
            @Override public void onClick(View v) { openFilePicker(); }
        }));
        content.addView(headRow);

        filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setPadding(dp(16), dp(2), dp(16), dp(6));
        content.addView(filterRow);

        guideBox = vbox(this);
        content.addView(guideBox);

        trackList = vbox(this);
        trackList.setPadding(dp(16), 0, dp(16), dp(8));
        content.addView(trackList);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        content.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));

        progressText = new TextView(this);
        progressText.setVisibility(View.GONE);
        progressText.setTextSize(13);
        progressText.setTextColor(C_INK);
        progressText.setPadding(dp(16), dp(6), dp(16), 0);
        content.addView(progressText);
        progressDetail = new TextView(this);
        progressDetail.setVisibility(View.GONE);
        progressDetail.setTextSize(11);
        progressDetail.setTextColor(C_MUTED);
        progressDetail.setPadding(dp(16), dp(2), dp(16), 0);
        content.addView(progressDetail);

        previewBox = buildPreviewBox();
        previewBox.setVisibility(View.GONE);
        content.addView(previewBox);

        liveLog = vbox(this);
        liveLog.setPadding(dp(16), dp(6), dp(16), 4);
        content.addView(liveLog);

        content.addView(space(dp(16)));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(bottomBar());
        setContentView(root);
        renderDirSummary();   // also refreshes the guide card; never leave the summary blank
        renderTracks();
    }

    // ---------------- remembered directories ----------------

    /** Directory manager embedded in the Settings dialog. */
    private LinearLayout buildDirManager() {
        LinearLayout wrap = vbox(this);
        wrap.setPadding(dp(2), dp(2), dp(2), dp(4));
        renderDirs(wrap);
        return wrap;
    }

    private void renderDirs(final LinearLayout target) {
        target.removeAllViews();
        if (dirs.isEmpty()) {
            LinearLayout empty = vbox(this);
            empty.setPadding(dp(14), dp(12), dp(14), dp(12));
            empty.setBackground(shape(C_CARD, dp(14), C_BORDER, 1));
            TextView t = new TextView(this);
            t.setText("还没有记忆目录");
            t.setTextSize(14);
            t.setTextColor(C_INK);
            t.setTypeface(null, Typeface.BOLD);
            empty.addView(t);
            TextView d = new TextView(this);
            d.setText("选一次内部存储或 SD 卡目录，路径会被记住，以后打开自动扫描加密音频（.ncm / .kwm / .xm / .mg3d / .uc / .tm*）。");
            d.setTextSize(12);
            d.setTextColor(C_MUTED);
            d.setPadding(0, dp(3), 0, dp(8));
            empty.addView(d);
            empty.addView(smallBtn("+ 添加记忆目录", new View.OnClickListener() {
                @Override public void onClick(View v) { openTreePicker(REQ_ADD_DIR); }
            }));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, dp(8));
            empty.setLayoutParams(lp);
            target.addView(empty);
            renderDirSummary();
            return;
        }

        for (final DirectoryPrefs.Dir d : dirs) {
            final boolean granted = DirectoryPrefs.isGranted(this, d.uri);
            LinearLayout card = vbox(this);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            card.setBackground(shape(C_CARD, dp(12), granted ? C_BORDER : 0xFFFFD9A8, 1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, dp(6));
            card.setLayoutParams(lp);

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(this);
            name.setText(d.storageLabel());
            name.setTextSize(13);
            name.setTextColor(C_INK);
            name.setTypeface(null, Typeface.BOLD);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            top.addView(name);
            top.addView(pill(granted ? "已记忆" : "需重新授权", granted ? C_GREEN : C_AMBER));
            CheckBox en = new CheckBox(this);
            en.setChecked(d.enabled);
            en.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                    d.enabled = v;
                    DirectoryPrefs.save(MainActivity.this, dirs);
                    renderDirSummary();
                    rescanAll();
                }
            });
            top.addView(en);
            card.addView(top);

            LinearLayout acts = new LinearLayout(this);
            acts.setOrientation(LinearLayout.HORIZONTAL);
            acts.setPadding(0, dp(4), 0, 0);
            if (!granted) {
                acts.addView(smallBtn("重新授权", new View.OnClickListener() {
                    @Override public void onClick(View v) { reauthorize(d); }
                }));
            } else {
                acts.addView(smallBtn(d.output ? "✓ 输出目录" : "设为输出", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        DirectoryPrefs.setOutput(MainActivity.this, d.uri);
                        dirs = DirectoryPrefs.load(MainActivity.this);
                        updateSummary();
                        toast("输出目录已设为：" + d.storageLabel());
                        refreshSettings();
                    }
                }));
            }
            acts.addView(space(dp(6)));
            acts.addView(smallBtn("移除", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    DirectoryPrefs.remove(MainActivity.this, d.uri);
                    dirs = DirectoryPrefs.load(MainActivity.this);
                    rescanAll();
                    refreshSettings();
                }
            }));
            card.addView(acts);
            target.addView(card);
        }

        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.addView(smallBtn("+ 添加目录（内部存储 / SD 卡）", new View.OnClickListener() {
            @Override public void onClick(View v) { openTreePicker(REQ_ADD_DIR); }
        }));
        addRow.addView(space(dp(6)));
        addRow.addView(smallBtn("重新扫描全部", new View.OnClickListener() {
            @Override public void onClick(View v) { rescanAll(); }
        }));
        target.addView(addRow);
        renderDirSummary();
    }

    /** Rebuild the settings dialog after a path change so every control stays in sync. */
    private void refreshSettings() {
        try { if (settingsDialog != null && settingsDialog.isShowing()) settingsDialog.dismiss(); }
        catch (Exception ignored) {}
        renderDirSummary();
        showSettings();
    }

    /** One-line path summary keeps the home screen focused on tracks. */
    private LinearLayout buildDirSummary() {
        LinearLayout card = vbox(this);
        card.setPadding(dp(14), dp(11), dp(14), dp(11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(16), dp(10), dp(16), dp(2));
        card.setLayoutParams(lp);
        card.setBackground(shape(C_CARD, dp(14), C_BORDER, 1));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        dirSummaryText = new TextView(this);
        dirSummaryText.setTextSize(14);
        dirSummaryText.setTextColor(C_INK);
        dirSummaryText.setTypeface(null, Typeface.BOLD);
        dirSummaryText.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(dirSummaryText);
        dirSummaryBadge = new TextView(this);
        dirSummaryBadge.setTextSize(11);
        dirSummaryBadge.setTextColor(C_BRAND);
        row.addView(dirSummaryBadge);
        card.addView(row);

        dirSummaryCard = card;
        card.setContentDescription("记忆目录占位提示，点击进入");
        return card;
    }

    private void renderDirSummary() {
        if (dirSummaryText == null) return;
        int needAuth = 0, sd = 0, internal = 0;
        final boolean anyGranted;
        boolean grantedSeen = false;
        String outLabel = "";
        Uri out = DirectoryPrefs.outputUri(this);
        for (DirectoryPrefs.Dir d : dirs) {
            boolean g = DirectoryPrefs.isGranted(this, d.uri);
            if (g) grantedSeen = true;
            if (d.enabled && !g) needAuth++;
            String lab = d.storageLabel();
            if (lab.startsWith("SD 卡")) sd++; else internal++;
            if (out != null && d.uri.equals(out)) outLabel = lab;
        }
        anyGranted = grantedSeen;
        final boolean hasUsable = hasGrantedDir();
        final Uri last = DirectoryPrefs.lastSelected(this);
        final boolean firstTime = dirs.isEmpty() && last == null;
        StringBuilder sb = new StringBuilder();
        String badge;
        int badgeColor;
        if (firstTime) {
            sb.append("尚未选择记忆目录");
            badge = "点此选择 ›";
            badgeColor = C_AMBER;
        } else if (!hasUsable && !anyGranted) {
            sb.append("记忆目录需要重新授权");
            badge = "点此重授权 ›";
            badgeColor = C_AMBER;
        } else if (!hasUsable) {
            sb.append("记忆目录已暂停");
            badge = "前往开启 ›";
            badgeColor = C_AMBER;
        } else {
            sb.append(dirs.size()).append(" 个记忆目录");
            List<String> parts = new ArrayList<>();
            if (internal > 0) parts.add("内部存储");
            if (sd > 0) parts.add("SD 卡");
            if (!parts.isEmpty()) sb.append(" · ").append(parts.toString().replace("[", "").replace("]", ""));
            if (!outLabel.isEmpty()) sb.append(" · 输出统一");
            if (needAuth > 0) {
                badge = "● " + needAuth + " 个需重新授权 ›";
                badgeColor = C_AMBER;
            } else {
                badge = "路径设置 ›";
                badgeColor = C_BRAND;
            }
        }
        dirSummaryText.setText(sb.toString());
        dirSummaryBadge.setText(badge);
        dirSummaryBadge.setTextColor(badgeColor);
        if (dirSummaryCard != null) {
            dirSummaryCard.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (firstTime) openTreePicker(REQ_ADD_DIR);
                    else if (!hasUsable && !anyGranted && last != null) openTreePicker(REQ_REAUTH, last);
                    else showSettings();
                }
            });
            dirSummaryCard.setContentDescription(sb + " " + badge);
        }
        renderGuide();
    }

    private boolean hasGrantedDir() {
        for (DirectoryPrefs.Dir d : dirs) {
            if (d.enabled && DirectoryPrefs.isGranted(this, d.uri)) return true;
        }
        return false;
    }

    // ---------------- playback test ----------------

    private LinearLayout buildPreviewBox() {
        LinearLayout box = vbox(this);
        box.setBackgroundColor(C_PREVIEW_BG);
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(14), dp(6), dp(14), dp(8));
        box.setLayoutParams(lp);
        box.setBackground(shape(C_PREVIEW_BG, dp(14), 0, 0));

        TextView head = new TextView(this);
        head.setText("▶  播放测试  ·  本机音频输出");
        head.setTextSize(12);
        head.setTextColor(C_HEADER_ACCENT);
        box.addView(head);
        previewTitle = new TextView(this);
        previewTitle.setTextSize(15);
        previewTitle.setTextColor(Color.WHITE);
        previewTitle.setTypeface(null, Typeface.BOLD);
        previewTitle.setPadding(0, dp(4), 0, dp(6));
        box.addView(previewTitle);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        previewToggle = smallBtn("播放", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (previewUri == null) return;
                preview.toggle(MainActivity.this, previewUri, previewListener);
            }
        });
        row.addView(previewToggle);
        row.addView(space(dp(8)));
        previewSeek = new SeekBar(this);
        previewSeek.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        previewSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) preview.seekTo(p);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        row.addView(previewSeek);
        box.addView(row);

        previewStatus = new TextView(this);
        previewStatus.setTextSize(11);
        previewStatus.setTextColor(C_HEADER_SUB);
        previewStatus.setPadding(0, dp(4), 0, dp(6));
        box.addView(previewStatus);

        Button openExternal = new Button(this);
        openExternal.setText("用本机播放器打开");
        openExternal.setTextSize(12);
        openExternal.setTextColor(Color.WHITE);
        openExternal.setAllCaps(false);
        openExternal.setBackground(shape(C_BRAND_BTN, dp(10), 0, 0));
        openExternal.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (previewUri != null) openWithSystemPlayer(previewUri, lastOutputMime);
            }
        });
        box.addView(openExternal, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
        return box;
    }

    private void showPreview(ConvertEngine.Result r) {
        if (r.outputUri == null) return;
        showPreviewFrom(r.outputUri, r.outputMime, r.outputPath, r.formatLabel, r.outputSize);
    }

    private void showPreviewFrom(Uri uri, String mime, String path, String label, long size) {
        if (uri == null) return;
        previewUri = uri;
        lastOutputMime = mime == null ? "audio/flac" : mime;
        lastOutputName = path == null ? "" : path;
        previewBox.setVisibility(View.VISIBLE);
        previewTitle.setText((TextUtils.isEmpty(label) ? "音频" : label) + " · " + lastOutputName);
        previewStatus.setText(size > 0 ? StorageCheck.fmt(size) + " · 点击播放进行试听" : "点击播放进行试听");
        previewSeek.setMax(1);
        previewSeek.setProgress(0);
        previewSeek.setEnabled(false);
        previewToggle.setText("播放");
    }

    private void openWithSystemPlayer(Uri uri, String mime) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "选择播放器"));
        } catch (Exception e) {
            toast("没有可用的播放器：" + e.getMessage());
        }
    }

    private View header() {
        LinearLayout h = vbox(this);
        h.setBackgroundColor(C_BRAND_DARK);
        h.setPadding(dp(18), dp(16), dp(12), dp(16));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("尘转音");
        title.setTextSize(21);
        title.setTextColor(Color.WHITE);
        title.setTypeface(null, Typeface.BOLD);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        top.addView(headerIcon(dark ? "ic_sun" : "ic_moon",
                dark ? "切换到日间模式" : "切换到夜间模式",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        setThemeMode(dark ? THEME_LIGHT : THEME_DARK);
                    }
                }));
        top.addView(headerIcon("ic_gear", "设置", new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        }));
        h.addView(top);

        TextView sub = new TextView(this);
        sub.setText("0.8.12 测试版 · 把加密音乐，安静地还给音乐库");
        sub.setTextSize(12);
        sub.setTextColor(C_HEADER_SUB);
        sub.setPadding(0, dp(3), 0, dp(10));
        h.addView(sub);

        TextView badge = new TextView(this);
        badge.setText("●  100% 离线  ·  记忆已转换  ·  进度可见  ·  可试听");
        badge.setTextSize(11);
        badge.setTextColor(C_HEADER_ACCENT);
        badge.setBackgroundColor(C_HEADER_BADGE_BG);
        badge.setPadding(dp(12), dp(6), dp(12), dp(6));
        badge.setBackground(shape(C_HEADER_BADGE_BG, dp(13), 0, 0));
        h.addView(badge);
        return h;
    }

    /** Resolve a drawable resource id by name (programmatic UI, no generated R). */
    private int drawableId(String name) {
        return getResources().getIdentifier(name, "drawable", getPackageName());
    }

    /** Square, transparent icon button used in the dark header bar. */
    private ImageButton headerIcon(String name, String desc, View.OnClickListener l) {
        ImageButton b = new ImageButton(this);
        int id = drawableId(name);
        // Never render a blank button if a drawable is ever missing from the build.
        if (id == 0) id = android.R.drawable.ic_menu_preferences;
        b.setImageResource(id);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setColorFilter(C_HEADER_SUB);
        b.setContentDescription(desc);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int s = dp(38);
        b.setLayoutParams(new LinearLayout.LayoutParams(s, s));
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout bottomBar() {
        LinearLayout bar = vbox(this);
        bar.setBackgroundColor(C_CARD);
        bar.setPadding(dp(16), dp(12), dp(16), dp(14));
        planSummary = new TextView(this);
        planSummary.setTextSize(12);
        planSummary.setTextColor(C_MUTED);
        bar.addView(planSummary);
        bar.addView(space(dp(8)));
        startBtn = new Button(this);
        startBtn.setText("一键转换");
        startBtn.setTextSize(16);
        startBtn.setTextColor(Color.WHITE);
        startBtn.setAllCaps(false);
        startBtn.setBackground(shape(C_BRAND_BTN, dp(14), 0, 0));
        startBtn.setPadding(dp(16), dp(12), dp(16), dp(12));
        startBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startConversion(); }
        });
        bar.addView(startBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));
        updateSummary();
        return bar;
    }

    private View sectionLabel(String title, String sub) {
        LinearLayout l = vbox(this);
        l.setPadding(dp(18), dp(18), dp(18), dp(4));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(17);
        t.setTextColor(C_INK);
        t.setTypeface(null, Typeface.BOLD);
        l.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12);
        s.setTextColor(C_MUTED);
        l.addView(s);
        return l;
    }

    private View compactLabel(String title, String sub) {
        LinearLayout l = vbox(this);
        l.setPadding(dp(16), dp(12), dp(16), dp(2));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(14);
        t.setTextColor(C_INK);
        t.setTypeface(null, Typeface.BOLD);
        l.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(11);
        s.setTextColor(C_MUTED);
        l.addView(s);
        return l;
    }

    private void renderFilterRow() {
        if (filterRow == null) return;
        filterRow.removeAllViews();
        int pending = 0, done = 0;
        for (MediaLibrary.Item it : items) {
            if ("已转换".equals(it.status)) done++;
            else if (!isFailed(it)) pending++;
        }
        String[] labels = {"全部 " + items.size(), "待转换 " + pending, "已转换 " + done};
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            boolean on = filterMode == i;
            TextView chip = new TextView(this);
            chip.setText(labels[i]);
            chip.setTextSize(12);
            chip.setTextColor(on ? Color.WHITE : C_MUTED);
            chip.setPadding(dp(12), dp(5), dp(12), dp(5));
            chip.setBackground(shape(on ? C_BRAND_BTN : C_CARD, dp(14), on ? 0 : C_CHIP_BORDER, 1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(8), 0);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    filterMode = idx;
                    renderFilterRow();
                    renderTracks();
                }
            });
            filterRow.addView(chip);
        }
    }

    // ---------------- presets ----------------

    private void renderPresets() {
        presetRow.removeAllViews();
        IntentPresets.Preset[] presets = IntentPresets.all();
        for (int i = 0; i < presets.length; i++) {
            final IntentPresets.Preset p = presets[i];
            final int idx = i;
            boolean on = i == presetIndex;
            LinearLayout card = vbox(this);
            card.setPadding(dp(12), dp(9), dp(12), dp(9));
            card.setBackground(shape(on ? C_BRAND_SOFT : C_CARD, dp(14), on ? C_BRAND : C_BORDER, on ? 2 : 1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(168), dp(88));
            lp.setMargins(dp(2), dp(4), dp(10), dp(4));
            card.setLayoutParams(lp);

            TextView badge = new TextView(this);
            badge.setText(p.badge);
            badge.setTextSize(10);
            badge.setTextColor(on ? C_BRAND : C_MUTED);
            card.addView(badge);
            TextView t = new TextView(this);
            t.setText(p.title);
            t.setTextSize(14);
            t.setTextColor(C_INK);
            t.setTypeface(null, Typeface.BOLD);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setPadding(0, dp(2), 0, dp(2));
            card.addView(t);
            TextView s = new TextView(this);
            s.setText(p.subtitle);
            s.setTextSize(10);
            s.setTextColor(C_MUTED);
            s.setMaxLines(2);
            s.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(s);
            card.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    presetIndex = idx;
                    SmartOrganizer.Plan next = copyPlan(p.plan);
                    // Presets only change the archiving strategy; user preferences stay intact
                    next.keepSource = plan.keepSource;
                    next.embedCover = plan.embedCover;
                    next.dedupe = plan.dedupe;
                    next.template = plan.template;
                    plan = next;
                    savePlan();
                    renderPresets();
                    renderTracks();
                    updateSummary();
                }
            });
            card.setContentDescription(p.title + "：" + p.subtitle);
            presetRow.addView(card);
        }
    }

    private static SmartOrganizer.Plan copyPlan(SmartOrganizer.Plan src) {
        SmartOrganizer.Plan p = new SmartOrganizer.Plan();
        p.mode = src.mode;
        p.keepSource = src.keepSource;
        p.embedCover = src.embedCover;
        p.smartName = src.smartName;
        p.dedupe = src.dedupe;
        p.template = src.template;
        p.customLabel = src.customLabel;
        return p;
    }

    /** Restore the remembered conversion/naming preferences, falling back to the selected preset. */
    private SmartOrganizer.Plan loadPlan() {
        IntentPresets.Preset[] presets = IntentPresets.all();
        int idx = presetIndex;
        if (idx < 0 || idx >= presets.length) idx = 0;
        SmartOrganizer.Plan p = copyPlan(presets[idx].plan);
        if (prefs.contains(K_PLAN_MODE)) p.mode = prefs.getInt(K_PLAN_MODE, p.mode);
        if (prefs.contains(K_PLAN_KEEP)) p.keepSource = prefs.getBoolean(K_PLAN_KEEP, p.keepSource);
        if (prefs.contains(K_PLAN_EMBED)) p.embedCover = prefs.getBoolean(K_PLAN_EMBED, p.embedCover);
        if (prefs.contains(K_PLAN_SMART)) p.smartName = prefs.getBoolean(K_PLAN_SMART, p.smartName);
        if (prefs.contains(K_PLAN_DEDUPE)) p.dedupe = prefs.getBoolean(K_PLAN_DEDUPE, p.dedupe);
        p.template = prefs.getString(K_PLAN_TPL, p.template);
        return p;
    }

    private void savePlan() {
        prefs.edit()
                .putInt(K_PRESET, presetIndex)
                .putInt(K_PLAN_MODE, plan.mode)
                .putBoolean(K_PLAN_KEEP, plan.keepSource)
                .putBoolean(K_PLAN_EMBED, plan.embedCover)
                .putBoolean(K_PLAN_SMART, plan.smartName)
                .putBoolean(K_PLAN_DEDUPE, plan.dedupe)
                .putString(K_PLAN_TPL, plan.template)
                .apply();
    }

    // ---------------- guide & tracks ----------------

    /**
     * Home prompt shown only when there is no usable remembered directory, or when the
     * remembered directories contain no encrypted audio yet. Once auto-recovery succeeds
     * (hasGrantedDir() is true) and tracks are discovered, this card hides automatically.
     */
    private void renderGuide() {
        if (guideBox == null) return;
        guideBox.removeAllViews();
        boolean has = hasGrantedDir();
        if (has && !items.isEmpty()) return;
        boolean anyGranted = false;
        for (DirectoryPrefs.Dir d : dirs) {
            if (DirectoryPrefs.isGranted(this, d.uri)) { anyGranted = true; break; }
        }
        boolean disabledOnly = !has && anyGranted;   // grants intact, user unchecked them all
        boolean hadBefore = !dirs.isEmpty() || DirectoryPrefs.lastSelected(this) != null;
        final Uri last = DirectoryPrefs.lastSelected(this);

        LinearLayout card = vbox(this);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(16), dp(8), dp(16), dp(8));
        card.setLayoutParams(lp);
        card.setBackground(shape(C_CARD, dp(16), C_BORDER, 1));

        String title = has ? "记忆目录里还没有加密音频文件"
                : (disabledOnly ? "记忆目录已暂停"
                : (hadBefore ? "记忆目录需要重新授权" : "尚未选择记忆目录"));
        String desc;
        if (has) {
            desc = "也可以点「+ 选文件」挑选个别加密音频，或在「路径设置」中管理记忆目录。";
        } else if (disabledOnly) {
            desc = "目录授权仍然有效，只是你在「路径设置」中关闭了全部记忆目录。重新勾选即可恢复自动扫描，已转换的音频不受影响。";
        } else if (hadBefore) {
            desc = "系统已回收目录访问权，或上次选的目录已被删除 / 移动。重新选择后会自动恢复上次记住的路径与设置，已转换的音频不受影响；也可在「路径设置」中管理其他目录。";
        } else {
            desc = "选一次内部存储或 SD 卡目录，路径会被记住，之后打开自动扫描 .ncm / .kwm / .xm / .mg3d / .uc / .tm* 加密音频。全程离线，不上传任何文件。";
        }
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setTextColor(C_INK);
        t.setTypeface(null, Typeface.BOLD);
        card.addView(t);
        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextSize(13);
        d.setTextColor(C_MUTED);
        d.setLineSpacing(0f, 1.35f);
        d.setPadding(0, dp(6), 0, dp(14));
        card.addView(d);

        String primaryText = (has || disabledOnly) ? "前往设置管理路径"
                : (hadBefore ? "重新授权上次目录" : "选择记忆目录");
        card.addView(sheetPrimary(primaryText, new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (has || disabledOnly) showSettings();
                else if (last != null) openTreePicker(REQ_REAUTH, last);
                else openTreePicker(REQ_ADD_DIR);
            }
        }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        Button secondary = sheetSecondary("或直接选择加密音频文件", true,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { openFilePicker(); }
                });
        card.addView(secondary);
        guideBox.addView(card);
    }

    private void renderTracks() {
        trackList.removeAllViews();
        int done = 0;
        for (MediaLibrary.Item it : items) if ("已转换".equals(it.status)) done++;
        sectionTitle.setText("发现的音乐 (" + items.size() + ")");
        for (final MediaLibrary.Item it : items) {
            if (filterMode == 1 && ("已转换".equals(it.status) || isFailed(it))) continue;
            if (filterMode == 2 && !"已转换".equals(it.status)) continue;
            trackList.addView(trackRow(it));
        }
        renderFilterRow();
        renderGuide();
        updateSummary();
    }

    private static boolean isFailed(MediaLibrary.Item it) {
        return "失败".equals(it.status) || "读取失败".equals(it.status);
    }

    private void restoreConverted(MediaLibrary.Item it, ConvertedLog.Entry e) {
        it.status = "已转换";
        it.selected = false;
        try { it.outputUri = Uri.parse(e.outputUri); } catch (Exception ignored) {}
        it.outputPath = e.outputPath;
        it.outputMime = e.outputMime;
        it.outputSize = e.outputSize;
        it.formatLabel = e.formatLabel;
        it.convertedKey = e.key;
        it.detail = "";
    }

    private void applyConvertedStatus(List<MediaLibrary.Item> list) {
        for (MediaLibrary.Item it : list) {
            ConvertedLog.Entry e = ConvertedLog.find(converted, it);
            if (e != null) restoreConverted(it, e);
        }
    }

    private LinearLayout trackRow(final MediaLibrary.Item it) {
        LinearLayout card = vbox(this);
        card.setBackgroundColor(C_CARD);
        card.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(6));
        card.setLayoutParams(lp);
        card.setBackground(shape(C_CARD, dp(14), C_BORDER, 1));

        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.HORIZONTAL);
        main.setGravity(Gravity.CENTER_VERTICAL);

        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        int s = dp(44);
        cover.setLayoutParams(new LinearLayout.LayoutParams(s, s));
        if (it.thumb != null) cover.setImageBitmap(it.thumb);
        else cover.setImageDrawable(shape(C_COVER_BG, dp(10), 0, 0));
        main.addView(cover);
        main.addView(space(dp(10)));

        LinearLayout meta = vbox(this);
        meta.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        NcmCore.Track t = it.track;
        TextView title = new TextView(this);
        title.setText(t == null ? NcmCore.stripExt(it.name) : t.displayTitle());
        title.setTextSize(14);
        title.setTextColor(C_INK);
        title.setTypeface(null, Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(title);

        TextView sub = new TextView(this);
        sub.setText(t == null ? (it.enriched ? "无法解析" : "解析中…")
                : t.displayArtist() + " · " + t.displayAlbum());
        sub.setTextSize(11);
        sub.setTextColor(C_MUTED);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(sub);

        LinearLayout tags = new LinearLayout(this);
        tags.setOrientation(LinearLayout.HORIZONTAL);
        if (t != null) {
            tags.addView(pill(t.qualityLabel(), t.isLossless() ? C_GREEN : C_BRAND));
            if (t.durationMs > 0) tags.addView(space(dp(6)));
            if (t.durationMs > 0) tags.addView(pill(t.durationText(), C_MUTED));
            if (t.cover != null) tags.addView(space(dp(6)));
            if (t.cover != null) tags.addView(pill("含封面", C_MUTED));
        }
        tags.addView(space(dp(6)));
        boolean done = "已转换".equals(it.status) || "已完成".equals(it.status);
        tags.addView(pill(it.status, done ? C_GREEN
                : "失败".equals(it.status) ? C_RED : "已跳过".equals(it.status) ? C_AMBER : C_MUTED));
        meta.addView(tags);
        main.addView(meta);

        final CheckBox cb = new CheckBox(this);
        cb.setChecked(it.selected);
        cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                it.selected = isChecked;
                updateSummary();
            }
        });
        main.addView(cb);
        card.addView(main);

        if ("已转换".equals(it.status) && it.outputUri != null) {
            LinearLayout foot = new LinearLayout(this);
            foot.setOrientation(LinearLayout.HORIZONTAL);
            foot.setGravity(Gravity.CENTER_VERTICAL);
            foot.setPadding(0, dp(4), 0, 0);
            TextView out = new TextView(this);
            String label = TextUtils.isEmpty(it.outputPath) ? "已还原音频" : it.outputPath;
            out.setText("✓ " + label);
            out.setTextSize(11);
            out.setTextColor(C_GREEN);
            out.setSingleLine(true);
            out.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            out.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            foot.addView(out);
            foot.addView(smallBtn("▶ 试听", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showPreviewFrom(it.outputUri, it.outputMime,
                            TextUtils.isEmpty(it.outputPath) ? it.name : it.outputPath,
                            it.formatLabel, it.outputSize);
                    preview.toggle(MainActivity.this, previewUri, previewListener);
                }
            }));
            card.addView(foot);
        } else if (t != null) {
            TextView preview = new TextView(this);
            preview.setText("→ " + SmartOrganizer.previewPath(t, plan));
            preview.setTextSize(11);
            preview.setTextColor(C_BRAND);
            preview.setPadding(0, dp(5), 0, 0);
            preview.setSingleLine(true);
            preview.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            card.addView(preview);
        }
        if (!TextUtils.isEmpty(it.detail)) {
            TextView note = new TextView(this);
            note.setText(it.detail);
            note.setTextSize(11);
            note.setTextColor("失败".equals(it.status) ? C_RED : C_AMBER);
            card.addView(note);
        }

        final String info = t == null ? it.name : t.displayTitle();
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (t == null && !it.enriched) toast("正在后台解析封面与标签…");
                else showTrackDetail(it);
            }
        });
        card.setContentDescription(info + "，点击查看转换详情");
        return card;
    }

    private TextView pill(String text, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(10);
        tv.setTextColor(color);
        tv.setPadding(dp(7), dp(2), dp(7), dp(2));
        tv.setBackground(shape((dark ? 0x26000000 : 0x12000000) | (color & 0x00FFFFFF), dp(6), 0, 0));
        return tv;
    }

    // ---------------- details & settings ----------------

    /** Fixed structure: title + metadata + labeled sections + actions, on the shared sheet spec. */
    private static String fmtKB(long bytes) {
        return bytes < 1024 ? "< 1 KB" : (bytes / 1024) + " KB";
    }

    private void showTrackDetail(final MediaLibrary.Item it) {
        if (it.track == null) {
            toast("解析失败：" + (it.detail == null || it.detail.isEmpty() ? "无法解析" : it.detail));
            return;
        }
        NcmCore.Track t = it.track;
        LinearLayout body = vbox(this);
        StringBuilder meta = new StringBuilder();
        meta.append("歌名：").append(t.displayTitle()).append("\n")
            .append("歌手：").append(t.displayArtist()).append("\n")
            .append("专辑：").append(t.displayAlbum()).append("\n")
            .append("格式：").append(t.qualityLabel())
            .append(t.bitrate > 0 ? "  ·  " + (t.bitrate / 1000) + " kbps" : "")
            .append(t.durationMs > 0 ? "  ·  " + t.durationText() : "")
            .append("\n封面：").append(t.cover != null ? fmtKB(t.cover.length) : "无");
        sheetSection(body, "音频信息", meta.toString());
        if ("已转换".equals(it.status) && it.outputUri != null) {
            sheetSection(body, "上次转换结果", it.outputPath + " · " + fmtKB(it.outputSize));
        }
        sheetSection(body, "本次转换计划", SmartOrganizer.previewPath(t, plan));
        sheetSection(body, "本地智能决策", SmartOrganizer.explainDecision(t, plan));
        sheetSection(body, "还原原理 · 5 步", restorePrinciple(t));
        SheetAction forget = ("已转换".equals(it.status) && it.outputUri != null)
                ? actQuiet("删除这条记录", C_MUTED,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (it.convertedKey != null && !it.convertedKey.isEmpty())
                            ConvertedLog.forget(MainActivity.this, it.convertedKey);
                        else
                            ConvertedLog.forget(MainActivity.this, it.uri, it.size);
                        converted = ConvertedLog.load(MainActivity.this);
                        it.convertedKey = "";
                        it.status = "待转换";
                        it.selected = true;
                        it.outputUri = null;
                        it.outputPath = "";
                        it.detail = "";
                        renderTracks();
                        toast("已删除该条转换记录，音频文件未删除");
                    }
                }) : null;
        showSheet("这首歌怎么处理", it.name + " · " + it.status, body,
                act("知道了", null), forget);
    }

    /** Container-aware explanation of the restore pipeline shown in the track detail. */
    private String restorePrinciple(NcmCore.Track t) {
        String c = t.container;
        String tail = "\n5. 原子提交到目标目录，校验与去重，源文件默认保留";
        if (OtherFormats.C_KWM.equals(c))
            return "1. 校验 yeelion-kuwo 头，读取 8 字节文件密钥\n"
                 + "2. 与内置常量异或，派生 32 字节掩码\n"
                 + "3. 跳过 0x400 头部，音频按 0x20 循环异或还原\n"
                 + "4. 保留音频自带标签，不改写" + tail;
        if (OtherFormats.C_XM.equals(c))
            return "1. 校验 ifmt 头与 0xFEFEFEFE 标记，读取类型与密钥\n"
                 + "2. 定位 dataOffset，其前为明文音频头\n"
                 + "3. 自 dataOffset 起逐字节 (b - key) ^ 0xFF 还原\n"
                 + "4. 保留音频自带标签，不改写" + tail;
        if (OtherFormats.C_MG3D.equals(c))
            return "1. 在前 0x280 字节按 0x20 步长搜索 32 字节十六进制密钥\n"
                 + "2. 用 RIFF / WAVEfmt / fmt 块结构校验候选密钥\n"
                 + "3. 全文件逐字节减去密钥，还原为 WAV\n"
                 + "4. 该容器不写标签" + tail;
        if (OtherFormats.C_UC.equals(c))
            return "1. 识别为网易云缓存文件\n"
                 + "2. 全文件异或 0xA3\n"
                 + "3. 按魔数判定还原后的音频格式\n"
                 + "4. 保留音频自带标签，不改写" + tail;
        if (OtherFormats.C_TM.equals(c))
            return "1. 识别为 QQ iOS m4a\n"
                 + "2. 还原被抹掉的前 8 字节 ftyp 文件头\n"
                 + "3. 其余字节原样保留\n"
                 + "4. 该容器不写标签" + tail;
        if (OtherFormats.C_RAW.equals(c))
            return "1. 识别为 QQ iOS 明文 MP3\n"
                 + "2. 无需解密，直接透传\n"
                 + "3. 按魔数确认音频格式\n"
                 + "4. 保留音频自带标签，不改写" + tail;
        return "1. 校验 CTENFDAM 头，AES-128-ECB 解封音频密钥，生成 256 字节掩码流\n"
             + "2. XOR 0x63 + Base64 + AES 解封 JSON 元数据，读取封面帧\n"
             + "3. 按魔数识别 fLaC / ID3，音频流逐字节异或还原\n"
             + "4. 写入 ID3v2.3 或 FLAC Vorbis Comment + 封面" + tail;
    }

    /** Theme-aware dialog builder so pickers match the day/night appearance. */
    private AlertDialog.Builder dlg() {
        return new AlertDialog.Builder(this,
                dark ? android.R.style.Theme_Material_Dialog : android.R.style.Theme_Material_Light_Dialog);
    }

    // ---------------- shared sheet spec (report / detail / trace) ----------------
    // Card: C_CARD + 1dp C_BORDER + 16dp radius + 18dp padding, no elevation/shadow.
    // Title 16sp Bold C_INK, sub 11sp C_MUTED, body 13sp C_INK (1.35 line spacing).
    // Primary button 48dp C_BRAND_BTN/white 14sp, secondary 44dp C_BRAND_SOFT/C_BRAND 13sp,
    // both 12dp radius. Every sheet uses this same shell and these same helpers.

    private LinearLayout sheetCard() {
        LinearLayout c = vbox(this);
        c.setBackground(shape(C_CARD, dp(16), C_BORDER, 1));
        c.setPadding(dp(18), dp(18), dp(18), dp(18));
        return c;
    }

    private void sheetHeader(LinearLayout card, String title, String sub) {
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setTextColor(C_INK);
        t.setTypeface(null, Typeface.BOLD);
        card.addView(t);
        if (!TextUtils.isEmpty(sub)) {
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextSize(11);
            s.setTextColor(C_MUTED);
            s.setPadding(0, dp(3), 0, dp(10));
            card.addView(s);
        } else {
            t.setPadding(0, 0, 0, dp(10));
        }
    }

    private LinearLayout sheetSection(LinearLayout card, String title, String body) {
        LinearLayout sec = vbox(this);
        sec.setBackground(shape(C_BRAND_SOFT, dp(12), 0, 0));
        sec.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        sec.setLayoutParams(lp);
        if (!TextUtils.isEmpty(title)) {
            TextView h = new TextView(this);
            h.setText(title);
            h.setTextSize(13);
            h.setTextColor(C_BRAND);
            h.setTypeface(null, Typeface.BOLD);
            sec.addView(h);
        }
        if (!TextUtils.isEmpty(body)) {
            TextView b = new TextView(this);
            b.setText(body);
            b.setTextSize(13);
            b.setTextColor(C_INK);
            b.setLineSpacing(0f, 1.35f);
            if (!TextUtils.isEmpty(title)) b.setPadding(0, dp(5), 0, 0);
            sec.addView(b);
        }
        card.addView(sec);
        return sec;
    }

    private Button sheetPrimary(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackground(shape(C_BRAND_BTN, dp(12), 0, 0));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setOnClickListener(l);
        return b;
    }

    private Button sheetSecondary(String text, boolean soft, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setTextColor(soft ? C_BRAND : C_MUTED);
        b.setBackground(soft ? shape(C_BRAND_SOFT, dp(12), C_CHIP_BORDER, 1)
                             : new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setOnClickListener(l);
        return b;
    }

    private static final class SheetAction {
        final String text;
        final boolean primary;
        final boolean soft;
        final int color;
        final View.OnClickListener click;
        SheetAction(String text, boolean primary, boolean soft, int color, View.OnClickListener click) {
            this.text = text; this.primary = primary; this.soft = soft;
            this.color = color; this.click = click;
        }
    }

    private static SheetAction act(String text, View.OnClickListener click) {
        return new SheetAction(text, true, false, 0, click);
    }

    private static SheetAction actSoft(String text, View.OnClickListener click) {
        return new SheetAction(text, false, true, 0, click);
    }

    private static SheetAction actQuiet(String text, int color, View.OnClickListener click) {
        return new SheetAction(text, false, false, color, click);
    }

    /** Show a sheet with the shared spec; actions are stacked (primary first) and auto-dismiss. */
    private void showSheet(String title, String sub, LinearLayout body, SheetAction... actions) {
        LinearLayout card = sheetCard();
        sheetHeader(card, title, sub);
        if (body != null) card.addView(body);
        final AlertDialog dialog = dlg().setView(new ScrollView(this)).create();
        for (int i = 0; i < actions.length; i++) {
            final SheetAction a = actions[i];
            if (a == null) continue;
            Button b = a.primary ? sheetPrimary(a.text, null) : sheetSecondary(a.text, a.soft, null);
            if (!a.primary && a.color != 0) b.setTextColor(a.color);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, i == 0 ? dp(48) : dp(44));
            lp.setMargins(0, dp(8), 0, 0);
            b.setLayoutParams(lp);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dialog.dismiss();
                    if (a.click != null) a.click.onClick(v);
                }
            });
            card.addView(b);
        }
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(C_BG);
        sv.setPadding(dp(14), dp(12), dp(14), dp(12));
        sv.addView(card, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setView(sv, 0, 0, 0, 0);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(C_BG));
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int screenH = getResources().getDisplayMetrics().heightPixels;
            card.measure(View.MeasureSpec.makeMeasureSpec(screenW - dp(28), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int maxH = screenH - dp(64);
            int wanted = Math.min(Math.max(card.getMeasuredHeight(), dp(140)), maxH);
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, wanted);
        }
        dialog.show();
    }

    /** In-app legal notice, mirroring DISCLAIMER.md in the repository. */
    private void showDisclaimer() {
        LinearLayout body = vbox(this);
        sheetSection(body, "使用范围与合法用途",
                "仅限个人已合法持有、已获访问权限的音频文件做格式还原与个人备份兼容。"
                + "不提供获取未授权内容的手段，不连接任何音乐平台服务器，不绕过在线鉴权、付费墙或账号限制。"
                + "使用者须遵守所在司法辖区的法律与对应平台服务条款。");
        sheetSection(body, "版权与商标",
                "音频与元数据版权归原权利人所有。本应用与网易云音乐、酷我、酷狗、咪咕、虾米、天天等平台"
                + "无关联、无合作、无背书、无授权；相关名称仅用于说明可识别的文件格式。");
        sheetSection(body, "无担保与风险自担",
                "本软件按「原样」提供，不保证对所有文件或未来版本格式均有效，不保证转换结果完全准确。"
                + "转换、重命名与清理源文件可能带来数据变化，使用前请自行备份重要文件。");
        sheetSection(body, "责任限制",
                "在法律允许的最大范围内，作者与贡献者不对任何直接或间接损失、数据丢失、设备损坏或"
                + "第三方权利主张承担责任。本声明不构成法律意见。");
        showSheet("免责声明", "尘转音 0.8.12 · 仅限个人合法使用", body, act("知道了", null));
    }

    /** A home-style card container used to group settings controls. */
    private LinearLayout settingsCard() {
        LinearLayout c = vbox(this);
        c.setBackground(shape(C_CARD, dp(14), C_BORDER, 1));
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        c.setLayoutParams(lp);
        return c;
    }

    private void settingsCardTitle(LinearLayout c, String title, String sub) {
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(C_INK);
        t.setTypeface(null, Typeface.BOLD);
        t.setPadding(0, 0, 0, dp(2));
        c.addView(t);
        if (!TextUtils.isEmpty(sub)) {
            TextView d = new TextView(this);
            d.setText(sub);
            d.setTextSize(11);
            d.setTextColor(C_MUTED);
            d.setPadding(0, 0, 0, dp(8));
            c.addView(d);
        } else {
            t.setPadding(0, 0, 0, dp(8));
        }
    }

    /** Full-width soft button matching the home chip / preset language. */
    private Button settingsBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setTextColor(C_BRAND);
        b.setBackground(shape(C_BRAND_SOFT, dp(12), C_CHIP_BORDER, 1));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, 0);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    /** Left-aligned transparent action button (e.g. amber destructive actions). */
    private Button settingsAction(String text, int color, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setTextColor(color);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(4), dp(8), dp(4), dp(8));
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), 0, 0);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private void showSettings() {
        if (busy) { toast("转换进行中，请稍后调整设置"); return; }

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout inner = vbox(this);
        inner.setBackgroundColor(C_BG);

        // Header bar consistent with the home header
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackgroundColor(C_BRAND_DARK);
        head.setPadding(dp(16), dp(14), dp(12), dp(14));
        ImageView gear = new ImageView(this);
        gear.setImageResource(drawableId("ic_gear"));
        gear.setColorFilter(Color.WHITE);
        int gs = dp(22);
        head.addView(gear, new LinearLayout.LayoutParams(gs, gs));
        head.addView(space(dp(10)));
        TextView ht = new TextView(this);
        ht.setText("设置");
        ht.setTextSize(19);
        ht.setTextColor(Color.WHITE);
        ht.setTypeface(null, Typeface.BOLD);
        head.addView(ht, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button done = new Button(this);
        done.setText("完成");
        done.setTextSize(13);
        done.setAllCaps(false);
        done.setTextColor(C_HEADER_SUB);
        done.setBackgroundColor(Color.TRANSPARENT);
        done.setMinHeight(0);
        done.setMinimumHeight(0);
        done.setPadding(dp(10), dp(6), dp(10), dp(6));
        done.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (settingsDialog != null) settingsDialog.dismiss();
            }
        });
        head.addView(done);
        inner.addView(head);

        LinearLayout box = vbox(this);
        box.setPadding(dp(16), dp(14), dp(16), dp(18));
        inner.addView(box);
        sv.addView(inner);

        // ---- 1. 路径与存储 ----
        LinearLayout c1 = settingsCard();
        settingsCardTitle(c1, "路径与存储", "记忆目录、输出位置与扫描方式都在这里管理");
        c1.addView(buildDirManager());

        Uri out = DirectoryPrefs.outputUri(this);
        Button outBtn = settingsBtn(out == null ? "统一输出目录（默认每首留在原目录）" : "已设统一输出目录 · 点击更换",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { openTreePicker(REQ_OUT); }
                });
        c1.addView(outBtn);

        if (out != null) {
            Button clearOut = settingsAction("取消统一输出（回到原目录）", C_AMBER, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    DirectoryPrefs.setOutput(MainActivity.this, null);
                    dirs = DirectoryPrefs.load(MainActivity.this);
                    updateSummary();
                    toast("已恢复每首留在原目录");
                    refreshSettings();
                }
            });
            c1.addView(clearOut);
        }

        c1.addView(toggleRow("发现新文件自动转换", "打开 App 自动扫描记忆目录并直接转换新曲目", "auto",
                autoConvert, new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        autoConvert = v;
                        prefs.edit().putBoolean(K_AUTO, v).apply();
                    }
                }));
        c1.addView(toggleRow("深度嗅探改名文件", "按文件头识别被改扩展名的加密音频（扫描稍慢）", "deep",
                deepSniff, new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        deepSniff = v;
                        prefs.edit().putBoolean(K_DEEP, v).apply();
                        rescanAll();
                    }
                }));

        Uri outForSpace = DirectoryPrefs.outputUri(this);
        StorageCheck.Space sp = StorageCheck.inspect(this, outForSpace);
        TextView spaceInfo = new TextView(this);
        spaceInfo.setText("输出存储余量：" + (sp.known()
                ? StorageCheck.fmt(sp.available) + "（" + sp.label + "）" : "由系统动态管理"));
        spaceInfo.setTextSize(12);
        spaceInfo.setTextColor(C_MUTED);
        spaceInfo.setPadding(0, dp(6), 0, dp(2));
        c1.addView(spaceInfo);
        c1.addView(settingsAction("清空记忆目录与上次选择", C_RED, new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg().setTitle("清空记忆目录？")
                        .setMessage("将移除所有记住的目录与上次选择，并释放目录授权；不会删除任何音频文件或转换记录。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                DirectoryPrefs.clearAll(MainActivity.this);
                                dirs = DirectoryPrefs.load(MainActivity.this);
                                items.clear();
                                renderTracks();
                                updateSummary();
                                toast("已清空记忆目录与上次选择，音频文件未删除");
                                refreshSettings();
                            }
                        }).show();
            }
        }));
        box.addView(c1);

        // ---- 2. 转换与命名 ----
        LinearLayout c2 = settingsCard();
        settingsCardTitle(c2, "转换与命名", "还原后的文件长什么样、放在哪里");
        c2.addView(toggleRow("保留源文件（推荐）", "只在确认写入成功后才允许清理", "keep_source", plan.keepSource,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        plan.keepSource = v; savePlan(); updateSummary();
                    }
                }));
        c2.addView(toggleRow("智能命名与归档", "自动清洗非法字符、规范歌名并按歌手/专辑归类", "smart_name", plan.smartName,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        plan.smartName = v; savePlan(); renderTracks();
                    }
                }));
        c2.addView(toggleRow("写入标签与封面", "生成 ID3v2.3 / Vorbis Comment 与内嵌封面", "embed_cover", plan.embedCover,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        plan.embedCover = v; savePlan();
                    }
                }));
        c2.addView(toggleRow("内容去重", "相同音频已存在时自动跳过", "dedupe", plan.dedupe,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        plan.dedupe = v; savePlan();
                    }
                }));

        final String[] templates = {"{artist} - {title}", "{title} - {artist}", "{artist} - {album} - {title}", "{title}"};
        final TextView tplView = new TextView(this);
        tplView.setText("命名模板：" + plan.template);
        tplView.setTextSize(13);
        tplView.setTextColor(C_INK);
        tplView.setPadding(0, dp(10), 0, dp(2));
        c2.addView(tplView);
        Button tplBtn = settingsBtn("选择命名模板", new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg().setTitle("命名模板")
                        .setItems(templates, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                plan.template = templates[which];
                                savePlan();
                                tplView.setText("命名模板：" + plan.template);
                                renderTracks();
                            }
                        }).show();
            }
        });
        c2.addView(tplBtn);
        box.addView(c2);

        // ---- 3. 记录与外观 ----
        LinearLayout c3 = settingsCard();
        settingsCardTitle(c3, "记录与外观", "已转换记忆、主题与辅助播报");
        final String[] themeNames = {"跟随系统", "日间模式", "夜间模式"};

        LinearLayout themeRow = new LinearLayout(this);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        themeRow.setGravity(Gravity.CENTER_VERTICAL);
        themeRow.setPadding(0, dp(4), 0, dp(6));
        ImageView themeIcon = new ImageView(this);
        themeIcon.setImageResource(drawableId(dark ? "ic_moon" : "ic_sun"));
        themeIcon.setColorFilter(C_BRAND);
        int is = dp(20);
        themeRow.addView(themeIcon, new LinearLayout.LayoutParams(is, is));
        themeRow.addView(space(dp(10)));
        LinearLayout tt = vbox(this);
        tt.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView t1 = new TextView(this);
        t1.setText("外观主题");
        t1.setTextSize(14);
        t1.setTextColor(C_INK);
        tt.addView(t1);
        TextView t2 = new TextView(this);
        t2.setText(themeNames[themeMode]);
        t2.setTextSize(11);
        t2.setTextColor(C_MUTED);
        tt.addView(t2);
        themeRow.addView(tt);
        Button themeChange = smallBtn("更换", new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg().setTitle("外观主题")
                        .setSingleChoiceItems(themeNames, themeMode, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                d.dismiss();
                                setThemeMode(which);
                                refreshSettings();
                            }
                        }).show();
            }
        });
        themeRow.addView(themeChange);
        c3.addView(themeRow);

        c3.addView(toggleRow("完成时语音播报", "无障碍辅助，可选", "tts",
                prefs.getBoolean(K_TTS, false), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        prefs.edit().putBoolean(K_TTS, v).apply();
                        if (v) ensureTts();
                    }
                }));

        final String[] ttlNames = {"永不过期", "7 天", "30 天", "90 天", "180 天"};
        int foundIdx = 0;
        for (int i = 0; i < ConvertedLog.TTL_OPTIONS.length; i++) {
            if (ConvertedLog.TTL_OPTIONS[i] == ConvertedLog.ttlDays(this)) foundIdx = i;
        }
        final int ttlIdx = foundIdx;

        final Button resetLog = settingsAction("清除已转换记忆（" + ConvertedLog.size(this) + " 首）", C_AMBER,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        dlg()
                                .setTitle("清除已转换记忆")
                                .setMessage("清除后，所有曲目会重新显示为「待转换」。已经生成的音频文件不会被删除。")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("清除", new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface d, int w) {
                                        ConvertedLog.clear(MainActivity.this);
                                        converted = ConvertedLog.load(MainActivity.this);
                                        rescanAll();
                                        toast("已清除转换记忆");
                                    }
                                }).show();
                    }
                });

        final Button purgeBtn = settingsAction("立即清理过期记录（" + ConvertedLog.expiredCount(this) + " 条）", C_AMBER,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        int n = ConvertedLog.purgeExpired(MainActivity.this);
                        converted = ConvertedLog.load(MainActivity.this);
                        ((Button) v).setText("立即清理过期记录（" + ConvertedLog.expiredCount(MainActivity.this) + " 条）");
                        resetLog.setText("清除已转换记忆（" + ConvertedLog.size(MainActivity.this) + " 首）");
                        renderTracks();
                        toast(n > 0 ? "已清理 " + n + " 条过时记录，音频文件未删除" : "没有过时记录");
                    }
                });

        final Button ttlBtn = settingsBtn("已转换记录保留：" + ttlNames[ttlIdx], new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg().setTitle("记录保留期限")
                        .setSingleChoiceItems(ttlNames, ttlIdx, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                d.dismiss();
                                ConvertedLog.setTtlDays(MainActivity.this, ConvertedLog.TTL_OPTIONS[which]);
                                converted = ConvertedLog.load(MainActivity.this);
                                ((Button) v).setText("已转换记录保留：" + ttlNames[which]);
                                purgeBtn.setText("立即清理过期记录（" + ConvertedLog.expiredCount(MainActivity.this) + " 条）");
                                resetLog.setText("清除已转换记忆（" + ConvertedLog.size(MainActivity.this) + " 首）");
                                renderTracks();
                            }
                        }).show();
            }
        });
        c3.addView(ttlBtn);

        TextView ttlHint = new TextView(this);
        ttlHint.setText("到期只清除转换记录，不会删除已生成的音频；过时曲目重新显示为「待转换」，再次转换时内容去重仍会避免重复写入。");
        ttlHint.setTextSize(11);
        ttlHint.setTextColor(C_MUTED);
        ttlHint.setPadding(0, dp(4), 0, dp(2));
        c3.addView(ttlHint);
        c3.addView(purgeBtn);
        c3.addView(resetLog);
        box.addView(c3);

        TextView about = new TextView(this);
        about.setText("尘转音 0.8.12 测试版\n\n隐私优先：本应用不包含 INTERNET 权限，所有解析、还原、标签写入均在本机完成。\n仅用于还原你本人已合法保存的本地音乐文件，请尊重版权。\n架构已预留多平台格式适配器扩展点。");
        about.setTextSize(12);
        about.setTextColor(C_MUTED);
        about.setPadding(dp(2), dp(2), dp(2), dp(4));
        box.addView(about);

        Button disclaimerBtn = sheetSecondary("查看完整免责声明", true, new View.OnClickListener() {
            @Override public void onClick(View v) { showDisclaimer(); }
        });
        disclaimerBtn.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        box.addView(disclaimerBtn);

        settingsDialog = dlg().setView(sv).create();
        settingsDialog.setView(sv, 0, 0, 0, 0);
        settingsDialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(C_BG));
        settingsDialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        settingsDialog.show();
    }

    private View toggleRow(String title, String sub, String key, boolean initial,
                           CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        LinearLayout txt = vbox(this);
        txt.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView t = new TextView(this);
        t.setText(title); t.setTextSize(14); t.setTextColor(C_INK);
        txt.addView(t);
        TextView s = new TextView(this);
        s.setText(sub); s.setTextSize(11); s.setTextColor(C_MUTED);
        txt.addView(s);
        row.addView(txt);
        final CheckBox cb = new CheckBox(this);
        cb.setChecked(initial);
        cb.setButtonTintList(ColorStateList.valueOf(C_BRAND));
        if (listener != null) cb.setOnCheckedChangeListener(listener);
        row.addView(cb);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cb.toggle(); }
        });
        return row;
    }

    // ---------------- actions ----------------

    private void openTreePicker(int req) {
        openTreePicker(req, null);
    }

    private void openTreePicker(int req, Uri target) {
        pendingReauth = target;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        startActivityForResult(i, req);
    }

    private void reauthorize(DirectoryPrefs.Dir d) {
        openTreePicker(REQ_REAUTH, d.uri);
    }

    /** Whether two tree Uris point at the same volume + folder (ignores grant flags). */
    private static boolean sameTreePath(Uri a, Uri b) {
        try {
            return android.provider.DocumentsContract.getTreeDocumentId(a)
                    .equals(android.provider.DocumentsContract.getTreeDocumentId(b));
        } catch (Exception e) {
            return false;
        }
    }

    private void openFilePicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"*/*"});
        startActivityForResult(i, REQ_FILES);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        // Multi-file picks may carry only ClipData with a null getData().
        if (data.getData() == null && data.getClipData() == null) return;
        Uri uri = data.getData();
        if (req == REQ_ADD_DIR || req == REQ_OUT || req == REQ_REAUTH) {
            if (uri == null) return;
            if (req == REQ_REAUTH) {
                Uri old = pendingReauth;
                if (old != null) DirectoryPrefs.replace(this, old, uri);
                else DirectoryPrefs.grant(this, uri, false);
                pendingReauth = null;
                if (!DirectoryPrefs.isGranted(this, uri)) {
                    toast("重新授权未生效，请再试一次");
                    return;
                }
                boolean samePath = old != null && sameTreePath(old, uri);
                toast(samePath ? "已重新授权，记忆路径继续生效"
                        : "已授权新目录（与原记忆路径不同），将按新路径扫描");
            } else if (DirectoryPrefs.grant(this, uri, req == REQ_OUT) == null) {
                toast("授权失败，请重试");
                return;
            }
            dirs = DirectoryPrefs.load(this);
            refreshSettings();
            updateSummary();
            if (req != REQ_OUT) rescanAll();
        } else if (req == REQ_FILES) {
            Uri unifiedOut = DirectoryPrefs.outputUri(this);
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++)
                    uris.add(data.getClipData().getItemAt(i).getUri());
            } else uris.add(uri);
            int added = 0;
            for (Uri u : uris) {
                MediaLibrary.Item it = MediaLibrary.fromPickedFile(this, u);
                it.rootUri = unifiedOut;
                if (it.track != null) {
                    // Fast key only here (no file reads on the main thread); the content
                    // fingerprint is filled in on the worker when the record is written.
                    ConvertedLog.Entry e = ConvertedLog.find(converted, it);
                    if (e != null) restoreConverted(it, e);
                    added++;
                } else {
                    toast(it.name + "："
                            + (it.detail == null || it.detail.isEmpty() ? "无法解析" : it.detail));
                }
                // Keep unparsed picks visible (as 读取失败) instead of silently dropping them.
                items.add(it);
            }
            renderTracks();
            toast("已添加 " + added + " 首");
        }
    }

    private void rescanAll() {
        if (busy) { toast("转换进行中，完成后再扫描"); return; }
        final int gen = ++scanGen;
        converted = ConvertedLog.load(this);
        final java.util.Set<Long> knownSizes = ConvertedLog.sourceSizes(converted);
        final List<DirectoryPrefs.Dir> targets = new ArrayList<>();
        for (DirectoryPrefs.Dir d : dirs) {
            if (d.enabled && DirectoryPrefs.isGranted(this, d.uri)) targets.add(d);
        }
        if (targets.isEmpty()) {
            items.clear();
            refreshSettings();
            renderTracks();
            return;
        }
        final Context app = getApplicationContext();
        final Handler ui = new Handler(Looper.getMainLooper());
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(true);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("正在快速发现文件…");
        progressDetail.setVisibility(View.VISIBLE);
        progressDetail.setText("第 1 步 / 2 · 仅枚举路径");
        final int totalDirs = targets.size();
        final boolean[] truncated = {false};
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final List<MediaLibrary.Item> found = new ArrayList<>();
                    final java.util.Set<String> seen = new java.util.HashSet<>();
                    for (int i = 0; i < targets.size(); i++) {
                        if (gen != scanGen) return;
                        final DirectoryPrefs.Dir d = targets.get(i);
                        final int idx = i + 1;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (gen == scanGen) {
                                    progressText.setText("正在发现：" + d.storageLabel());
                                    progressDetail.setText("目录 " + idx + " / " + totalDirs + " · 仅枚举路径");
                                }
                            }
                        });
                        try {
                            int[] stats = new int[2];
                            List<MediaLibrary.Item> part = MediaLibrary.scanTreeFast(
                                    app, d.uri, null, deepSniff, stats);
                            if (stats[1] != 0) truncated[0] = true;
                            for (MediaLibrary.Item it : part) {
                                if (seen.add(it.uri.toString())) {
                                    it.rootUri = d.uri;
                                    it.originLabel = d.storageLabel();
                                    found.add(it);
                                }
                            }
                        } catch (Exception e) {
                            final boolean granted = DirectoryPrefs.isGranted(app, d.uri);
                            final String why = e.getMessage() == null ? "未知错误" : e.getMessage();
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    toast(granted
                                            ? d.storageLabel() + " 扫描失败：" + why
                                            : d.storageLabel() + " 授权已失效，可点「重新授权」");
                                }
                            });
                        }
                    }
                    if (gen != scanGen) return;

                    // Phase 1 done: show the full filename list immediately.
                    applyConvertedStatus(found);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (gen != scanGen) return;
                            items = found;
                            progressText.setText("列表已就绪 · 正在补全封面与标签 0 / " + found.size());
                            progressDetail.setText("第 2 步 / 2 · 后台逐首解析，可先浏览");
                            renderTracks();
                            if (truncated[0]) toast("目录过大，仅显示前 " + MediaLibrary.MAX_NODES
                                    + " 个文件，可缩小授权目录范围或分批处理");
                        }
                    });

                    // Phase 2: enrich metadata/cover one by one with throttled UI refresh.
                    long lastRefresh = 0;
                    long gap = found.size() > 300 ? 400 : 180;
                    for (int i = 0; i < found.size(); i++) {
                        if (gen != scanGen) return;
                        final MediaLibrary.Item it = found.get(i);
                        final int idx = i + 1;
                        MediaLibrary.enrich(app, it);
                        ConvertedLog.Entry known = ConvertedLog.find(converted, it);
                        if (known != null) {
                            restoreConverted(it, known);
                        } else if (it.track != null && knownSizes.contains(it.size)) {
                            // Only pay for a 256KB read when some record could actually match.
                            String h = ConvertedLog.sourceHash(app, it.uri);
                            it.sourceHash = h;
                            if (!h.isEmpty()) {
                                ConvertedLog.Entry e = converted.get(ConvertedLog.contentKey(it.size, h));
                                if (e != null) restoreConverted(it, e);
                            }
                        }
                        long now = System.currentTimeMillis();
                        if (idx == found.size() || now - lastRefresh >= gap) {
                            lastRefresh = now;
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (gen != scanGen) return;
                                    progressText.setText("正在补全封面与标签 " + idx + " / " + found.size());
                                    progressDetail.setText("列表已就绪，解析中 · " + it.name);
                                    renderTracks();
                                }
                            });
                        }
                    }
                    final int all = found.size();
                    int done = 0;
                    for (MediaLibrary.Item it : found) if ("已转换".equals(it.status)) done++;
                    final int doneCount = done;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (gen != scanGen) return;
                            progress.setVisibility(View.GONE);
                            progressText.setVisibility(View.GONE);
                            progressDetail.setVisibility(View.GONE);
                            renderTracks();
                            if (autoConvert && !busy) startConversion();
                            else if (all > 0) toast("发现 " + all + " 个加密音频 · 已转换 " + doneCount + " 首");
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (gen != scanGen) return;
                            progress.setVisibility(View.GONE);
                            progressText.setVisibility(View.GONE);
                            progressDetail.setVisibility(View.GONE);
                            toast("扫描中断：" + e.getMessage());
                        }
                    });
                }
            }
        }).start();
    }

    private void startConversion() {
        if (busy) return;
        int selected = 0;
        for (MediaLibrary.Item it : items) if (it.selected) selected++;
        if (selected == 0) { toast("请先授权记忆目录或选择加密音频文件"); return; }
        final Uri unifiedOut = DirectoryPrefs.outputUri(this);
        Uri fallback = null;
        for (DirectoryPrefs.Dir d : dirs) {
            if (d.enabled && DirectoryPrefs.isGranted(this, d.uri)) { fallback = d.uri; break; }
        }
        if (unifiedOut != null && !DirectoryPrefs.isGranted(this, unifiedOut)) {
            toast("统一输出目录授权已失效，请重新授权");
            openTreePicker(REQ_REAUTH, unifiedOut);   // re-authorize the remembered output dir
            return;
        }
        if (unifiedOut == null && fallback == null) {
            toast("输出目录授权已失效，请重新授权");
            openTreePicker(REQ_ADD_DIR);
            return;
        }
        final Uri fallbackRoot = fallback;
        final Runnable proceed = new Runnable() {
            @Override public void run() { doStartConversion(unifiedOut, fallbackRoot); }
        };
        if (unifiedOut != null) {
            if (StorageCheck.confirmIfTight(this, StorageCheck.estimate(items), unifiedOut, proceed)) return;
        } else if (StorageCheck.confirmIfTightSplit(this, items, fallbackRoot, proceed)) {
            return;
        }
        proceed.run();
    }

    private void doStartConversion(final Uri unifiedOut, final Uri fallbackRoot) {
        if (busy) return;
        busy = true;
        startBtn.setEnabled(false);
        startBtn.setText("正在转换…");
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(false);
        progress.setProgress(0);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("准备中…");
        progressDetail.setVisibility(View.VISIBLE);
        progressDetail.setText("0% · 计算速度");
        liveLog.removeAllViews();
        final List<MediaLibrary.Item> snapshot = new ArrayList<>(items);
        try {
            ConvertEngine.run(getApplicationContext(), snapshot, plan, fallbackRoot, unifiedOut,
                    new ConvertEngine.Listener() {
                @Override public void onStart(int index, int total, String name) {
                    if (isFinishing() || isDestroyed()) return;
                    progress.setProgress(0);
                    progressText.setText("第 " + index + "/" + total + " 首：" + name);
                    progressDetail.setText("0% · 准备解封");
                    notifyProgress(index, total, 0, 0, 0);
                }
                @Override public void onProgress(int index, int total, String name,
                                                 int itemPct, int totalPct, long speedBps, long etaSec) {
                    if (isFinishing() || isDestroyed()) return;
                    progress.setProgress(totalPct);
                    progressText.setText("第 " + index + "/" + total + " 首：" + name
                            + " · 单曲 " + itemPct + "%");
                    progressDetail.setText("总进度 " + totalPct + "% · "
                            + String.format(Locale.ROOT, "%.1f", speedBps / (1024.0 * 1024.0))
                            + " MB/s · 剩余约 " + etaSec + " 秒");
                    notifyProgress(index, total, totalPct, itemPct, etaSec);
                }
                @Override public void onItem(ConvertEngine.Result r, int done, int total) {
                    if (isFinishing() || isDestroyed()) return;
                    progress.setProgress((int) (done * 100.0 / Math.max(1, total)));
                    appendLog(r);
                    if (previewUri == null && r.outputUri != null) showPreview(r);
                }
                @Override public void onFinish(ConvertEngine.Report report) {
                    busy = false;
                    clearProgressNotification();
                    applyResults(report);
                    if (isFinishing() || isDestroyed()) return;
                    startBtn.setEnabled(true);
                    startBtn.setText("一键转换");
                    progress.setVisibility(View.GONE);
                    progressText.setVisibility(View.GONE);
                    progressDetail.setVisibility(View.GONE);
                    renderTracks();
                    showReport(report, firstPlayable(report));
                    speak("转换完成，成功 " + report.ok + " 首，跳过 " + report.skipped + " 首，失败 " + report.failed + " 首");
                    notifyDone(report);
                }
            });
        } catch (Exception e) {
            busy = false;
            startBtn.setEnabled(true);
            startBtn.setText("一键转换");
            toast("无法启动转换：" + e.getMessage());
        }
    }

    /** Fold finished results back into the visible items so filters/counts stay truthful. */
    private void applyResults(ConvertEngine.Report report) {
        converted = ConvertedLog.load(this);
        for (ConvertEngine.Result r : report.results) {
            MediaLibrary.Item it = r.item;
            if (it == null) continue;
            if ("已完成".equals(r.status) || "已跳过".equals(r.status)) {
                it.status = "已转换";
                it.selected = false;
                it.outputUri = r.outputUri;
                it.outputPath = r.outputPath;
                it.outputMime = r.outputMime;
                it.outputSize = r.outputSize;
                it.formatLabel = r.formatLabel;
                it.convertedKey = ConvertedLog.fastKey(it.uri, it.size);
                it.detail = "已跳过".equals(r.status) ? r.message : "";
            } else {
                it.status = "失败";
                it.detail = r.message;
            }
        }
    }

    private ConvertEngine.Result firstPlayable(ConvertEngine.Report report) {
        for (ConvertEngine.Result r : report.results) {
            if (r.outputUri != null) return r;
        }
        return null;
    }

    private void notifyProgress(int idx, int total, int totalPct, int itemPct, long etaSec) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            // minSdk is 26, so the channel constructor is always available.
            nm.createNotificationChannel(new NotificationChannel("chenzhuanyin_progress",
                    "转换进度", NotificationManager.IMPORTANCE_LOW));
            Notification.Builder nb = new Notification.Builder(this, "chenzhuanyin_progress");
            nb.setContentTitle("尘转音 · 转换中 " + totalPct + "%")
              .setContentText("第 " + idx + "/" + total + " 首 · 剩余约 " + etaSec + " 秒")
              .setSmallIcon(android.R.drawable.ic_media_play)
              .setProgress(100, totalPct, false)
              .setOngoing(true);
            nm.notify(1000, nb.build());
        } catch (Exception ignored) {}
    }

    private void clearProgressNotification() {
        try {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(1000);
        } catch (Exception ignored) {}
    }

    private void appendLog(final ConvertEngine.Result r) {
        LinearLayout v = vbox(this);
        v.setBackgroundColor("失败".equals(r.status) ? C_LOG_ERR_BG : C_LOG_OK_BG);
        v.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(6));
        v.setLayoutParams(lp);
        v.setBackground(shape("失败".equals(r.status) ? C_LOG_ERR_BG : C_LOG_OK_BG, dp(10), 0, 0));
        TextView t = new TextView(this);
        t.setText(r.item.name + "  →  " + r.status + "  " + r.message);
        t.setTextSize(12);
        t.setTextColor("失败".equals(r.status) ? C_RED : C_INK);
        v.addView(t);
        StringBuilder steps = new StringBuilder();
        for (ConvertEngine.Step s : r.steps) steps.append(s.title).append(" (").append(s.ms).append("ms)  ");
        TextView d = new TextView(this);
        d.setText(steps.toString());
        d.setTextSize(10);
        d.setTextColor(C_MUTED);
        v.addView(d);
        if (r.outputUri != null) {
            v.addView(smallBtn("▶ 试听这首", new View.OnClickListener() {
                @Override public void onClick(View vv) {
                    showPreview(r);
                    preview.toggle(MainActivity.this, previewUri, previewListener);
                }
            }));
        }
        v.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View vv) { showStepTrace(r); }
        });
        liveLog.addView(v, 0);
    }

    private void showStepTrace(ConvertEngine.Result r) {
        LinearLayout body = vbox(this);
        if (r.steps != null) {
            for (ConvertEngine.Step s : r.steps) {
                sheetSection(body, (s.ok ? "✓ " : "✗ ") + s.title + "  [" + s.ms + " ms]", s.detail);
            }
        }
        sheetSection(body, "本地智能说明", SmartOrganizer.explainDecision(r.item.track, plan));
        showSheet("可解释转换链路",
                r.item.name + " · " + r.status + " · " + r.message,
                body, act("关闭", null));
    }

    /** Fixed structure: title + stats row + explanation + actions, all on the shared sheet spec. */
    private void showReport(ConvertEngine.Report report, final ConvertEngine.Result playable) {
        LinearLayout body = vbox(this);
        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        int[] vals = {report.ok, report.skipped, report.failed};
        String[] labels = {"成功", "跳过", "失败"};
        int[] colors = {C_GREEN, C_MUTED, C_RED};
        for (int i = 0; i < 3; i++) {
            LinearLayout cell = vbox(this);
            cell.setBackground(shape(C_BRAND_SOFT, dp(12), 0, 0));
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(dp(8), dp(10), dp(8), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.setMargins(i == 0 ? 0 : dp(6), 0, 0, dp(8));
            cell.setLayoutParams(lp);
            TextView num = new TextView(this);
            num.setText(String.valueOf(vals[i]));
            num.setTextSize(20);
            num.setTextColor(colors[i]);
            num.setTypeface(null, Typeface.BOLD);
            cell.addView(num);
            TextView lab = new TextView(this);
            lab.setText(labels[i]);
            lab.setTextSize(11);
            lab.setTextColor(C_MUTED);
            cell.addView(lab);
            stats.addView(cell);
        }
        body.addView(stats);
        String note = report.failed > 0
                ? "提示：点击列表中失败条目可查看具体原因与处理建议。"
                : "所有音频均在本机完成还原，源文件"
                  + (plan.keepSource ? "已完整保留。" : "已按设置尝试清理（个别失败见各条目）。")
                  + "\n可点「试听首曲」在本机播放，确认音质与标签无误。";
        sheetSection(body, "", note);
        SheetAction secondary = playable == null ? null : actSoft("试听首曲",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPreview(playable);
                        preview.toggle(MainActivity.this, previewUri, previewListener);
                    }
                });
        showSheet("转换报告",
                "共 " + (report.ok + report.skipped + report.failed) + " 首 · 全程本机离线完成",
                body, act("完成", null), secondary);
    }

    private void notifyDone(ConvertEngine.Report report) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel("chenzhuanyin_done", "转换完成",
                    NotificationManager.IMPORTANCE_DEFAULT));
            Notification.Builder nb = new Notification.Builder(this, "chenzhuanyin_done");
            nb.setContentTitle("尘转音 · 转换完成")
              .setContentText("成功 " + report.ok + " 首，跳过 " + report.skipped + " 首，失败 " + report.failed + " 首")
              .setSmallIcon(android.R.drawable.ic_media_play)
              .setAutoCancel(true);
            nm.notify(1001, nb.build());
        } catch (Exception ignored) {}
    }

    private String pendingSpeak;
    private boolean ttsReady = false;

    private void ensureTts() {
        if (tts != null) return;
        try {
            tts = new TextToSpeech(getApplicationContext(), new TextToSpeech.OnInitListener() {
                @Override public void onInit(int status) {
                    if (status == TextToSpeech.SUCCESS) {
                        ttsReady = true;
                        try { tts.setLanguage(Locale.CHINA); } catch (Exception ignored) {}
                        String p = pendingSpeak;
                        pendingSpeak = null;
                        if (p != null) {
                            try { tts.speak(p, TextToSpeech.QUEUE_FLUSH, null, "ev"); }
                            catch (Exception ignored) {}
                        }
                    } else {
                        pendingSpeak = null;
                    }
                }
            });
        } catch (Exception ignored) {}
    }

    private void speak(String text) {
        if (!prefs.getBoolean(K_TTS, false)) return;
        ensureTts();
        if (tts == null) return;
        if (ttsReady) {
            // Engine ready: speak directly, and never leave stale text queued.
            try { tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ev"); } catch (Exception ignored) {}
        } else {
            // Still initializing: queue exactly one utterance for onInit, so the same
            // sentence is never spoken twice.
            pendingSpeak = text;
        }
    }

    // ---------------- view helpers ----------------

    private void updateSummary() {
        if (planSummary == null) return;
        int n = 0, done = 0;
        for (MediaLibrary.Item it : items) {
            if (it.selected) n++;
            if ("已转换".equals(it.status)) done++;
        }
        Uri out = DirectoryPrefs.outputUri(this);
        String rootName = out == null ? "记忆目录原位置" : "统一输出目录";
        planSummary.setText("待转换 " + n + " 首 · 已转换 " + done + " 首 · " + rootName
                + (plan.keepSource ? " · 保留源文件" : " · 清理源文件"));
        startBtn.setText(n > 0 ? "一键转换新增 (" + n + ")" : "一键转换");
    }

    private void toast(final String msg) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) return;
                try { Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show(); }
                catch (Exception ignored) {}
            }
        });
    }

    private static LinearLayout vbox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private View space(int px) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(px, px));
        return v;
    }

    private int dp(int v) {
        if (density <= 0f) density = getResources().getDisplayMetrics().density;
        return (int) (v * density + 0.5f);
    }

    private static GradientDrawable shape(int color, int radius, int strokeColor, int strokeWidth) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        if (strokeWidth > 0) d.setStroke(strokeWidth, strokeColor);
        return d;
    }

    private Button smallBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setTextColor(C_BRAND);
        b.setBackground(shape(C_BRAND_SOFT, dp(12), C_CHIP_BORDER, 1));
        b.setPadding(dp(12), dp(5), dp(12), dp(5));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setOnClickListener(l);
        return b;
    }
}
