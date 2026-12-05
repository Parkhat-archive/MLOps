package com.parkhat.voicereader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.core.app.NotificationCompat;
import androidx.media.app.NotificationCompat.MediaStyle;

import com.getcapacitor.JSObject;

import java.io.File;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Reads a text aloud in the background with the phone's own voice.
 *
 * The voice is rendered sentence by sentence into small WAV files (TextToSpeech.synthesizeToFile),
 * a dozen sentences ahead of playback, and the files are played one after another by a
 * MediaPlayer inside a foreground service — like a music player, so Android keeps it running
 * with the screen off or another app open. Files are cached by voice + sentence text, so an
 * edited sentence is re-voiced and everything else is reused.
 */
public class ReaderService extends Service {

    static final String ACTION_START = "start", ACTION_PAUSE = "pause", ACTION_RESUME = "resume",
        ACTION_STOP = "stop", ACTION_NEXT = "next", ACTION_PREV = "prev";
    private static final String CHANNEL = "reading";
    private static final int NOTIF_ID = 7;
    private static final int AHEAD = 12;                 // sentences voiced ahead of playback
    private static final long CACHE_LIMIT = 600L * 1024 * 1024;

    /** What to read; handed over by the plugin (too big for an Intent). */
    static class Job {
        List<String> texts = new ArrayList<>();
        int start;
        String engine, voice, title;
        float rate = 1f;
    }

