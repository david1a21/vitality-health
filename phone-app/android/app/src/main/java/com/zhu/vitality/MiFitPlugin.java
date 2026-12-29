package com.zhu.vitality;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;

/**
 * 元气健康 · 小米运动健康云读取（非官方私有接口，协议参考开源项目 mifit 0.4.1，MIT）。
 * 仅读取用户本人账号、仅本机使用：账号凭据只存在应用私有 SharedPreferences，不写日志、不上传到任何第三方。
 */
@CapacitorPlugin(name = "MiFit")
public class MiFitPlugin extends Plugin {
    private static final String PREFS = "vitality_mifit";
    private static final String ACCOUNT = "https://account.xiaomi.com";
    private static final String SID = "miothealth";
    private static final String BASE_HOST = "https://hlth.io.mi.com/";
    private static final String[] REGIONS = {"cn", "sg", "de", "us", "ru", "i2"};
    private static final SecureRandom RND = new SecureRandom();

    /* ------------------------------ 加密原语（与 mifit 一致） ------------------------------ */
    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static String b64e(byte[] in) {
        StringBuilder sb = new StringBuilder((in.length + 2) / 3 * 4);
        for (int i = 0; i < in.length; i += 3) {
            int b0 = in[i] & 0xff, b1 = i + 1 < in.length ? in[i + 1] & 0xff : -1, b2 = i + 2 < in.length ? in[i + 2] & 0xff : -1;
            sb.append(B64[b0 >> 2]).append(B64[((b0 & 3) << 4) | (b1 < 0 ? 0 : b1 >> 4)])
              .append(b1 < 0 ? '=' : B64[((b1 & 15) << 2) | (b2 < 0 ? 0 : b2 >> 6)])
              .append(b2 < 0 ? '=' : B64[b2 & 63]);
        }
        return sb.toString();
    }
    private static byte[] b64d(String s) {
        int[] map = new int[128]; java.util.Arrays.fill(map, -1);
        for (int i = 0; i < B64.length; i++) map[B64[i]] = i;
        ByteArrayOutputStream out = new ByteArrayOutputStream(); int acc = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=' || c == '\r' || c == '\n' || c == ' ' || c == '\t') continue;
            if (c >= 128 || map[c] < 0) throw new IllegalArgumentException("bad base64");
            acc = (acc << 6) | map[c]; bits += 6;
            if (bits >= 8) { bits -= 8; out.write((acc >> bits) & 0xff); }
        }
        return out.toByteArray();
    }
    private static String sha(String alg, byte[] data) throws Exception {
        return b64e(java.security.MessageDigest.getInstance(alg).digest(data));
    }
    private static String signedNonce(String ssecurity, String nonce) throws Exception {
        byte[] a = b64d(ssecurity), b = b64d(nonce); byte[] all = new byte[a.length + b.length];
        System.arraycopy(a, 0, all, 0, a.length); System.arraycopy(b, 0, all, a.length, b.length);
        return sha("SHA-256", all);
    }
    private static String uriPath(String path) {
        int scheme = path.indexOf("://");
        if (scheme >= 0) { int slash = path.indexOf('/', scheme + 3); path = slash >= 0 ? path.substring(slash) : "/"; }
        int q = path.indexOf('?'); return q >= 0 ? path.substring(0, q) : path;
    }
    private static String buildSignature(String method, String path, Map<String, String> params, String sn) throws Exception {
        List<String> keys = new ArrayList<String>(params.keySet()); Collections.sort(keys);
        StringBuilder sb = new StringBuilder(method.toUpperCase()).append('&').append(uriPath(path));
        for (String k : keys) sb.append('&').append(k).append('=').append(params.get(k));
        sb.append('&').append(sn);
        return sha("SHA-1", sb.toString().getBytes(StandardCharsets.UTF_8));
    }
    private static final class Rc4 {
        private final int[] s = new int[256]; private int i, j;
        Rc4(byte[] key) {
            for (int k = 0; k < 256; k++) s[k] = k;
            int jj = 0;
            for (int k = 0; k < 256; k++) { jj = (jj + s[k] + (key[k % key.length] & 0xff)) & 0xff; int t = s[k]; s[k] = s[jj]; s[jj] = t; }
            byte[] drop = new byte[1024]; apply(drop);
        }
        byte[] apply(byte[] data) {
            byte[] out = new byte[data.length];
            for (int k = 0; k < data.length; k++) {
                i = (i + 1) & 0xff; j = (j + s[i]) & 0xff; int t = s[i]; s[i] = s[j]; s[j] = t;
                out[k] = (byte) (data[k] ^ s[(s[i] + s[j]) & 0xff]);
            }
            return out;
        }
    }
    private static Map<String, String> encryptQueryParams(String method, String path, Map<String, String> params, String nonce, String ssecurity) throws Exception {
        String sn = signedNonce(ssecurity, nonce);
        Map<String, String> plain = new LinkedHashMap<String, String>();
        if (params != null) for (Map.Entry<String, String> e : params.entrySet())
            if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) plain.put(e.getKey(), e.getValue());
        plain.put("rc4_hash__", buildSignature(method, path, plain, sn));
        List<String> keys = new ArrayList<String>(plain.keySet()); Collections.sort(keys);
        Rc4 rc4 = new Rc4(b64d(sn));
        Map<String, String> enc = new LinkedHashMap<String, String>();
        for (String k : keys) enc.put(k, b64e(rc4.apply(plain.get(k).getBytes(StandardCharsets.UTF_8))));
        enc.put("signature", buildSignature(method, path, enc, sn));
        enc.put("_nonce", nonce);
        return enc;
    }
    private static String decryptResponse(String body, String nonce, String ssecurity) throws Exception {
        byte[] raw = new Rc4(b64d(signedNonce(ssecurity, nonce))).apply(b64d(body.trim()));
        return new String(raw, StandardCharsets.UTF_8);
    }
    private static String generateNonce() {
        byte[] raw = new byte[12];
        byte[] rnd = new byte[8]; RND.nextBytes(rnd); System.arraycopy(rnd, 0, raw, 0, 8);
        int minutes = (int) (System.currentTimeMillis() / 60000L);
        raw[8] = (byte) (minutes >>> 24); raw[9] = (byte) (minutes >>> 16); raw[10] = (byte) (minutes >>> 8); raw[11] = (byte) minutes;
        return b64e(raw);
    }

    /* ------------------------------ HTTP 与通用工具 ------------------------------ */
    private static final class Resp {
        int status; String body = "";
        final Map<String, String> cookies = new LinkedHashMap<String, String>();
        final Map<String, String> headers = new HashMap<String, String>();
        String header(String name) { String v = headers.get(name.toLowerCase(Locale.US)); return v == null ? "" : v; }
    }
    private static final class ApiException extends Exception {
        boolean auth, needConfirm; String notifyUrl = "";
        ApiException(String msg, boolean auth) { super(msg); this.auth = auth; }
        ApiException(String msg) { super(msg); }
    }
    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        try { in.close(); } catch (Exception ignored) {}
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }
    private static void parseSetCookie(String raw, Map<String, String> into) {
        if (raw == null) return;
        String[] parts = raw.split(",(?=\\s*[A-Za-z0-9_-]+=)");
        for (String part : parts) {
            int semi = part.indexOf(';'); String first = (semi >= 0 ? part.substring(0, semi) : part).trim();
            int eq = first.indexOf('='); if (eq <= 0) continue;
            String name = first.substring(0, eq).trim(), value = first.substring(eq + 1).trim();
            if (name.matches("[A-Za-z0-9_\\-]+") && !value.isEmpty()) into.put(name, value);
        }
    }
    private Resp httpGet(String url, Map<String, String> headers, Map<String, String> cookies, int connectMs, int readMs) throws Exception {
        URL u = new URL(url); HttpURLConnection c = (HttpURLConnection) u.openConnection();
        try {
            c.setRequestMethod("GET"); c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(connectMs); c.setReadTimeout(readMs); c.setUseCaches(false);
            c.setRequestProperty("User-Agent", "MiFit/1.0 (Android; vitality-health)");
            c.setRequestProperty("Accept", "*/*");
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            if (cookies != null && !cookies.isEmpty()) {
                StringBuilder ck = new StringBuilder();
                for (Map.Entry<String, String> e : cookies.entrySet()) { if (ck.length() > 0) ck.append("; "); ck.append(e.getKey()).append('=').append(e.getValue()); }
                c.setRequestProperty("Cookie", ck.toString());
            }
            Resp r = new Resp(); r.status = c.getResponseCode();
            InputStream is = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = readAll(is);
            Map<String, List<String>> hf = c.getHeaderFields();
            if (hf != null) for (Map.Entry<String, List<String>> e : hf.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String key = e.getKey().toLowerCase(Locale.US);
                if (!r.headers.containsKey(key)) r.headers.put(key, e.getValue().isEmpty() ? "" : e.getValue().get(0));
                if (key.equals("set-cookie")) for (String v : e.getValue()) parseSetCookie(v, r.cookies);
            }
            return r;
        } finally { c.disconnect(); }
    }
    private static JSONObject parseObj(String body) throws Exception {
        String b = body == null ? "" : body.trim();
        if (b.startsWith("\ufeff")) b = b.substring(1);
        if (b.startsWith("&&&START&&&")) b = b.substring("&&&START&&&".length());
        return new JSONObject(b);
    }
    private static String text(JSONObject o, String k) {
        if (o == null) return "";
        Object v = o.opt(k); if (v == null || v == JSONObject.NULL) return "";
        if (v instanceof String) return ((String) v).trim();
        if (v instanceof Number) return String.valueOf(v);
        return "";
    }
    private static int intOf(Object v) {
        if (v == null || v == JSONObject.NULL) return -999;
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return -999; }
    }
    private static String urlEnc(String s) { try { return java.net.URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; } }
    private static String withQuery(String url, Map<String, String> params) {
        StringBuilder sb = new StringBuilder(url); boolean first = url.indexOf('?') < 0;
        for (Map.Entry<String, String> e : params.entrySet()) { sb.append(first ? '?' : '&'); first = false; sb.append(urlEnc(e.getKey())).append('=').append(urlEnc(e.getValue())); }
        return sb.toString();
    }
    private static String newDeviceId() { byte[] b = new byte[8]; RND.nextBytes(b); StringBuilder sb = new StringBuilder(); for (byte x : b) sb.append(String.format(Locale.US, "%02X", x & 0xff)); return sb.toString(); }

    /* ------------------------------ 账号登录 / 续期 ------------------------------ */
    private JSONObject parseLoginContent(Resp r, JSONObject known) throws Exception {
        if (r.status < 200 || r.status >= 300) throw new ApiException("小米账号请求失败（HTTP " + r.status + "）");
        JSONObject p = parseObj(r.body);
        int code = intOf(p.opt("code"));
        if (code != 0) throw new ApiException("小米账号返回错误（code " + code + "）");
        int securityStatus = intOf(p.opt("securityStatus")); if (securityStatus != -999 && securityStatus != 0) {
            String nu = text(p, "notificationUrl"); if (nu.startsWith("/")) nu = ACCOUNT + nu;
            ApiException ex = new ApiException("小米账号要求先完成安全确认"); ex.needConfirm = true; ex.notifyUrl = nu; throw ex;
        }
        String userId = text(p, "userId"); if (userId.isEmpty()) userId = r.cookies.get("userId"); if (userId.isEmpty() && known != null) userId = known.optString("userId", "");
        String passToken = text(p, "passToken"); if (passToken.isEmpty()) passToken = r.cookies.get("passToken"); if (passToken.isEmpty() && known != null) passToken = known.optString("passToken", "");
        String cUserId = text(p, "cUserId"); if (cUserId.isEmpty()) cUserId = r.cookies.get("cUserId"); if (cUserId.isEmpty() && known != null) cUserId = known.optString("cUserId", "");
        String ssecurity = text(p, "ssecurity"), nonce = text(p, "nonce"), location = text(p, "location");
        // org.json 会把超长整数解析成 double；nonce 必须保留原始十进制文本，否则 STS 签名不对
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"nonce\"\\s*:\\s*\"?(\\d+)\"?").matcher(r.body);
            if (m.find()) nonce = m.group(1);
        } catch (Exception ignored) {}
        if (ssecurity.isEmpty() || nonce.isEmpty()) {
            String ep = r.header("extension-pragma");
            if (!ep.isEmpty()) try {
                JSONObject pr = new JSONObject(ep);
                if (ssecurity.isEmpty()) ssecurity = text(pr, "ssecurity");
                if (nonce.isEmpty()) nonce = text(pr, "nonce");
            } catch (Exception ignored) {}
        }
        List<String> missing = new ArrayList<String>();
        if (userId.isEmpty()) missing.add("userId"); if (passToken.isEmpty()) missing.add("passToken");
        if (cUserId.isEmpty()) missing.add("cUserId"); if (ssecurity.isEmpty()) missing.add("ssecurity");
        if (nonce.isEmpty()) missing.add("nonce"); if (location.isEmpty()) missing.add("location");
        if (!missing.isEmpty()) throw new ApiException("登录结果缺少字段：" + missing);
        JSONObject out = new JSONObject();
        out.put("userId", userId); out.put("passToken", passToken); out.put("cUserId", cUserId);
        out.put("ssecurity", ssecurity); out.put("nonce", nonce); out.put("location", location);
        return out;
    }
    private JSONObject exchangeSts(JSONObject login, String deviceId) throws Exception {
        String nonce = login.optString("nonce"), ssecurity = login.optString("ssecurity"), location = login.optString("location");
        if (!location.startsWith("https://")) throw new ApiException("登录返回的 STS 地址不是 https，已拒绝");
        String clientSign = sha("SHA-1", ("nonce=" + nonce + "&" + ssecurity).getBytes(StandardCharsets.UTF_8));
        String url = location + (location.indexOf('?') >= 0 ? "&" : "?") + "clientSign=" + urlEnc(clientSign) + "&_userIdNeedEncrypt=true";
        Resp r = httpGet(url, null, null, 15000, 30000);
        if (r.status != 200 && r.status != 302) throw new ApiException("换取服务令牌失败（HTTP " + r.status + "）");
        String token = r.cookies.get(SID + "_serviceToken"); if (token == null || token.isEmpty()) token = r.cookies.get("serviceToken");
        if (token == null || token.isEmpty()) throw new ApiException("小米没有返回服务令牌，请重试");
        JSONObject s = new JSONObject();
        s.put("userId", login.optString("userId")); s.put("cUserId", login.optString("cUserId"));
        s.put("serviceToken", token); s.put("ssecurity", ssecurity); s.put("passToken", login.optString("passToken"));
        s.put("deviceId", deviceId == null ? "" : deviceId); s.put("region", "cn");
        String locale = r.cookies.get("locale"); if (locale == null) locale = r.cookies.get("uLocale");
        s.put("locale", locale == null ? "" : locale);
        return s;
    }
    private SharedPreferences prefs() { return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private JSONObject loadSession() {
        SharedPreferences sp = prefs(); String token = sp.getString("serviceToken", "");
        if (token == null || token.isEmpty()) return null;
        try {
            JSONObject s = new JSONObject();
            s.put("userId", sp.getString("userId", "")); s.put("cUserId", sp.getString("cUserId", ""));
            s.put("serviceToken", token); s.put("ssecurity", sp.getString("ssecurity", ""));
            s.put("passToken", sp.getString("passToken", "")); s.put("deviceId", sp.getString("deviceId", ""));
            s.put("region", sp.getString("region", "cn")); s.put("locale", sp.getString("locale", ""));
            return s;
        } catch (Exception e) { return null; }
    }
    private void saveSession(JSONObject s) {
        prefs().edit()
            .putString("userId", s.optString("userId")).putString("cUserId", s.optString("cUserId"))
            .putString("serviceToken", s.optString("serviceToken")).putString("ssecurity", s.optString("ssecurity"))
            .putString("passToken", s.optString("passToken")).putString("deviceId", s.optString("deviceId"))
            .putString("region", s.optString("region", "cn")).putString("locale", s.optString("locale"))
            .apply();
    }
    private JSONObject renewSession(JSONObject old) throws Exception {
        String passToken = old.optString("passToken"), userId = old.optString("userId"), deviceId = old.optString("deviceId");
        if (passToken.isEmpty() || userId.isEmpty()) throw new ApiException("登录已过期，请重新授权", true);
        Map<String, String> cookies = new LinkedHashMap<String, String>();
        cookies.put("userId", userId); cookies.put("passToken", passToken); if (!deviceId.isEmpty()) cookies.put("deviceId", deviceId);
        Resp r = httpGet(ACCOUNT + "/pass/serviceLogin?sid=" + SID + "&_json=true", null, cookies, 15000, 30000);
        if (r.status < 200 || r.status >= 300) throw new ApiException("登录续期失败（HTTP " + r.status + "）", true);
        JSONObject known = new JSONObject(); known.put("userId", userId); known.put("passToken", passToken); known.put("cUserId", old.optString("cUserId"));
        JSONObject login = parseLoginContent(r, known);
        JSONObject fresh = exchangeSts(login, deviceId);
        fresh.put("region", old.optString("region", "cn"));
        fresh.put("locale", old.optString("locale", "").isEmpty() ? fresh.optString("locale", "") : old.optString("locale", ""));
        saveSession(fresh);
        return fresh;
    }

    /* ------------------------------ 健康接口 ------------------------------ */
    private JSONObject apiGetOnce(JSONObject sess, String endpoint, JSONObject data, String signPathOverride, String basePath) throws Exception {
        String region = sess.optString("region", "cn"); if (region.isEmpty()) region = "cn";
        String base = BASE_HOST + basePath + endpoint;
        if (!region.equals("cn")) base = base.replaceFirst("://", "://" + region + ".");
        String signPath = signPathOverride != null ? signPathOverride : "/" + basePath + endpoint;
        String ssecurity = sess.optString("ssecurity"), nonce = generateNonce();
        Map<String, String> plain = new LinkedHashMap<String, String>();
        if (data != null) plain.put("data", data.toString());
        Map<String, String> enc = encryptQueryParams("GET", signPath, plain, nonce, ssecurity);
        String url = withQuery(base, enc);
        Map<String, String> headers = new HashMap<String, String>(); headers.put("region_tag", region);
        Map<String, String> cookies = new LinkedHashMap<String, String>();
        cookies.put("serviceToken", sess.optString("serviceToken")); cookies.put("cUserId", sess.optString("cUserId"));
        if (!sess.optString("userId").isEmpty()) cookies.put("userId", sess.optString("userId"));
        if (!sess.optString("locale").isEmpty()) cookies.put("locale", sess.optString("locale"));
        Resp r = httpGet(url, headers, cookies, 15000, 35000);
        if (r.status == 401) throw new ApiException("需要续期", true);
        if (r.status < 200 || r.status >= 300) throw new ApiException("小米健康接口返回 HTTP " + r.status);
        JSONObject payload = parseObj(decryptResponse(r.body, nonce, ssecurity));
        int code = intOf(payload.opt("code"));
        if (code != 0) throw new ApiException("小米健康接口返回错误（code " + code + "）" + (text(payload, "message").isEmpty() ? "" : "：" + text(payload, "message")));
        return payload;
    }
    private JSONObject apiGet(JSONObject sess, String endpoint, JSONObject data, String signPathOverride, String basePath) throws Exception {
        try { return apiGetOnce(sess, endpoint, data, signPathOverride, basePath); }
        catch (ApiException ex) {
            if (!ex.auth) throw ex;
            JSONObject fresh = renewSession(sess);
            JSONObject copy = new JSONObject(fresh.toString());
            // 原地更新，调用方的 session 变量随之生效
            java.util.Iterator<String> it = copy.keys(); while (it.hasNext()) { String k = it.next(); sess.put(k, copy.opt(k)); }
            return apiGetOnce(sess, endpoint, data, signPathOverride, basePath);
        }
    }
    private List<JSONObject> getPaged(JSONObject sess, String endpoint, JSONObject data) throws Exception {
        return getPaged(sess, endpoint, data, "data_list");
    }
    private List<JSONObject> getPaged(JSONObject sess, String endpoint, JSONObject data, String listKey) throws Exception {
        List<JSONObject> items = new ArrayList<JSONObject>();
        JSONObject req = new JSONObject(data.toString());
        for (int page = 0; page < 30; page++) {
            Thread.sleep(650);
            JSONObject payload = apiGet(sess, endpoint, req, null, "app/v1/");
            JSONObject result = payload.optJSONObject("result"); if (result == null) result = payload;
            JSONArray list = result.optJSONArray(listKey);
            if (list != null) for (int i = 0; i < list.length(); i++) { JSONObject it = list.optJSONObject(i); if (it != null) items.add(it); }
            if (!result.optBoolean("has_more", false)) break;
            String next = text(result, "next_key"); if (next.isEmpty() || next.equals(req.optString("next_key"))) break;
            req.put("next_key", next);
        }
        return items;
    }
    private String detectRegion(JSONObject sess) {
        for (String cand : REGIONS) {
            try {
                JSONObject probe = new JSONObject(sess.toString()); probe.put("region", cand);
                JSONObject p = apiGetOnce(probe, "region/user_region", null, "/region/user_region", "healthapp/");
                JSONObject r = p.optJSONObject("result");
                if (r != null && cand.equals(r.optString("region"))) return cand;
            } catch (Exception ignored) {}
        }
        return "cn";
    }

    /* ------------------------------ 日期工具 ------------------------------ */
    private static String dayKey(Calendar c) { return String.format(Locale.US, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH)); }
    private static long utcMidnight(int y, int m, int d) { Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US); c.clear(); c.set(y, m - 1, d, 0, 0, 0); return c.getTimeInMillis() / 1000L; }
    private static long utcKeyOfLocal(String day) {
        try { String[] p = day.split("-"); return utcMidnight(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])); } catch (Exception e) { return 0; }
    }
    private static String utcDateOfKey(long sec) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US); f.setTimeZone(TimeZone.getTimeZone("UTC")); return f.format(new Date(sec * 1000L));
    }

    /* ------------------------------ 插件方法 ------------------------------ */

    /* ------------------------------ AI 健康教练（自带 API Key） ------------------------------ */
    private SharedPreferences aiPrefs() { return getContext().getSharedPreferences("vitality_ai", Context.MODE_PRIVATE); }
    private JSObject aiCfgJson() {
        SharedPreferences sp = aiPrefs();
        JSObject o = new JSObject();
        try {
            o.put("ok", true);
            o.put("hasKey", !sp.getString("apiKey", "").trim().isEmpty());
            o.put("baseUrl", sp.getString("baseUrl", "https://api.deepseek.com/chat/completions"));
            o.put("model", sp.getString("model", "deepseek-chat"));
        } catch (Exception ignored) {}
        return o;
    }
    private static class AiHttp { int status; String body = ""; }
    private AiHttp httpPostJson(String url, String apiKey, String body) throws Exception {
        URL u = new URL(url); HttpURLConnection c = (HttpURLConnection) u.openConnection();
        try {
            c.setRequestMethod("POST"); c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000); c.setReadTimeout(120000); c.setUseCaches(false);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Authorization", "Bearer " + apiKey);
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(payload.length);
            OutputStream os = c.getOutputStream(); os.write(payload); os.flush(); os.close();
            AiHttp r = new AiHttp(); r.status = c.getResponseCode();
            InputStream is = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = readAll(is);
            return r;
        } finally { c.disconnect(); }
    }
    private static String aiErrorText(AiHttp r, String raw) {
        try {
            JSONObject o = new JSONObject(raw);
            JSONObject err = o.optJSONObject("error");
            String m = err != null ? err.optString("message", "") : o.optString("message", o.optString("msg", ""));
            if (!m.isEmpty()) return m;
        } catch (Exception ignored) {}
        String t = raw == null ? "" : raw.trim();
        if (t.length() > 180) t = t.substring(0, 180) + "…";
        return t;
    }
    @PluginMethod public void aiConfig(final PluginCall call) { call.resolve(aiCfgJson()); }
    /* 供端侧同步加密前读取已保存的 Key；只经加密后的密文进入坚果云同步文件。 */
    @PluginMethod public void aiExport(final PluginCall call) {
        JSObject o = aiCfgJson();
        try { o.put("apiKey", aiPrefs().getString("apiKey", "")); } catch (Exception ignored) {}
        call.resolve(o);
    }
    @PluginMethod public void aiSave(final PluginCall call) {
        JSObject o = new JSObject();
        try {
            String base = call.getString("baseUrl", "").trim();
            String model = call.getString("model", "").trim();
            String key = call.getString("apiKey", "");
            if (key == null) key = ""; key = key.trim();
            if (base.isEmpty() || !base.startsWith("https://")) { o.put("ok", false); o.put("message", "接口地址必须以 https:// 开头"); call.resolve(o); return; }
            if (model.isEmpty()) { o.put("ok", false); o.put("message", "请填写模型名称"); call.resolve(o); return; }
            SharedPreferences sp = aiPrefs();
            if (key.isEmpty() && sp.getString("apiKey", "").trim().isEmpty()) { o.put("ok", false); o.put("message", "请填写 API Key"); call.resolve(o); return; }
            SharedPreferences.Editor ed = sp.edit().putString("baseUrl", base).putString("model", model);
            if (!key.isEmpty()) ed.putString("apiKey", key);
            ed.apply();
            call.resolve(aiCfgJson());
        } catch (Exception e) { o.put("ok", false); o.put("message", "保存失败"); call.resolve(o); }
    }
    @PluginMethod public void aiClear(final PluginCall call) {
        aiPrefs().edit().remove("apiKey").apply();
        call.resolve(aiCfgJson());
    }
    @PluginMethod public void aiComplete(final PluginCall call) {
        final String system = call.getString("system", ""), prompt = call.getString("prompt", "");
        final int maxTokens = Math.max(64, Math.min(4096, call.getInt("maxTokens", 1800)));
        new Thread(new Runnable() { public void run() {
            JSObject o = new JSObject();
            try {
                SharedPreferences sp = aiPrefs();
                String key = sp.getString("apiKey", "").trim(), base = sp.getString("baseUrl", "").trim(), model = sp.getString("model", "").trim();
                if (key.isEmpty()) { o.put("ok", false); o.put("code", "NO_KEY"); o.put("message", "还没有配置 API Key，请先到 AI 健康教练里配置"); call.resolve(o); return; }
                if (base.isEmpty() || !base.startsWith("https://") || model.isEmpty()) { o.put("ok", false); o.put("code", "CFG"); o.put("message", "API 配置不完整，请重新填写"); call.resolve(o); return; }
                if (prompt == null || prompt.trim().isEmpty()) { o.put("ok", false); o.put("message", "分析内容为空"); call.resolve(o); return; }
                JSONArray msgs = new JSONArray();
                if (system != null && !system.trim().isEmpty()) { JSONObject sm = new JSONObject(); sm.put("role", "system"); sm.put("content", system); msgs.put(sm); }
                JSONObject um = new JSONObject(); um.put("role", "user"); um.put("content", prompt); msgs.put(um);
                JSONObject body = new JSONObject();
                body.put("model", model); body.put("messages", msgs); body.put("temperature", 0.45); body.put("max_tokens", maxTokens); body.put("stream", false);
                AiHttp r = httpPostJson(base, key, body.toString());
                if (r.status < 200 || r.status >= 300) {
                    String msg = aiErrorText(r, r.body);
                    if (r.status == 401 || r.status == 403) { o.put("ok", false); o.put("code", "AUTH"); o.put("message", "API Key 无效或没有权限（HTTP " + r.status + "）" + (msg.isEmpty() ? "" : "：" + msg)); }
                    else if (r.status == 404) { o.put("ok", false); o.put("code", "URL"); o.put("message", "接口地址或模型名不正确（HTTP 404）"); }
                    else if (r.status == 429) { o.put("ok", false); o.put("code", "LIMIT"); o.put("message", "请求太频繁或额度用完了（HTTP 429）" + (msg.isEmpty() ? "" : "：" + msg)); }
                    else { o.put("ok", false); o.put("code", "HTTP"); o.put("message", "AI 服务返回 HTTP " + r.status + (msg.isEmpty() ? "" : "：" + msg)); }
                    call.resolve(o); return;
                }
                JSONObject p = new JSONObject(r.body);
                JSONArray choices = p.optJSONArray("choices");
                String content = "";
                if (choices != null && choices.length() > 0) {
                    JSONObject c0 = choices.optJSONObject(0);
                    JSONObject msg = c0 == null ? null : c0.optJSONObject("message");
                    if (msg != null) {
                        Object rawContent = msg.opt("content");
                        if (rawContent instanceof String) content = (String) rawContent;
                        else if (rawContent instanceof JSONArray) {
                            JSONArray parts = (JSONArray) rawContent; StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < parts.length(); i++) { JSONObject pt = parts.optJSONObject(i); if (pt != null) sb.append(pt.optString("text", "")); }
                            content = sb.toString();
                        }
                    }
                }
                if (content == null || content.trim().isEmpty()) {
                    String fr = p.optString("reasoning_content", "");
                    o.put("ok", false); o.put("code", "EMPTY"); o.put("message", fr.isEmpty() ? "AI 没有返回内容，请换个模型或重试" : "模型只返回了思考内容，请换用非推理模型（如 deepseek-chat / qwen-plus）");
                    call.resolve(o); return;
                }
                o.put("ok", true); o.put("text", content.trim()); o.put("model", model);
            } catch (java.net.SocketTimeoutException e) {
                o.put("ok", false); o.put("code", "TIMEOUT"); o.put("message", "AI 响应超时，请重试或换一个更快的模型");
            } catch (java.net.UnknownHostException e) {
                o.put("ok", false); o.put("code", "NET"); o.put("message", "网络不可用，请检查网络或接口地址");
            } catch (Exception e) {
                o.put("ok", false); o.put("code", "ERR"); o.put("message", safeMsg(e));
            }
            call.resolve(o);
        }}).start();
    }

    /* ------------------------------ 1.7.0 保存分享长图到系统相册 ------------------------------ */
    @PluginMethod public void saveImage(final PluginCall call) {
        final String b64 = call.getString("base64", "");
        final String name = call.getString("name", "vitality-report.png");
        new Thread(new Runnable() { public void run() {
            JSObject o = new JSObject();
            try {
                if (b64 == null || b64.isEmpty()) { o.put("ok", false); o.put("message", "图片内容为空"); call.resolve(o); return; }
                byte[] png = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                String safe = name == null ? "vitality-report.png" : name.replaceAll("[\\\\/:*?\"<>|]", "_");
                if (!safe.toLowerCase(Locale.US).endsWith(".png")) safe = safe + ".png";
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    android.content.ContentValues cv = new android.content.ContentValues();
                    cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, safe);
                    cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png");
                    cv.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/元气健康");
                    cv.put(android.provider.MediaStore.Images.Media.IS_PENDING, 1);
                    android.net.Uri uri = getContext().getContentResolver().insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) throw new Exception("无法创建相册文件");
                    OutputStream os = getContext().getContentResolver().openOutputStream(uri);
                    if (os == null) throw new Exception("无法写入相册");
                    os.write(png); os.flush(); os.close();
                    cv.clear(); cv.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0);
                    getContext().getContentResolver().update(uri, cv, null, null);
                    o.put("ok", true); o.put("path", "相册 / Pictures/元气健康/" + safe);
                } else {
                    java.io.File dir = new java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "元气健康");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File f = new java.io.File(dir, safe);
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(f); fo.write(png); fo.flush(); fo.close();
                    android.media.MediaScannerConnection.scanFile(getContext(), new String[]{f.getAbsolutePath()}, new String[]{"image/png"}, null);
                    o.put("ok", true); o.put("path", f.getAbsolutePath());
                }
                call.resolve(o);
            } catch (Exception e) { try { o.put("ok", false); o.put("message", safeMsg(e)); } catch (Exception ignored) {} call.resolve(o); }
        }}).start();
    }

    /* ------------------------------ 1.7.0 坚果云 WebDAV（账号与应用密码只随请求发送给坚果云） ------------------------------ */
    @PluginMethod public void webdav(final PluginCall call) {
        final String method = (call.getString("method", "GET") == null ? "GET" : call.getString("method", "GET")).toUpperCase(Locale.US);
        final String url = call.getString("url", "");
        final String user = call.getString("user", "");
        final String pass = call.getString("pass", "");
        final String body = call.getString("body", "");
        new Thread(new Runnable() { public void run() {
            JSObject o = new JSObject();
            HttpURLConnection c = null;
            try {
                if (url == null || !url.startsWith("https://")) { o.put("ok", false); o.put("status", 0); o.put("message", "同步地址必须以 https:// 开头"); call.resolve(o); return; }
                URL u = new URL(url);
                c = (HttpURLConnection) u.openConnection();
                c.setRequestMethod(method); c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(20000); c.setReadTimeout(30000); c.setUseCaches(false);
                String auth = android.util.Base64.encodeToString(((user == null ? "" : user) + ":" + (pass == null ? "" : pass)).getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
                c.setRequestProperty("Authorization", "Basic " + auth);
                c.setRequestProperty("User-Agent", "VitalityHealth/1.7 Android WebDAV");
                c.setRequestProperty("Accept", "*/*");
                if (body != null && !body.isEmpty() && (method.equals("PUT") || method.equals("POST") || method.equals("PROPPATCH"))) {
                    byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    c.setFixedLengthStreamingMode(payload.length);
                    OutputStream os = c.getOutputStream(); os.write(payload); os.flush(); os.close();
                }
                int status = c.getResponseCode();
                InputStream is = status >= 400 ? c.getErrorStream() : c.getInputStream();
                String resp = readAll(is);
                o.put("ok", status >= 200 && status < 300);
                o.put("status", status);
                o.put("body", resp);
            } catch (java.net.SocketTimeoutException e) {
                o.put("ok", false); o.put("status", 0); o.put("message", "连接坚果云超时，请检查网络后重试");
            } catch (java.net.UnknownHostException e) {
                o.put("ok", false); o.put("status", 0); o.put("message", "网络不可用或无法解析坚果云地址");
            } catch (Exception e) {
                o.put("ok", false); o.put("status", 0); o.put("message", safeMsg(e));
            } finally { if (c != null) c.disconnect(); }
            call.resolve(o);
        }}).start();
    }

    @PluginMethod public void status(final PluginCall call) {
        SharedPreferences sp = prefs();
        JSObject o = new JSObject();
        o.put("connected", !sp.getString("serviceToken", "").isEmpty());
        o.put("lastSync", sp.getLong("lastSync", 0)); o.put("region", sp.getString("region", "cn"));
        call.resolve(o);
    }
    @PluginMethod public void logout(final PluginCall call) {
        prefs().edit().clear().apply(); JSObject o = new JSObject(); o.put("ok", true); call.resolve(o);
    }
    @PluginMethod public void openUrl(final PluginCall call) {
        final String url = call.getString("url");
        JSObject o = new JSObject();
        if (url == null || !url.startsWith("https://")) { o.put("ok", false); o.put("error", "授权地址无效"); call.resolve(o); return; }
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url)); it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(it); o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); o.put("error", "没有可用浏览器，请手动复制链接打开"); }
        call.resolve(o);
    }
    @PluginMethod public void openLogin(final PluginCall call) {
        final String url = call.getString("url");
        JSObject o = new JSObject();
        if (url == null || !url.startsWith("https://")) { o.put("ok", false); o.put("error", "授权地址无效"); call.resolve(o); return; }
        try {
            Intent it = new Intent(getActivity(), MiLoginActivity.class);
            it.putExtra("url", url);
            getActivity().startActivity(it);
            o.put("ok", true);
        } catch (Exception e) { o.put("ok", false); o.put("error", "无法打开登录页"); }
        call.resolve(o);
    }
    @PluginMethod public void closeLogin(final PluginCall call) {
        try { MiLoginActivity.finishCurrent(); } catch (Exception ignored) {}
        JSObject o = new JSObject(); o.put("ok", true); call.resolve(o);
    }
    @PluginMethod public void beginLogin(final PluginCall call) {
        new Thread(new Runnable() { public void run() {
            JSObject o = new JSObject();
            try {
                String deviceId = newDeviceId();
                Map<String, String> ck = new HashMap<String, String>(); ck.put("deviceId", deviceId);
                // 不能带 _json=true：该参数会被写进 loginUrl 的重定向链，浏览器打开会直接返回 JSON「70016 登录验证失败」
                Resp r = httpGet(ACCOUNT + "/longPolling/loginUrl?sid=" + SID, null, ck, 15000, 30000);
                if (r.status < 200 || r.status >= 300) throw new ApiException("申请授权失败（HTTP " + r.status + "）");
                JSONObject p = parseObj(r.body); int code = intOf(p.opt("code"));
                if (code != 0) throw new ApiException("小米账号返回错误（code " + code + "）");
                String loginUrl = text(p, "loginUrl"), lp = text(p, "lp");
                if (loginUrl.isEmpty() || lp.isEmpty()) throw new ApiException("授权响应不完整，请重试");
                o.put("ok", true); o.put("loginUrl", loginUrl); o.put("lpUrl", lp); o.put("deviceId", deviceId);
            } catch (Exception e) { o.put("ok", false); o.put("message", safeMsg(e)); }
            call.resolve(o);
        }}).start();
    }
    @PluginMethod public void pollLogin(final PluginCall call) {
        final String lp = call.getString("lpUrl"), deviceId = call.getString("deviceId", "");
        new Thread(new Runnable() { public void run() {
            JSObject o = new JSObject();
            try {
                if (lp == null || !lp.startsWith("https://")) throw new ApiException("授权会话无效，请重试");
                Map<String, String> ck = new HashMap<String, String>(); if (!deviceId.isEmpty()) ck.put("deviceId", deviceId);
                Resp r = httpGet(lp, null, ck, 15000, 125000);
                JSONObject login = parseLoginContent(r, null);
                JSONObject sess = exchangeSts(login, deviceId);
                sess.put("region", detectRegion(sess));
                saveSession(sess);
                o.put("ok", true); o.put("region", sess.optString("region", "cn"));
            } catch (ApiException e) {
                o.put("ok", false); o.put("message", safeMsg(e)); if (e.needConfirm) { o.put("needConfirm", true); o.put("url", e.notifyUrl); }
            } catch (Exception e) { o.put("ok", false); o.put("message", safeMsg(e)); }
            call.resolve(o);
        }}).start();
    }
    private static String safeMsg(Exception e) {
        if (e == null) return "未知错误";
        if (e instanceof ApiException) return e.getMessage();
        if (e instanceof java.net.SocketTimeoutException) return "等待超时：请在小浏览器里完成登录/授权后再返回重试";
        if (e instanceof java.net.UnknownHostException) return "网络不可用，请检查网络后重试";
        if (e instanceof java.net.ConnectException) return "网络连接失败，请检查网络后重试";
        if (e instanceof IOException) return "网络中断或超时，请重试";
        String m = e.getMessage();
        return (m == null || m.isEmpty()) ? ("操作失败（" + e.getClass().getSimpleName() + "）") : m;
    }

    @PluginMethod public void fetchData(final PluginCall call) {
        final int days = Math.max(3, Math.min(30, call.getInt("days", 14)));
        new Thread(new Runnable() { public void run() {
            JSObject o = new JSObject();
            try {
                JSONObject sess = loadSession();
                if (sess == null) { o.put("ok", false); o.put("code", "AUTH"); o.put("message", "还没连接小米运动健康，请先授权"); call.resolve(o); return; }
                JSONObject out = fetchAll(sess, days);
                prefs().edit().putLong("lastSync", System.currentTimeMillis()).apply();
                o.put("ok", true); o.put("fetchedAt", System.currentTimeMillis());
                for (String k : new String[]{"days", "hr", "hrDay", "empty", "message", "counts", "workouts", "workoutError"}) if (out.has(k)) o.put(k, out.opt(k));
            } catch (ApiException e) {
                o.put("ok", false); o.put("code", e.auth ? "AUTH" : "API"); o.put("message", e.auth ? "小米登录已过期，请重新授权一次" : safeMsg(e));
            } catch (Exception e) { o.put("ok", false); o.put("code", "ERROR"); o.put("message", safeMsg(e)); }
            call.resolve(o);
        }}).start();
    }

    private JSONObject fetchAll(JSONObject sess, int days) throws Exception {
        Calendar now = Calendar.getInstance(TimeZone.getDefault(), Locale.US);
        Calendar first = (Calendar) now.clone(); first.add(Calendar.DAY_OF_MONTH, -(days - 1));
        String today = dayKey(now), firstDay = dayKey(first);
        long startKey = utcMidnight(first.get(Calendar.YEAR), first.get(Calendar.MONTH) + 1, first.get(Calendar.DAY_OF_MONTH));
        long endKey = utcMidnight(now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH));
        long windowStart = startKey - 86400L, windowEnd = endKey;

        TreeMap<String, JSONObject> map = new TreeMap<String, JSONObject>();
        Map<String, Boolean> touched = new HashMap<String, Boolean>();
        Map<String, Integer> counts = new HashMap<String, Integer>();
        counts.put("sleep", 0); counts.put("hr", 0); counts.put("spo2", 0); counts.put("stress", 0); counts.put("steps", 0); counts.put("kcal", 0); counts.put("workouts", 0);

        // 每一次运动单独一行：开始/结束、类型、时长、距离、热量、心率与步数。
        // 运动接口的列表键是 sport_records，不是日常健康接口的 data_list。
        JSONArray workouts = new JSONArray();
        String workoutError = "";
        try {
            JSONObject q = new JSONObject();
            long sportEnd = System.currentTimeMillis() / 1000L;
            q.put("start_time", startKey - 1); q.put("end_time", sportEnd);
            q.put("reverse", true); q.put("limit", 50);
            List<JSONObject> rows = getPaged(sess, "data/get_sport_records_by_time", q, "sport_records");
            for (JSONObject row : rows) {
                if (row.optBoolean("deleted", false)) continue;
                long outerTime = row.optLong("time", 0);
                String raw = row.optString("value", ""); if (raw == null || raw.isEmpty()) continue;
                JSONObject val; try { val = new JSONObject(raw); } catch (Exception e) { continue; }
                long start = val.optLong("start_time", outerTime);
                if (start < startKey || start > sportEnd + 120L) continue;
                long duration = Math.max(0, val.optLong("duration", 0));
                long end = val.optLong("end_time", start + duration);
                if (end <= start && duration > 0) end = start + duration;
                if (duration <= 0 && end > start) duration = end - start;
                if (duration < 30) continue;
                int sport = val.optInt("sport_type", 0);
                String sourceKey = row.optString("key", "");
                // sid 是来源设备 ID，同一设备的所有运动会相同，不能作为单次记录主键。
                String id = (sourceKey.isEmpty() ? "workout" : sourceKey) + "-" + start + "-" + sport;
                JSONObject w = new JSONObject();
                w.put("id", "mi:" + id); w.put("start", start * 1000L); w.put("end", Math.max(start, end) * 1000L);
                w.put("sec", duration); w.put("sportCode", sport); w.put("protoType", val.optInt("proto_type", 0));
                w.put("sourceKey", sourceKey); w.put("distance", Math.max(0, val.optDouble("distance", 0)));
                w.put("kcal", Math.max(0, val.optInt("calories", 0))); w.put("totalKcal", Math.max(0, val.optInt("total_cal", 0)));
                w.put("hrAvg", Math.max(0, val.optInt("avg_hrm", 0))); w.put("hrMax", Math.max(0, val.optInt("max_hrm", 0)));
                w.put("hrMin", Math.max(0, val.optInt("min_hrm", 0))); w.put("steps", Math.max(0, val.optInt("steps", 0)));
                w.put("pace", Math.max(0, val.optInt("avg_pace", 0))); w.put("src", "mifit");
                workouts.put(w); counts.put("workouts", counts.get("workouts") + 1);
            }
        } catch (ApiException e) {
            if (e.auth) throw e;
            workoutError = safeMsg(e);
        } catch (Exception e) { workoutError = safeMsg(e); }

        String[] keys = {"steps", "calories", "heart_rate", "spo2", "stress", "sleep"};
        for (String key : keys) {
            JSONObject q = new JSONObject();
            q.put("tag", "daily_report"); q.put("key", key); q.put("reverse", true); q.put("limit", 50);
            q.put("start_time", windowStart); q.put("end_time", windowEnd);
            List<JSONObject> rows = getPaged(sess, "data/get_aggregated_fitness_data_by_time", q);
            for (JSONObject row : rows) {
                long rt = row.optLong("time", 0); if (rt <= 0) continue;
                String day = utcDateOfKey(rt); if (day.compareTo(firstDay) < 0 || day.compareTo(today) > 0) continue;
                String raw = row.optString("value", ""); if (raw == null || raw.isEmpty()) continue;
                JSONObject val; try { val = new JSONObject(raw); } catch (Exception e) { continue; }
                JSONObject d = map.get(day); if (d == null) { d = blankDay(day); map.put(day, d); }
                if (key.equals("steps")) {
                    int steps = Math.max(0, val.optInt("steps", 0));
                    if (steps > 0) { d.put("steps", steps); touched.put(day, true); counts.put("steps", counts.get("steps") + 1); }
                    int sc = Math.max(0, val.optInt("calories", 0)); if (sc > d.optInt("kcal", 0)) d.put("kcal", sc);
                } else if (key.equals("calories")) {
                    int kcal = Math.max(0, val.optInt("calories", 0));
                    if (kcal > 0) { d.put("kcal", Math.max(kcal, d.optInt("kcal", 0))); touched.put(day, true); counts.put("kcal", counts.get("kcal") + 1); }
                } else if (key.equals("heart_rate")) {
                    int avg = Math.max(0, val.optInt("avg_hr", 0)), mx = Math.max(0, val.optInt("max_hr", 0)), mn = Math.max(0, val.optInt("min_hr", 0)), rhr = Math.max(0, val.optInt("avg_rhr", 0));
                    if (avg > 0) { d.put("hrLast", avg); touched.put(day, true); counts.put("hr", counts.get("hr") + 1); }
                    if (mx > 0) d.put("hrMax", mx); if (mn > 0) d.put("hrMin", mn); if (rhr > 0) d.put("resting", rhr);
                } else if (key.equals("spo2")) {
                    int avg = Math.max(0, val.optInt("avg_spo2", 0)), mn = Math.max(0, val.optInt("min_spo2", 0));
                    if (avg > 0) { d.put("spo2", avg); touched.put(day, true); counts.put("spo2", counts.get("spo2") + 1); }
                    if (mn > 0) d.put("spo2Min", mn);
                } else if (key.equals("stress")) {
                    int avg = Math.max(0, val.optInt("avg_stress", 0)), mx = Math.max(0, val.optInt("max_stress", 0));
                    if (avg > 0) { d.put("stress", avg); touched.put(day, true); counts.put("stress", counts.get("stress") + 1); }
                    if (mx > 0) d.put("stressMax", mx);
                } else if (key.equals("sleep")) {
                    int dur = Math.max(0, val.optInt("total_duration", 0));
                    if (dur > 0) {
                        JSONObject sl = new JSONObject();
                        sl.put("dur", dur * 60);
                        sl.put("deep", Math.max(0, val.optInt("sleep_deep_duration", 0)) * 60);
                        sl.put("light", Math.max(0, val.optInt("sleep_light_duration", 0)) * 60);
                        sl.put("rem", Math.max(0, val.optInt("sleep_rem_duration", 0)) * 60);
                        sl.put("awake", Math.max(0, val.optInt("sleep_awake_duration", 0)) * 60);
                        long bed = 0, wake = 0;
                        JSONArray segs = val.optJSONArray("segment_details");
                        if (segs != null && segs.length() > 0) { JSONObject sg = segs.optJSONObject(0); if (sg != null) { bed = sg.optLong("bedtime", 0); wake = sg.optLong("wake_up_time", 0); } }
                        // 接口给的是 Unix 秒；手机/手表前端都用毫秒时间戳计算入睡时间
                        sl.put("start", bed > 0 ? bed * 1000L : 0); sl.put("end", wake > 0 ? wake * 1000L : 0);
                        d.put("sleep", sl); touched.put(day, true); counts.put("sleep", counts.get("sleep") + 1);
                    }
                }
            }
        }

        // 今日心率原始采样点（比日汇总更新）
        List<JSONObject> hrItems = new ArrayList<JSONObject>();
        long nowSec = System.currentTimeMillis() / 1000L;
        long todayStart = nowSec - (now.get(Calendar.HOUR_OF_DAY) * 3600L + now.get(Calendar.MINUTE) * 60L + now.get(Calendar.SECOND));
        try {
            JSONObject q = new JSONObject();
            q.put("key", "heart_rate"); q.put("start_time", todayStart - 86400L); q.put("end_time", nowSec); q.put("reverse", true);
            List<JSONObject> rows = getPaged(sess, "data/get_fitness_data_by_time", q);
            TreeMap<Long, Integer> samples = new TreeMap<Long, Integer>();
            for (JSONObject row : rows) {
                long ot = row.optLong("time", 0); if (ot < todayStart - 3600L || ot > nowSec + 120L) continue;
                String raw = row.optString("value", ""); if (raw == null || raw.isEmpty()) continue;
                JSONObject val; try { val = new JSONObject(raw); } catch (Exception e) { continue; }
                long t = val.optLong("time", ot); if (t < todayStart - 120L || t > nowSec + 120L) t = ot;
                int bpm = val.optInt("bpm", 0); if (bpm <= 20 || bpm > 260) continue;
                samples.put(t, bpm);
            }
            int minBpm = 0, maxBpm = 0, lastBpm = 0;
            for (Map.Entry<Long, Integer> e : samples.entrySet()) {
                JSONObject it = new JSONObject(); it.put("t", e.getKey()); it.put("v", e.getValue()); hrItems.add(it);
                int b = e.getValue(); if (minBpm == 0 || b < minBpm) minBpm = b; if (b > maxBpm) maxBpm = b; lastBpm = b;
            }
            if (hrItems.size() > 220) hrItems = new ArrayList<JSONObject>(hrItems.subList(hrItems.size() - 220, hrItems.size()));
            if (lastBpm > 0) {
                JSONObject d = map.get(today); if (d == null) { d = blankDay(today); map.put(today, d); }
                int oldMin = d.optInt("hrMin", 0), oldMax = d.optInt("hrMax", 0);
                d.put("hrLast", lastBpm); d.put("hrMin", oldMin > 0 ? Math.min(oldMin, minBpm) : minBpm); d.put("hrMax", Math.max(oldMax, maxBpm));
                touched.put(today, true);
            }
        } catch (ApiException e) { if (e.auth) throw e; /* 原始采样失败不影响日汇总 */ }

        JSONArray arr = new JSONArray(); long nowMs = System.currentTimeMillis();
        for (Map.Entry<String, JSONObject> e : map.entrySet()) {
            if (!Boolean.TRUE.equals(touched.get(e.getKey()))) continue;
            JSONObject d = e.getValue(); d.put("updated", nowMs); arr.put(d);
        }
        JSONObject out = new JSONObject();
        out.put("days", arr); out.put("hrDay", today); out.put("hr", new JSONArray(hrItems.toString())); out.put("workouts", workouts);
        out.put("empty", arr.length() == 0 && workouts.length() == 0);
        if (!workoutError.isEmpty()) out.put("workoutError", workoutError);
        JSONObject c = new JSONObject(); for (Map.Entry<String, Integer> e : counts.entrySet()) c.put(e.getKey(), e.getValue()); out.put("counts", c);
        if (arr.length() == 0 && workouts.length() == 0) out.put("message", "已连接小米账号，但云端最近 " + days + " 天没有返回健康或运动记录。请先在「小米运动健康」里下拉同步一次手表，再回来重试。");
        return out;
    }
    private static JSONObject blankDay(String day) throws Exception {
        JSONObject d = new JSONObject();
        d.put("day", day); d.put("hrLast", 0); d.put("hrMin", 0); d.put("hrMax", 0); d.put("resting", 0);
        d.put("steps", 0); d.put("kcal", 0); d.put("spo2", 0); d.put("spo2Min", 0); d.put("stress", 0); d.put("stressMax", 0);
        d.put("sleep", JSONObject.NULL); d.put("relax", 0); d.put("updated", 0);
        return d;
    }
}
