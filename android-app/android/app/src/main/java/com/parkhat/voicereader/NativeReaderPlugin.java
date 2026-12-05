package com.parkhat.voicereader;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.util.Base64;
import android.view.WindowManager;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Bridge between the web app and Android:
 *  - lists the phone's speech engines and their Russian voices;
 *  - hands the text to {@link ReaderService}, which voices it into small audio files ahead of
 *    playback and plays them one by one in the background;
 *  - speech recognition for dictated edits, saving files to Downloads, keeping the screen on,
 *    opening battery / autostart settings.
 */
@CapacitorPlugin(
    name = "NativeReader",
    permissions = {
        @Permission(alias = "microphone", strings = { Manifest.permission.RECORD_AUDIO }),
        @Permission(alias = "notifications", strings = { "android.permission.POST_NOTIFICATIONS" })
    }
)
public class NativeReaderPlugin extends Plugin {

    static NativeReaderPlugin instance;
    private SpeechRecognizer recognizer;
    private PluginCall recognizeCall;

    @Override
    public void load() {
        instance = this;
    }

    /** Called by the service to tell the page what is happening (works while the app is hidden too). */
    static void emit(String event, JSObject data) {
        NativeReaderPlugin p = instance;
        if (p != null) p.notifyListeners(event, data, true);
    }

    // ---------------------------------------------------------------- voices

    @PluginMethod
    public void getVoices(final PluginCall call) {
        final JSArray voices = new JSArray();
        final JSArray engines = new JSArray();
        final List<TextToSpeech.EngineInfo> list = new ArrayList<>();
        final TextToSpeech probe = new TextToSpeech(getContext(), status -> { });
        list.addAll(probe.getEngines());
        final String defaultEngine = probe.getDefaultEngine();
        probe.shutdown();
        for (TextToSpeech.EngineInfo e : list) {
            JSObject o = new JSObject();
            o.put("name", e.name);
            o.put("label", e.label);
            o.put("isDefault", e.name.equals(defaultEngine));
            engines.put(o);
        }
        collectVoices(list, 0, voices, () -> {
            JSObject ret = new JSObject();
            ret.put("engines", engines);
            ret.put("voices", voices);
            ret.put("defaultEngine", defaultEngine);
            call.resolve(ret);
        });
    }