    static volatile Job pending;
    static volatile boolean running, playingNow;
    static volatile int currentIndex;
    private static ReaderService self;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Job job;
    private int index;
    private float rate = 1f;
    private boolean playing, waiting;
    private TextToSpeech tts;
    private String ttsEngine = null;
    private boolean ttsReady;
    private final Set<String> synthesizing = new HashSet<>();
    private MediaPlayer player;
    private MediaSessionCompat session;
    private PowerManager.WakeLock cpuLock;
    private AudioManager audio;
    private AudioFocusRequest focusRequest;
    private boolean pausedByFocus;
    private File dir;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        self = this;
        running = true;
        dir = new File(getFilesDir(), "tts");
        dir.mkdirs();
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voicereader:reading");
        cpuLock.setReferenceCounted(false);
        createChannel();
        session = new MediaSessionCompat(this, "VoiceReader");
        session.setCallback(new MediaSessionCompat.Callback() {
            @Override public void onPlay() { resumeReading(); }
            @Override public void onPause() { pauseReading(); }
            @Override public void onStop() { stopEverything(); }
            @Override public void onSkipToNext() { jump(1); }
            @Override public void onSkipToPrevious() { jump(-1); }
        });
        session.setActive(true);
        trimCache();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // always go foreground first: Android requires it soon after startForegroundService
        goForeground();
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_START.equals(action)) {
            Job j = pending; pending = null;
            if (j != null) startJob(j);
        } else if (ACTION_PAUSE.equals(action)) pauseReading();
        else if (ACTION_RESUME.equals(action)) resumeReading();
        else if (ACTION_STOP.equals(action)) stopEverything();
        else if (ACTION_NEXT.equals(action)) jump(1);
        else if (ACTION_PREV.equals(action)) jump(-1);
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        running = false; playingNow = false; self = null;
        releasePlayer();
        if (tts != null) { try { tts.shutdown(); } catch (Exception ignored) { } }
        if (session != null) session.release();
        if (cpuLock.isHeld()) cpuLock.release();
        abandonFocus();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ reading control

    private void startJob(Job j) {
        job = j;
        index = Math.max(0, Math.min(j.start, j.texts.size() - 1));
        rate = j.rate;
        playing = true;
        releasePlayer();
        if (!j.engine.equals(ttsEngine) || tts == null) openEngine(j.engine);
        else { applyVoice(); fillAhead(); playCurrent(); }
        acquire();
        updateSession();
        emitState();
    }

    private void openEngine(String engine) {
        if (tts != null) { try { tts.shutdown(); } catch (Exception ignored) { } }
        ttsReady = false;
        synthesizing.clear();
        ttsEngine = engine;
        TextToSpeech.OnInitListener onInit = status -> main.post(() -> {
            if (status != TextToSpeech.SUCCESS) { error("Голосовой движок не запустился"); return; }
            ttsReady = true;
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { main.post(() -> synthDone(id, true)); }
                @Override public void onError(String id) { main.post(() -> synthDone(id, false)); }
                @Override public void onError(String id, int code) { main.post(() -> synthDone(id, false)); }
            });
            applyVoice();
            fillAhead();
            playCurrent();
        });
        tts = engine == null || engine.isEmpty() ? new TextToSpeech(this, onInit) : new TextToSpeech(this, onInit, engine);
    }

    private void applyVoice() {
        if (tts == null || !ttsReady) return;
        tts.setSpeechRate(1f);                       // speed is applied by the player, files stay reusable
        try {
            if (job.voice != null && !job.voice.isEmpty() && tts.getVoices() != null) {
                for (Voice v : tts.getVoices()) if (v.getName().equals(job.voice)) { tts.setVoice(v); return; }
            }
            tts.setLanguage(new java.util.Locale("ru", "RU"));
        } catch (Exception ignored) {
        }
    }

    private void pauseReading() {
        if (job == null) return;
        playing = false;
        if (player != null && player.isPlaying()) player.pause();
        release();
        updateSession();
        emitState();
    }

    private void resumeReading() {
        if (job == null) return;
        playing = true;
        acquire();
        if (player != null && !waiting) { requestFocus(); player.start(); }
        else playCurrent();
        updateSession();
        emitState();
    }

    private void jump(int delta) {
        if (job == null) return;
        index = Math.max(0, Math.min(job.texts.size() - 1, index + delta));
        releasePlayer();
        emitIndex();
        if (playing) { fillAhead(); playCurrent(); } else updateSession();
    }

    private void stopEverything() {
        playing = false;
        releasePlayer();
        emitState();
        JSObject o = new JSObject(); o.put("reason", "stopped");
        NativeReaderPlugin.emit("stopped", o);
        stopForeground(true);
        stopSelf();
    }

    static void setRateStatic(float r) {
        ReaderService s = self;
        if (s == null) return;
        s.main.post(() -> {
            s.rate = r;
            if (s.player != null && Build.VERSION.SDK_INT >= 23) {
                try {
                    boolean was = s.player.isPlaying();
                    s.player.setPlaybackParams(new PlaybackParams().setSpeed(r));
                    if (!was) s.player.pause();     // setting params starts playback on some devices
                } catch (Exception ignored) { }
            }
        });
    }

    // ------------------------------------------------------------------ voicing ahead

    private File fileFor(int i) {
        return new File(dir, hash(ttsEngine + "|" + job.voice + "|" + job.texts.get(i)) + ".wav");
    }

    private void fillAhead() {
        if (job == null || !ttsReady) return;
        int end = Math.min(job.texts.size(), index + AHEAD);
        for (int i = index; i < end; i++) {
            File f = fileFor(i);
            String id = f.getName();
            if (f.exists() && f.length() > 44 || synthesizing.contains(id)) continue;
            String text = job.texts.get(i).trim();
            if (text.isEmpty()) continue;
            synthesizing.add(id);
            File tmp = new File(dir, id + ".part");
            Bundle params = new Bundle();
            params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id);
            int r = tts.synthesizeToFile(text, params, tmp, id);
            if (r != TextToSpeech.SUCCESS) { synthesizing.remove(id); error("Голос не смог озвучить предложение " + (i + 1)); }
        }
    }

    private void synthDone(String id, boolean ok) {
        synthesizing.remove(id);
        File tmp = new File(dir, id + ".part");
        if (ok && tmp.exists()) tmp.renameTo(new File(dir, id));
        else { tmp.delete(); if (!ok) log("не удалось озвучить фрагмент " + id); }
        if (waiting && playing && job != null && fileFor(index).getName().equals(id)) playCurrent();
    }

    // ------------------------------------------------------------------ playback

    private void playCurrent() {
        if (job == null || !playing) return;
        if (index >= job.texts.size()) { finished(); return; }
        String text = job.texts.get(index).trim();
        if (text.isEmpty()) { index++; emitIndex(); playCurrent(); return; }
        File f = fileFor(index);
        fillAhead();
        if (!f.exists() || f.length() <= 44) { waiting = true; return; }   // still being voiced
        waiting = false;
        releasePlayer();
        try {
            player = new MediaPlayer();
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            if (Build.VERSION.SDK_INT >= 23 && Math.abs(rate - 1f) > 0.01f) player.setPlaybackParams(new PlaybackParams().setSpeed(rate));
            player.setOnCompletionListener(mp -> {
                index++;
                if (job != null && index >= job.texts.size()) { finished(); return; }
                emitIndex();
                playCurrent();
            });
            player.setOnErrorListener((mp, what, extra) -> { log("ошибка плеера " + what + "/" + extra); f.delete(); main.post(this::playCurrent); return true; });
            requestFocus();
            player.start();
            currentIndex = index;
            playingNow = true;
            updateSession();
        } catch (Exception e) {
            log("не удалось проиграть: " + e.getMessage());
            f.delete();
            main.postDelayed(this::playCurrent, 200);
        }
    }

    private void finished() {
        playing = false;
        playingNow = false;
        releasePlayer();
        release();
        NativeReaderPlugin.emit("ended", new JSObject());
        updateSession();
        emitState();
    }

    private void releasePlayer() {
        if (player != null) { try { player.release(); } catch (Exception ignored) { } player = null; }
        playingNow = false;
    }

    // ------------------------------------------------------------------ audio focus, cpu

    private void requestFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setOnAudioFocusChangeListener(this::onFocus, main).build();
            }
            audio.requestAudioFocus(focusRequest);
        } else {
            audio.requestAudioFocus(this::onFocus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
    }

    private void abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) audio.abandonAudioFocusRequest(focusRequest);
    }

    private void onFocus(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) { pausedByFocus = false; pauseReading(); log("пауза: звук забрало другое приложение"); }
        else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) { if (playing) { pausedByFocus = true; pauseReading(); } }
        else if (change == AudioManager.AUDIOFOCUS_GAIN && pausedByFocus) { pausedByFocus = false; resumeReading(); }
    }

    private void acquire() { if (!cpuLock.isHeld()) cpuLock.acquire(6 * 60 * 60 * 1000L); }
    private void release() { if (cpuLock.isHeld()) cpuLock.release(); }

    // ------------------------------------------------------------------ notification & lock screen

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Чтение вслух", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        }
    }

    private PendingIntent action(String a, int code) {
        Intent i = new Intent(this, ReaderService.class).setAction(a);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String title = job != null ? job.title : "Голосовой чтец";
        String text = job != null && index < job.texts.size() ? job.texts.get(index) : "";
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(waiting ? "Озвучиваю…" : text)
            .setContentIntent(content)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Назад", action(ACTION_PREV, 1))
            .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play, playing ? "Пауза" : "Читать", action(playing ? ACTION_PAUSE : ACTION_RESUME, 2))
            .addAction(android.R.drawable.ic_media_next, "Вперёд", action(ACTION_NEXT, 3))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", action(ACTION_STOP, 4))
            .setStyle(new MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void goForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NOTIF_ID, n);
    }

    private void updateSession() {
        if (session == null) return;
        long actions = PlaybackStateCompat.ACTION_PLAY | PlaybackStateCompat.ACTION_PAUSE | PlaybackStateCompat.ACTION_PLAY_PAUSE
            | PlaybackStateCompat.ACTION_SKIP_TO_NEXT | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS | PlaybackStateCompat.ACTION_STOP;
        session.setPlaybackState(new PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED, index, rate).build());
        if (job != null && index < job.texts.size()) {
            session.setMetadata(new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, job.texts.get(index))
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, job.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "Голосовой чтец").build());
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotification());
    }

    // ------------------------------------------------------------------ talking to the page

    private void emitIndex() {
        currentIndex = index;
        JSObject o = new JSObject(); o.put("index", index);
        NativeReaderPlugin.emit("index", o);
    }

    private void emitState() {
        JSObject o = new JSObject(); o.put("playing", playing); o.put("index", index);
        NativeReaderPlugin.emit("state", o);
    }

    private void error(String msg) {
        JSObject o = new JSObject(); o.put("message", msg);
        NativeReaderPlugin.emit("error", o);
    }

    private void log(String msg) {
        JSObject o = new JSObject(); o.put("message", msg);
        NativeReaderPlugin.emit("log", o);
    }

    // ------------------------------------------------------------------ helpers

    private void trimCache() {
        File[] files = dir.listFiles();
        if (files == null) return;
        long total = 0;
        for (File f : files) { if (f.getName().endsWith(".part")) f.delete(); else total += f.length(); }
        if (total <= CACHE_LIMIT) return;
        files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File f : files) { if (total <= CACHE_LIMIT * 0.8) break; total -= f.length(); f.delete(); }
    }

    private static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
