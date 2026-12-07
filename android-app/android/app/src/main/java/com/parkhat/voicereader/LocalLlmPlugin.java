package com.parkhat.voicereader;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * On-device language model: downloads GGUF files into the app's private storage and runs them with llama.cpp.
 * Everything stays on the phone; the network is used only to download the model file once.
 */
@CapacitorPlugin(name = "LocalLlm")
public class LocalLlmPlugin extends Plugin {
    private final ExecutorService llmThread = Executors.newSingleThreadExecutor();
    private final ExecutorService netThread = Executors.newSingleThreadExecutor();
    private volatile boolean cancelDownload;
    private volatile String downloading;

    private File dir() {
        File d = new File(getContext().getFilesDir(), "models");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private File model(String name) {
        if (name == null || name.contains("/") || name.contains("..") || !name.endsWith(".gguf")) return null;
        return new File(dir(), name);
    }

    private static int threads() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(2, Math.min(4, cores / 2));
    }

    @PluginMethod
    public void info(PluginCall call) {
        JSObject r = new JSObject();
        JSArray files = new JSArray();
        File[] list = dir().listFiles();
        if (list != null) for (File f : list) {
            JSObject o = new JSObject();
            o.put("file", f.getName()); o.put("size", f.length());
            files.put(o);
        }
        r.put("files", files);
        r.put("downloading", downloading);
        String lp = LocalLlm.loadedPath();
        r.put("loaded", lp == null ? null : new File(lp).getName());
        r.put("threads", threads());
        r.put("freeBytes", dir().getUsableSpace());
        r.put("ramBytes", Runtime.getRuntime().maxMemory());
        call.resolve(r);
    }

    @PluginMethod
    public void download(final PluginCall call) {
        final String url = call.getString("url");
        final File dst = model(call.getString("file"));
        if (url == null || !url.startsWith("https://") || dst == null) { call.reject("bad arguments"); return; }
        if (downloading != null) { call.reject("уже скачивается " + downloading); return; }
        downloading = dst.getName();
        cancelDownload = false;
        netThread.execute(() -> {
            File part = new File(dst.getPath() + ".part");
            try {
                long have = part.exists() ? part.length() : 0;
                String cur = url;
                HttpURLConnection c;
                for (int hop = 0; ; hop++) {                       // follow redirects ourselves (HF → CDN, other host)
                    c = (HttpURLConnection) new URL(cur).openConnection();
                    c.setInstanceFollowRedirects(false);
                    c.setConnectTimeout(20000); c.setReadTimeout(60000);
                    c.setRequestProperty("User-Agent", "VoiceReader");
                    if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                    int code = c.getResponseCode();
                    String loc = c.getHeaderField("Location");
                    if (code / 100 != 3 || loc == null || hop >= 8) break;
                    cur = new URL(new URL(cur), loc).toString();
                    c.disconnect();
                }
                int code = c.getResponseCode();
                if (code == 416) { have = 0; part.delete(); throw new Exception("повторите загрузку"); }
                if (code != 200 && code != 206) throw new Exception("HTTP " + code);
                if (code == 200) have = 0;                       // server ignored Range: start over
                long total = have + Math.max(0, c.getContentLengthLong());
                if (dir().getUsableSpace() < total - have + 50_000_000L) throw new Exception("мало места на телефоне");
                try (InputStream in = c.getInputStream(); RandomAccessFile out = new RandomAccessFile(part, "rw")) {
                    out.setLength(have); out.seek(have);
                    byte[] buf = new byte[1 << 16];
                    long done = have, lastEmit = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cancelDownload) throw new Exception("отменено");
                        out.write(buf, 0, n); done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastEmit > 500) {
                            lastEmit = now;
                            JSObject p = new JSObject();
                            p.put("file", dst.getName()); p.put("done", done); p.put("total", total);
                            notifyListeners("progress", p, true);
                        }
                    }
                    if (total > 0 && done < total) throw new Exception("загрузка прервалась, нажмите ещё раз — продолжит с места остановки");
                }
                if (dst.exists()) dst.delete();
                if (!part.renameTo(dst)) throw new Exception("не удалось сохранить файл");
                JSObject r = new JSObject(); r.put("file", dst.getName()); r.put("size", dst.length());
                call.resolve(r);
            } catch (Exception e) {
                call.reject(e.getMessage() == null ? e.toString() : e.getMessage());
            } finally {
                downloading = null;
            }
        });
    }

    @PluginMethod
    public void cancelDownload(PluginCall call) { cancelDownload = true; call.resolve(); }

    @PluginMethod
    public void remove(final PluginCall call) {
        final File f = model(call.getString("file"));
        if (f == null) { call.reject("bad file"); return; }
        llmThread.execute(() -> {
            if (f.getPath().equals(LocalLlm.loadedPath())) LocalLlm.unload();
            f.delete(); new File(f.getPath() + ".part").delete();
            call.resolve();
        });
    }

    @PluginMethod
    public void generate(final PluginCall call) {
        final File f = model(call.getString("file"));
        if (f == null || !f.exists()) { call.reject("модель не скачана"); return; }
        final String system = call.getString("system", "");
        final String prompt = call.getString("prompt", "");
        final int maxTokens = call.getInt("maxTokens", 256);
        final float temp = call.getFloat("temperature", 0.2f);
        llmThread.execute(() -> {
            try {
                LocalLlm.ensureInit(getContext().getApplicationInfo().nativeLibraryDir);
                long t0 = System.currentTimeMillis();
                boolean fresh = !f.getPath().equals(LocalLlm.loadedPath());
                if (fresh) {
                    JSObject s = new JSObject(); s.put("state", "loading"); notifyListeners("state", s, true);
                }
                String err = LocalLlm.load(f.getPath(), threads());
                if (err != null) { call.reject(err); return; }
                long t1 = System.currentTimeMillis();
                JSObject s = new JSObject(); s.put("state", "generating"); notifyListeners("state", s, true);
                String[] res = LocalLlm.nativeGenerate(system, prompt, maxTokens, temp, piece -> {
                    JSObject p = new JSObject(); p.put("text", piece); notifyListeners("piece", p, true);
                });
                if (res[1] != null && (res[0] == null || res[0].isEmpty())) { call.reject(res[1]); return; }
                JSObject r = new JSObject();
                r.put("text", res[0]);
                r.put("loadMs", t1 - t0);
                r.put("genMs", System.currentTimeMillis() - t1);
                r.put("model", LocalLlm.nativeDesc());
                call.resolve(r);
            } catch (Throwable e) {
                call.reject("локальная модель: " + e);
            }
        });
    }

    @PluginMethod
    public void cancel(PluginCall call) { LocalLlm.nativeCancel(); call.resolve(); }

    @PluginMethod
    public void unload(PluginCall call) { llmThread.execute(() -> { LocalLlm.unload(); call.resolve(); }); }
}
