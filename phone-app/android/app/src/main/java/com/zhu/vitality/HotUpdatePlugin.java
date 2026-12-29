package com.zhu.vitality;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.json.JSONObject;

/**
 * 元气健康 · 热更新原生插件
 * 把下载到的新版单文件 HTML 写入 App 私有目录，并通过 Capacitor 官方的
 * serverBasePath 机制在下次启动 / 立即重启时直接加载，无需重装 APK。
 * 更新失败时由 watchdog 自动回滚到上一版本或内置版本。
 */
@CapacitorPlugin(name = "HotUpdate")
public class HotUpdatePlugin extends Plugin {
    private static final String PREFS = "vitality_hot";
    private static final String WEBVIEW_PREFS = "CapWebViewSettings";
    private static final String SERVER_PATH_KEY = "serverBasePath";
    private static final int MAX_HTML_BYTES = 5 * 1024 * 1024;
    private static final long WATCHDOG_MS = 20000L;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable watchdogRunnable;

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private String builtinVersion() {
        try {
            PackageInfo info = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0);
            return info.versionName == null ? "0" : info.versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    private File hotRoot() {
        return new File(getContext().getFilesDir(), "hot");
    }

    private boolean isActiveHot() {
        String path = bridge == null ? null : bridge.getServerBasePath();
        return path != null && path.contains("/hot/") && new File(path, "index.html").exists();
    }

    private void persistServerPath(String path) {
        SharedPreferences sp = getContext().getSharedPreferences(WEBVIEW_PREFS, Context.MODE_PRIVATE);
        sp.edit().putString(SERVER_PATH_KEY, path == null ? "" : path).apply();
    }

    @Override
    public void load() {
        super.load();
        SharedPreferences sp = prefs();
        String pending = sp.getString("pending", "");
        if (!pending.isEmpty()) {
            // 此时 loadWebView 还没恢复 serverBasePath，watchdog 到点后再确认是否真的在用热更新目录
            startWatchdog(pending);
        }
    }

    private JSObject statusJson() {
        SharedPreferences sp = prefs();
        boolean active = isActiveHot();
        String builtin = builtinVersion();
        JSObject o = new JSObject();
        try {
            o.put("ok", true);
            o.put("active", active);
            o.put("version", active ? sp.getString("version", builtin) : builtin);
            o.put("builtin", builtin);
            o.put("notes", active ? sp.getString("notes", "") : "");
            o.put("installedAt", active ? sp.getLong("installedAt", 0L) : 0L);
            o.put("dir", active ? bridge.getServerBasePath() : "");
        } catch (Exception ignored) {}
        return o;
    }

    @PluginMethod
    public void status(final PluginCall call) {
        call.resolve(statusJson());
    }

    @PluginMethod
    public void markOk(final PluginCall call) {
        prefs().edit().remove("pending").apply();
        cancelWatchdog();
        JSObject o = new JSObject();
        try {
            o.put("ok", true);
            o.put("version", call.getString("version", ""));
        } catch (Exception ignored) {}
        call.resolve(o);
    }

    @PluginMethod
    public void check(final PluginCall call) {
        final String manifestUrl = call.getString("url", "");
        if (manifestUrl == null || !manifestUrl.startsWith("https://")) {
            JSObject o = new JSObject();
            try { o.put("ok", false); o.put("message", "更新地址无效"); } catch (Exception ignored) {}
            call.resolve(o);
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                JSObject o = new JSObject();
                try {
                    String url = manifestUrl + (manifestUrl.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis();
                    String txt = readText(url, 128 * 1024);
                    JSONObject m = new JSONObject(txt);
                    String version = m.optString("version", "").trim();
                    String htmlUrl = m.optString("url", "").trim();
                    String notes = m.optString("notes", "");
                    String sha = m.optString("sha256", "").trim();
                    int size = m.optInt("size", 0);
                    if (version.isEmpty() || htmlUrl.isEmpty()) {
                        o.put("ok", false); o.put("message", "更新清单格式不正确");
                        call.resolve(o); return;
                    }
                    if (!htmlUrl.startsWith("https://")) {
                        o.put("ok", false); o.put("message", "更新下载地址必须使用 HTTPS");
                        call.resolve(o); return;
                    }
                    String local = isActiveHot() ? prefs().getString("version", builtinVersion()) : builtinVersion();
                    boolean available = compareVersion(version, local) > 0;
                    o.put("ok", true);
                    o.put("version", version);
                    o.put("notes", notes);
                    o.put("url", htmlUrl);
                    o.put("sha256", sha);
                    o.put("size", size);
                    o.put("localVersion", local);
                    o.put("updateAvailable", available);
                    call.resolve(o);
                } catch (Exception e) {
                    try { o.put("ok", false); o.put("message", "检查更新失败：" + safeMsg(e)); } catch (Exception ignored) {}
                    call.resolve(o);
                }
            }
        }).start();
    }