    /** Opens each engine in turn (engines start asynchronously) and collects its Russian voices. */
    private void collectVoices(final List<TextToSpeech.EngineInfo> engines, final int i, final JSArray out, final Runnable done) {
        if (i >= engines.size()) { done.run(); return; }
        final TextToSpeech.EngineInfo info = engines.get(i);
        final TextToSpeech[] holder = new TextToSpeech[1];
        holder[0] = new TextToSpeech(getContext(), status -> {
            try {
                if (status == TextToSpeech.SUCCESS && holder[0].getVoices() != null) {
                    for (Voice v : holder[0].getVoices()) {
                        Locale l = v.getLocale();
                        if (l == null || !"ru".equals(l.getLanguage())) continue;
                        boolean notInstalled = v.getFeatures() != null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED);
                        JSObject o = new JSObject();
                        o.put("engine", info.name);
                        o.put("engineLabel", info.label);
                        o.put("name", v.getName());
                        o.put("network", v.isNetworkConnectionRequired());
                        o.put("quality", v.getQuality());
                        o.put("installed", !notInstalled);
                        out.put(o);
                    }
                }
            } catch (Exception ignored) {
            }
            try { holder[0].shutdown(); } catch (Exception ignored) { }
            getBridge().executeOnMainThread(() -> collectVoices(engines, i + 1, out, done));
        }, info.name);
    }

    // ---------------------------------------------------------------- reading

    @PluginMethod
    public void speak(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 33 && getPermissionState("notifications") != PermissionState.GRANTED) {
            // the reading notification is what keeps the service alive; ask once, read anyway
            requestPermissionForAlias("notifications", call, "afterNotificationPermission");
            return;
        }
        startReading(call);
    }

    @PermissionCallback
    private void afterNotificationPermission(PluginCall call) {
        startReading(call);
    }

    private void startReading(PluginCall call) {
        try {
            JSONArray items = call.getArray("items");
            List<String> texts = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                texts.add(it.optString("text", ""));
            }
            ReaderService.Job job = new ReaderService.Job();
            job.texts = texts;
            job.start = call.getInt("start", 0);
            job.engine = call.getString("engine", "");
            job.voice = call.getString("voice", "");
            job.rate = call.getFloat("rate", 1f);
            job.title = call.getString("title", "Голосовой чтец");
            ReaderService.pending = job;
            Intent intent = new Intent(getContext(), ReaderService.class).setAction(ReaderService.ACTION_START);
            ContextCompat.startForegroundService(getContext(), intent);
            call.resolve();
        } catch (Exception e) {
            call.reject("Не удалось начать чтение: " + e.getMessage());
        }
    }

    private void sendToService(String action) {
        Intent intent = new Intent(getContext(), ReaderService.class).setAction(action);
        if (ReaderService.running) getContext().startService(intent);
    }

    @PluginMethod
    public void pause(PluginCall call) { sendToService(ReaderService.ACTION_PAUSE); call.resolve(); }

    @PluginMethod
    public void resume(PluginCall call) { sendToService(ReaderService.ACTION_RESUME); call.resolve(); }

    @PluginMethod
    public void stop(PluginCall call) { sendToService(ReaderService.ACTION_STOP); call.resolve(); }

    @PluginMethod
    public void setRate(PluginCall call) {
        ReaderService.setRateStatic(call.getFloat("rate", 1f));
        call.resolve();
    }

    @PluginMethod
    public void status(PluginCall call) {
        JSObject o = new JSObject();
        o.put("running", ReaderService.running);
        o.put("playing", ReaderService.playingNow);
        o.put("index", ReaderService.currentIndex);
        call.resolve(o);
    }

    @PluginMethod
    public void clearAudio(PluginCall call) {
        File dir = new File(getContext().getFilesDir(), "tts");
        long freed = 0;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) { freed += f.length(); f.delete(); }
        JSObject o = new JSObject();
        o.put("freed", freed);
        call.resolve(o);
    }

    @PluginMethod
    public void audioUsage(PluginCall call) {
        File dir = new File(getContext().getFilesDir(), "tts");
        long total = 0; int n = 0;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) { total += f.length(); n++; }
        JSObject o = new JSObject();
        o.put("bytes", total);
        o.put("files", n);
        call.resolve(o);
    }

    // ---------------------------------------------------------------- speech recognition

    @PluginMethod
    public void recognize(PluginCall call) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "afterMicPermission");
            return;
        }
        startRecognition(call);
    }

    @PermissionCallback
    private void afterMicPermission(PluginCall call) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            call.reject("Нет доступа к микрофону", "not_granted");
            return;
        }
        startRecognition(call);
    }

    private void startRecognition(final PluginCall call) {
        getBridge().executeOnMainThread(() -> {
            if (!SpeechRecognizer.isRecognitionAvailable(getContext())) {
                call.reject("Распознавание речи недоступно на телефоне", "unavailable");
                return;
            }
            if (recognizer != null) { try { recognizer.destroy(); } catch (Exception ignored) { } }
            recognizeCall = call;
            recognizer = SpeechRecognizer.createSpeechRecognizer(getContext());
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) { emit("listening", new JSObject()); }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float rmsdB) { }
                @Override public void onBufferReceived(byte[] buffer) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onError(int error) {
                    PluginCall c = recognizeCall; recognizeCall = null;
                    if (c != null) {
                        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            JSObject o = new JSObject(); o.put("text", ""); c.resolve(o);
                        } else c.reject("Ошибка распознавания " + error, String.valueOf(error));
                    }
                }
                @Override public void onResults(Bundle results) {
                    PluginCall c = recognizeCall; recognizeCall = null;
                    ArrayList<String> r = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    JSObject o = new JSObject();
                    o.put("text", r != null && !r.isEmpty() ? r.get(0) : "");
                    if (c != null) c.resolve(o);
                }
                @Override public void onPartialResults(Bundle partial) {
                    ArrayList<String> r = partial.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (r != null && !r.isEmpty()) { JSObject o = new JSObject(); o.put("text", r.get(0)); emit("partial", o); }
                }
                @Override public void onEvent(int eventType, Bundle params) { }
            });
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, call.getString("lang", "ru-RU"));
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            recognizer.startListening(intent);
        });
    }

    @PluginMethod
    public void stopRecognize(PluginCall call) {
        getBridge().executeOnMainThread(() -> { if (recognizer != null) recognizer.stopListening(); });
        call.resolve();
    }

    // ---------------------------------------------------------------- files, screen, settings

    /** Saves a file into the phone's Downloads folder. data = base64. */
    @PluginMethod
    public void saveFile(PluginCall call) {
        String name = call.getString("name", "file.txt");
        String mime = call.getString("mime", "text/plain");
        String data = call.getString("data", "");
        try {
            byte[] bytes = Base64.decode(data, Base64.DEFAULT);
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContext().getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new Exception("нет доступа к папке «Загрузки»");
                try (OutputStream os = getContext().getContentResolver().openOutputStream(uri)) { os.write(bytes); }
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                dir.mkdirs();
                try (FileOutputStream os = new FileOutputStream(new File(dir, name))) { os.write(bytes); }
            }
            JSObject o = new JSObject(); o.put("name", name); call.resolve(o);
        } catch (Exception e) {
            call.reject("Не удалось сохранить файл: " + e.getMessage());
        }
    }

    /** Opens a web link in the phone's browser (links can't open new windows inside the app). */
    @PluginMethod
    public void openUrl(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(call.getString("url", ""))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Не удалось открыть ссылку: " + e.getMessage());
        }
    }

    @PluginMethod
    public void copyText(PluginCall call) {
        final String text = call.getString("text", "");
        getBridge().executeOnMainThread(() -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Голосовой чтец", text));
            call.resolve();
        });
    }

    @PluginMethod
    public void keepAwake(PluginCall call) {
        final boolean on = Boolean.TRUE.equals(call.getBoolean("on", false));
        getBridge().executeOnMainThread(() -> {
            if (on) getActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
        call.resolve();
    }

    @PluginMethod
    public void backgroundStatus(PluginCall call) {
        PowerManager pm = (PowerManager) getContext().getSystemService(android.content.Context.POWER_SERVICE);
        JSObject o = new JSObject();
        o.put("batteryUnrestricted", pm != null && pm.isIgnoringBatteryOptimizations(getContext().getPackageName()));
        o.put("notifications", Build.VERSION.SDK_INT < 33 || getPermissionState("notifications") == PermissionState.GRANTED);
        o.put("manufacturer", Build.MANUFACTURER);
        call.resolve(o);
    }

    /** "battery" = remove battery restrictions; "autostart" = Xiaomi autostart list; "app" = app settings. */
    @PluginMethod
    public void openSettings(PluginCall call) {
        String what = call.getString("what", "app");
        String pkg = getContext().getPackageName();
        Intent intent;
        if ("battery".equals(what)) {
            intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + pkg));
        } else if ("autostart".equals(what)) {
            intent = new Intent().setComponent(new ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"));
        } else if ("tts".equals(what)) {
            intent = new Intent("com.android.settings.TTS_SETTINGS");
        } else {
            intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            getContext().startActivity(intent);
            call.resolve();
        } catch (ActivityNotFoundException | SecurityException e) {
            try {
                Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(fallback);
                call.resolve();
            } catch (Exception e2) {
                call.reject("Не удалось открыть настройки");
            }
        }
    }
}
