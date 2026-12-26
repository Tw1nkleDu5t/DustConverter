package com.stardust.musicconverter;

import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

/**
 * Local playback test for converted files via SAF content:// Uri.
 * On Shanling M7, AGLO routes this straight to the ES9038Pro hardware DAC losslessly.
 */
final class AudioPreview {
    interface Listener {
        void onState(boolean playing, int position, int duration, String message);
    }

    private MediaPlayer mp;
    private Uri current;
    private Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (mp != null && listener != null) {
                try {
                    listener.onState(mp.isPlaying(), mp.getCurrentPosition(), mp.getDuration(), "");
                } catch (Exception ignored) {}
            }
            ui.postDelayed(this, 400);
        }
    };

    boolean isPlaying(Uri uri) {
        return mp != null && current != null && current.equals(uri) && mp.isPlaying();
    }

    void toggle(Context ctx, Uri uri, Listener l) {
        this.listener = l;
        if (current != null && current.equals(uri) && mp != null) {
            if (mp.isPlaying()) {
                mp.pause();
                ui.removeCallbacks(ticker);
                l.onState(false, mp.getCurrentPosition(), mp.getDuration(), "已暂停");
            } else {
                try {
                    mp.start();
                    ui.post(ticker);
                    l.onState(true, mp.getCurrentPosition(), mp.getDuration(), "播放中 · 走本机硬件 DAC");
                } catch (Exception e) {
                    l.onState(false, 0, 0, "播放失败：" + e.getMessage());
                }
            }
            return;
        }
        release();
        current = uri;
        MediaPlayer p = new MediaPlayer();
        mp = p;
        try {
            p.setDataSource(ctx, uri);
            p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer mediaPlayer) {
                    mediaPlayer.start();
                    ui.post(ticker);
                    if (listener != null) listener.onState(true, 0, mediaPlayer.getDuration(),
                            "播放中 · 本机音频输出");
                }
            });
            p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer mediaPlayer) {
                    ui.removeCallbacks(ticker);
                    if (listener != null) listener.onState(false, 0, 0, "试听完成");
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer mediaPlayer, int what, int extra) {
                    ui.removeCallbacks(ticker);
                    if (listener != null) listener.onState(false, 0, 0,
                            "无法播放此文件，可尝试「用本机播放器打开」");
                    return true;
                }
            });
            p.prepareAsync();
        } catch (Exception e) {
            release();
            l.onState(false, 0, 0, "无法打开音频：" + e.getMessage());
        }
    }

    void seekTo(int ms) {
        try { if (mp != null) mp.seekTo(ms); } catch (Exception ignored) {}
    }

    void release() {
        ui.removeCallbacks(ticker);
        if (mp != null) {
            try { mp.stop(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
            mp = null;
        }
        current = null;
    }
}