    @PluginMethod
    public void install(final PluginCall call) {
        final String htmlUrl = call.getString("url", "");
        final String version = call.getString("version", "").trim();
        final String notes = call.getString("notes", "");
        final String expectedSha = call.getString("sha256", "").trim().toLowerCase();
        if (htmlUrl == null || !htmlUrl.startsWith("https://") || version.isEmpty()) {
            JSObject o = new JSObject();
            try { o.put("ok", false); o.put("message", "更新参数无效"); } catch (Exception ignored) {}
            call.resolve(o);
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                JSObject o = new JSObject();
                try {
                    String url = htmlUrl + (htmlUrl.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis();
                    byte[] bytes = readBytes(url, MAX_HTML_BYTES);
                    if (bytes.length < 20000) {
                        o.put("ok", false); o.put("message", "更新包内容不完整（" + bytes.length + " 字节）");
                        call.resolve(o); return;
                    }
                    if (!expectedSha.isEmpty()) {
                        String actual = sha256Hex(bytes);
                        if (!actual.equalsIgnoreCase(expectedSha)) {
                            o.put("ok", false); o.put("message", "更新包校验失败（SHA-256 不一致）");
                            call.resolve(o); return;
                        }
                    }
                    String html = new String(bytes, StandardCharsets.UTF_8);
                    if (!html.contains("id=\"app\"") || !html.contains("</html>")) {
                        o.put("ok", false); o.put("message", "更新包不是有效的元气健康页面");
                        call.resolve(o); return;
                    }
                    String safeVer = version.replaceAll("[^0-9A-Za-z._-]", "_");
                    File root = hotRoot();
                    if (!root.exists() && !root.mkdirs()) {
                        o.put("ok", false); o.put("message", "无法创建更新目录");
                        call.resolve(o); return;
                    }
                    File next = new File(root, "v" + safeVer);
                    if (!next.exists() && !next.mkdirs()) {
                        o.put("ok", false); o.put("message", "无法创建更新目录");
                        call.resolve(o); return;
                    }
                    File tmp = new File(next, "index.html.tmp");
                    File dst = new File(next, "index.html");
                    FileOutputStream fos = new FileOutputStream(tmp);
                    try { fos.write(bytes); fos.flush(); } finally { fos.close(); }
                    if (dst.exists() && !dst.delete()) { /* overwrite below */ }
                    if (!tmp.renameTo(dst)) {
                        // 某些文件系统 rename 到已存在文件会失败，改用流覆盖
                        FileOutputStream out = new FileOutputStream(dst);
                        try { out.write(bytes); out.flush(); } finally { out.close(); }
                        tmp.delete();
                    }
                    if (!dst.exists() || dst.length() < 20000) {
                        o.put("ok", false); o.put("message", "更新文件写入失败");
                        call.resolve(o); return;
                    }
                    final File target = next;
                    final String prevPath = bridge.getServerBasePath();
                    final boolean prevHot = prevPath != null && prevPath.contains("/hot/");
                    final String prevVersion = prefs().getString("version", builtinVersion());
                    SharedPreferences.Editor ed = prefs().edit();
                    ed.putString("prev_path", prevHot ? prevPath : "");
                    ed.putString("prev_version", prevHot ? prevVersion : builtinVersion());
                    ed.putString("version", version);
                    ed.putString("notes", notes == null ? "" : notes);
                    ed.putLong("installedAt", System.currentTimeMillis());
                    ed.putString("pending", version);
                    ed.apply();
                    o.put("ok", true);
                    o.put("version", version);
                    // 先让 JS 收到成功结果并显示“正在重启”，再切换 serverBasePath 触发重载
                    call.resolve(o);
                    mainHandler.postDelayed(new Runnable() {
                        public void run() {
                            try {
                                persistServerPath(target.getAbsolutePath());
                                bridge.setServerBasePath(target.getAbsolutePath());
                                startWatchdog(version);
                                cleanupOldHotDirs(target, prevHot ? prevPath : null);
                            } catch (Throwable t) {
                                rollbackToPrevious();
                            }
                        }
                    }, 420);
                } catch (Exception e) {
                    try { o.put("ok", false); o.put("message", "下载更新失败：" + safeMsg(e)); } catch (Exception ignored) {}
                    call.resolve(o);
                }
            }
        }).start();
    }

    @PluginMethod
    public void reset(final PluginCall call) {
        JSObject o = new JSObject();
        try { o.put("ok", true); } catch (Exception ignored) {}
        call.resolve(o);
        mainHandler.postDelayed(new Runnable() {
            public void run() {
                cancelWatchdog();
                prefs().edit().remove("pending").remove("prev_path").remove("prev_version").remove("version").remove("notes").putLong("installedAt", 0L).apply();
                persistServerPath("");
                try {
                    if (isActiveHot()) bridge.setServerAssetPath("public");
                    else bridge.reload();
                } catch (Throwable t) {
                    persistServerPath("");
                    bridge.reload();
                }
                deleteRecursive(hotRoot());
            }
        }, 360);
    }

    private void startWatchdog(final String version) {
        cancelWatchdog();
        watchdogRunnable = new Runnable() {
            public void run() {
                SharedPreferences sp = prefs();
                String pending = sp.getString("pending", "");
                if (!pending.isEmpty() && pending.equals(version) && isActiveHot()) {
                    try { Toast.makeText(getContext(), "更新加载失败，已自动恢复上一版本", Toast.LENGTH_LONG).show(); } catch (Throwable ignored) {}
                    rollbackToPrevious();
                }
            }
        };
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_MS);
    }

    private void cancelWatchdog() {
        if (watchdogRunnable != null) {
            mainHandler.removeCallbacks(watchdogRunnable);
            watchdogRunnable = null;
        }
    }

    private void rollbackToPrevious() {
        cancelWatchdog();
        SharedPreferences sp = prefs();
        String prevPath = sp.getString("prev_path", "");
        String prevVersion = sp.getString("prev_version", builtinVersion());
        sp.edit().remove("pending").remove("prev_path").remove("prev_version").apply();
        try {
            if (prevPath != null && !prevPath.isEmpty() && prevPath.contains("/hot/") && new File(prevPath, "index.html").exists()) {
                sp.edit().putString("version", prevVersion).apply();
                persistServerPath(prevPath);
                bridge.setServerBasePath(prevPath);
            } else {
                sp.edit().remove("version").remove("notes").putLong("installedAt", 0L).apply();
                persistServerPath("");
                bridge.setServerAssetPath("public");
            }
        } catch (Throwable t) {
            persistServerPath("");
            try { bridge.setServerAssetPath("public"); } catch (Throwable ignored) {}
        }
    }

    private void cleanupOldHotDirs(File current, String prevPath) {
        try {
            File root = hotRoot();
            File[] list = root.listFiles();
            if (list == null) return;
            String cur = current.getAbsolutePath();
            for (File f : list) {
                if (!f.isDirectory()) continue;
                String ap = f.getAbsolutePath();
                if (ap.equals(cur)) continue;
                if (prevPath != null && ap.equals(prevPath)) continue;
                deleteRecursive(f);
            }
        } catch (Throwable ignored) {}
    }

    private static void deleteRecursive(File f) {
        try {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                File[] cs = f.listFiles();
                if (cs != null) for (File c : cs) deleteRecursive(c);
            }
            f.delete();
        } catch (Throwable ignored) {}
    }

    private static String readText(String url, int maxBytes) throws Exception {
        return new String(readBytes(url, maxBytes), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(String url, int maxBytes) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(25000);
            c.setUseCaches(false);
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("Pragma", "no-cache");
            c.setRequestProperty("User-Agent", "VitalityHotUpdate/1.5");
            int status = c.getResponseCode();
            if (status < 200 || status >= 300) throw new Exception("HTTP " + status);
            InputStream is = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            try {
                while ((n = is.read(buf)) != -1) {
                    total += n;
                    if (total > maxBytes) throw new Exception("内容超过大小限制");
                    bos.write(buf, 0, n);
                }
            } finally { is.close(); }
            return bos.toByteArray();
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static int compareVersion(String a, String b) {
        try {
            String[] pa = a.replaceAll("[^0-9.]", "").split("\\.");
            String[] pb = b.replaceAll("[^0-9.]", "").split("\\.");
            int n = Math.max(pa.length, pb.length);
            for (int i = 0; i < n; i++) {
                int va = i < pa.length && !pa[i].isEmpty() ? Integer.parseInt(pa[i]) : 0;
                int vb = i < pb.length && !pb[i].isEmpty() ? Integer.parseInt(pb[i]) : 0;
                if (va != vb) return va > vb ? 1 : -1;
            }
            return 0;
        } catch (Exception e) {
            return a.compareTo(b);
        }
    }

    private static String safeMsg(Exception e) {
        String m = e.getMessage();
        if (m == null || m.trim().isEmpty()) return e.getClass().getSimpleName();
        m = m.trim();
        return m.length() > 120 ? m.substring(0, 120) : m;
    }
}
