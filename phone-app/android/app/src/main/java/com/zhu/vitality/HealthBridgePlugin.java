package com.zhu.vitality;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.xiaomi.xms.wearable.Status;
import com.xiaomi.xms.wearable.Wearable;
import com.xiaomi.xms.wearable.auth.AuthApi;
import com.xiaomi.xms.wearable.auth.Permission;
import com.xiaomi.xms.wearable.message.MessageApi;
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener;
import com.xiaomi.xms.wearable.node.DataItem;
import com.xiaomi.xms.wearable.node.DataQueryResult;
import com.xiaomi.xms.wearable.node.Node;
import com.xiaomi.xms.wearable.node.NodeApi;
import com.xiaomi.xms.wearable.notify.NotifyApi;
import com.xiaomi.xms.wearable.tasks.OnFailureListener;
import com.xiaomi.xms.wearable.tasks.OnSuccessListener;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.List;

/**
 * 手表桥（元气健康）：
 *  - 用小米穿戴 SDK（xms-wearable-lib 1.4）与手表快应用「元气」通信（interconnect：双向消息）
 *  - 查询手表电量/充电/佩戴状态
 *  - 给手表发通知（久坐/喝水提醒走这里，手表端无需常驻）
 * 前提：APK 包名 com.zhu.vitality 与 rpk 的 package 一致，且两者用同一张证书签名。
 */
@CapacitorPlugin(name = "HealthBridge")
public class HealthBridgePlugin extends Plugin {
    private final Handler main = new Handler(Looper.getMainLooper());
    private NodeApi nodeApi;
    private MessageApi messageApi;
    private AuthApi authApi;
    private NotifyApi notifyApi;
    private OnMessageReceivedListener listener;
    private SharedPreferences prefs;

    private boolean wanted = false;
    private boolean listening = false;
    private String nodeId = null;
    private String nodeName = "";
    private String lastError = "";
    private boolean tickerRunning = false;

    private static final long TICK_MS = 30000L;

    /* ---------------- 状态栏 / 导航栏跟随应用主题（浅色用深色图标，深色用浅色图标） ---------------- */
    private static final int SB_LIGHT = 0xFFF1F6F3;
    private static final int SB_DARK = 0xFF081312;
    private static final String PREF_DARK = "last_dark_theme";

    /** 把状态栏、系统导航栏颜色与图标明暗同步到当前主题；深色模式必须传 true。 */
    public static void applyStatusBar(final android.app.Activity act, final boolean dark) {
        if (act == null) return;
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.view.Window w = act.getWindow();
                    w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                    w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
                    w.setStatusBarColor(dark ? SB_DARK : SB_LIGHT);
                    try { w.setNavigationBarColor(dark ? SB_DARK : SB_LIGHT); } catch (Throwable ignored) {}
                    int flags = w.getDecorView().getSystemUiVisibility();
                    if (android.os.Build.VERSION.SDK_INT >= 23) {
                        if (dark) flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        else flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    }
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        if (dark) flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                        else flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                    w.getDecorView().setSystemUiVisibility(flags);
                } catch (Throwable ignored) {}
            }
        });
    }

    /** 前端每次应用主题（含跟随系统变化）时调用：{ dark: true/false } */
    @PluginMethod
    public void setStatusBarTheme(PluginCall call) {
        boolean dark = Boolean.TRUE.equals(call.getBoolean("dark", false));
        try { if (prefs != null) prefs.edit().putBoolean(PREF_DARK, dark).apply(); } catch (Throwable ignored) {}
        applyStatusBar(getActivity(), dark);
        JSObject o = new JSObject();
        o.put("ok", true);
        call.resolve(o);
    }

    @Override
    public void load() {
        try {
            Context ctx = getContext().getApplicationContext();
            prefs = ctx.getSharedPreferences("vitality_bridge", Context.MODE_PRIVATE);
            nodeApi = Wearable.getNodeApi(ctx);
            messageApi = Wearable.getMessageApi(ctx);
            authApi = Wearable.getAuthApi(ctx);
            notifyApi = Wearable.getNotifyApi(ctx);
        } catch (Throwable t) {
            lastError = "小米穿戴 SDK 初始化失败：" + msg(t);
        }
        listener = new OnMessageReceivedListener() {
            @Override
            public void onMessageReceived(String did, byte[] message) {
                if (message == null) return;
                final String raw = new String(message, StandardCharsets.UTF_8);
                main.post(new Runnable() {
                    @Override public void run() {
                        lastError = "";
                        JSObject ev = new JSObject();
                        ev.put("nodeId", nodeId == null ? "" : nodeId);
                        ev.put("raw", raw);
                        notifyListeners("message", ev);
                    }
                });
            }
        };
        startTicker();
    }

    private static String msg(Throwable t) {
        return t == null ? "未知错误" : (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
    }

    private JSObject status() {
        JSObject o = new JSObject();
        o.put("wanted", wanted);
        o.put("connected", listening && nodeId != null);
        o.put("nodeId", nodeId == null ? "" : nodeId);
        o.put("deviceName", nodeName == null ? "" : nodeName);
        o.put("error", lastError == null ? "" : lastError);
        return o;
    }

    @PluginMethod
    public void start(PluginCall call) {
        wanted = true;
        refresh(call);
    }

    @PluginMethod
    public void status(PluginCall call) {
        if (wanted) refresh(call);
        else call.resolve(status());
    }

    private void refresh(final PluginCall call) {
        if (nodeApi == null) {
            if (lastError.isEmpty()) lastError = "小米穿戴 SDK 不可用";
            call.resolve(status());
            return;
        }
        try {
            nodeApi.getConnectedNodes()
                .addOnSuccessListener(new OnSuccessListener<List<Node>>() {
                    @Override public void onSuccess(List<Node> nodes) {
                        if (nodes == null || nodes.isEmpty()) {
                            lastError = "没找到已连接的手表：确认装了小米运动健康、手表已连上手机";
                            String old = nodeId;
                            if (old != null && messageApi != null) {
                                try { messageApi.removeListener(old); } catch (Throwable ignored) {}
                            }
                            nodeId = null;
                            nodeName = "";
                            listening = false;
                            call.resolve(status());
                            return;
                        }
                        Node n = nodes.get(0);
                        boolean changed = nodeId == null || !nodeId.equals(n.id);
                        nodeId = n.id;
                        nodeName = n.name == null ? "" : n.name;
                        if (changed || !listening) attach(call);
                        else call.resolve(status());
                    }
                })
                .addOnFailureListener(new OnFailureListener() {
                    @Override public void onFailure(Exception e) {
                        lastError = "查询已连接设备失败：" + msg(e);
                        call.resolve(status());
                    }
                });
        } catch (Throwable t) {
            lastError = "查询已连接设备出错：" + msg(t);
            call.resolve(status());
        }
    }

    /** 申请 DEVICE_MANAGER + NOTIFY（首次会自动授予），再注册消息监听。 */
    private void attach(final PluginCall call) {
        if (authApi == null) { doAttach(call); return; }
        try {
            authApi.requestPermission(nodeId, Permission.DEVICE_MANAGER, Permission.NOTIFY)
                .addOnSuccessListener(new OnSuccessListener<Permission[]>() {
                    @Override public void onSuccess(Permission[] permissions) { doAttach(call); }
                })
                .addOnFailureListener(new OnFailureListener() {
                    @Override public void onFailure(Exception e) {
                        // 权限没拿到也试一次注册，失败会把真实原因写进 lastError
                        doAttach(call);
                    }
                });
        } catch (Throwable t) {
            doAttach(call);
        }
    }

    private void doAttach(final PluginCall call) {
        final String id = nodeId;
        if (id == null) { call.resolve(status()); return; }
        try {
            messageApi.addListener(id, listener)
                .addOnSuccessListener(new OnSuccessListener<Void>() {
                    @Override public void onSuccess(Void v) {
                        if (id.equals(nodeId)) { listening = true; lastError = ""; }
                        call.resolve(status());
                    }
                })
                .addOnFailureListener(new OnFailureListener() {
                    @Override public void onFailure(Exception e) {
                        if (id.equals(nodeId)) { listening = false; lastError = "注册消息监听失败：" + msg(e); }
                        call.resolve(status());
                    }
                });
        } catch (Throwable t) {
            listening = false;
            lastError = "注册消息监听出错：" + msg(t);
            call.resolve(status());
        }
    }

    @PluginMethod
    public void send(final PluginCall call) {
        final String data = call.getString("data");
        if (data == null || data.isEmpty()) { call.reject("data 不能为空"); return; }
        if (nodeId == null || !listening) {
            JSObject o = new JSObject();
            o.put("ok", false);
            o.put("error", lastError == null || lastError.isEmpty() ? "还没连上手表" : lastError);
            call.resolve(o);
            return;
        }
        try {
            final byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
            messageApi.sendMessage(nodeId, bytes)
                .addOnSuccessListener(new OnSuccessListener<Void>() {
                    @Override public void onSuccess(Void v) {
                        JSObject o = new JSObject();
                        o.put("ok", true);
                        call.resolve(o);
                    }
                })
                .addOnFailureListener(new OnFailureListener() {
                    @Override public void onFailure(Exception e) {
                        lastError = "发送到手表失败：" + msg(e);
                        JSObject o = new JSObject();
                        o.put("ok", false);
                        o.put("error", lastError);
                        call.resolve(o);
                    }
                });
        } catch (Throwable t) {
            lastError = "发送到手表出错：" + msg(t);
            JSObject o = new JSObject();
            o.put("ok", false);
            o.put("error", lastError);
            call.resolve(o);
        }
    }

    private static String statusText(Status st) {
        if (st == null) return "未知结果";
        if (st.isSuccess()) return "成功";
        if (st.equals(Status.RESULT_PERMISSION_DENIED)) return "没有通知权限（Permission.NOTIFY）";
        if (st.equals(Status.RESULT_APP_NOT_INSTALLED)) return "手表上还没安装「元气」";
        if (st.equals(Status.RESULT_PACKAGE_NOT_INSTALLED)) return "小米运动健康未安装";
        if (st.equals(Status.RESULT_SIGNATURE_VERIFY_FAILED)) return "rpk 与 APK 签名不一致";
        if (st.equals(Status.RESULT_DISCONNECTED)) return "手表未连接";
        if (st.equals(Status.RESULT_TIMEOUT)) return "发送超时";
        return "发送失败（code " + st.getCode() + "）";
    }

    /** 发一条通知到手表（手表端不需要打开任何应用） */
    @PluginMethod
    public void notifyWatch(final PluginCall call) {
        final String title = call.getString("title", "元气健康");
        final String message = call.getString("message", "");
        if (notifyApi == null || nodeId == null) {
            JSObject o = new JSObject();
            o.put("ok", false);
            o.put("error", nodeId == null ? "还没连上手表" : "通知服务不可用");
            call.resolve(o);
            return;
        }
        try {
            notifyApi.sendNotify(nodeId, title, message)
                .addOnSuccessListener(new OnSuccessListener<Status>() {
                    @Override public void onSuccess(Status st) {
                        JSObject o = new JSObject();
                        boolean ok = st != null && st.isSuccess();
                        o.put("ok", ok);
                        o.put("code", st == null ? -1 : st.getCode());
                        o.put("error", ok ? "" : statusText(st));
                        call.resolve(o);
                    }
                })
                .addOnFailureListener(new OnFailureListener() {
                    @Override public void onFailure(Exception e) {
                        JSObject o = new JSObject();
                        o.put("ok", false);
                        o.put("error", "发送通知失败：" + msg(e));
                        call.resolve(o);
                    }
                });
        } catch (Throwable t) {
            JSObject o = new JSObject();
            o.put("ok", false);
            o.put("error", "发送通知出错：" + msg(t));
            call.resolve(o);
        }
    }

    /** 查询手表电量 / 充电 / 佩戴 */
    @PluginMethod
    public void deviceInfo(final PluginCall call) {
        final JSObject o = new JSObject();
        if (nodeApi == null || nodeId == null) {
            o.put("ok", false);
            o.put("error", nodeId == null ? "还没连上手表" : "SDK 不可用");
            call.resolve(o);
            return;
        }
        try {
            nodeApi.query(nodeId, DataItem.ITEM_BATTERY).addOnSuccessListener(new OnSuccessListener<DataQueryResult>() {
                @Override public void onSuccess(DataQueryResult r) {
                    o.put("ok", true);
                    o.put("battery", r == null ? -1 : r.battery);
                    o.put("charging", r != null && r.isCharging);
                    o.put("wearing", r != null && r.isWearing);
                    call.resolve(o);
                }
            }).addOnFailureListener(new OnFailureListener() {
                @Override public void onFailure(Exception e) {
                    o.put("ok", false);
                    o.put("error", "查询手表状态失败：" + msg(e));
                    call.resolve(o);
                }
            });
        } catch (Throwable t) {
            o.put("ok", false);
            o.put("error", "查询手表状态出错：" + msg(t));
            call.resolve(o);
        }
    }

    /* ---------- 久坐 / 喝水提醒（手机端定时 → 手表通知） ---------- */

    private void startTicker() {
        if (tickerRunning) return;
        tickerRunning = true;
        main.postDelayed(tickRunnable, TICK_MS);
    }

    private final Runnable tickRunnable = new Runnable() {
        @Override public void run() {
            try { tick(); } catch (Throwable ignored) {}
            main.postDelayed(this, TICK_MS);
        }
    };

    private void tick() {
        if (prefs == null || notifyApi == null || nodeId == null || !listening) return;
        String raw = prefs.getString("rem_cfg", "");
        if (raw == null || raw.isEmpty()) return;
        JSONObject cfg;
        try { cfg = new JSONObject(raw); } catch (Throwable t) { return; }
        long now = System.currentTimeMillis();
        tickOne(cfg, "sit", now, "元气提醒 · 该起来动一动啦", "久坐超过 %d 分钟了，站起来走走、看看远处，让腰和眼睛歇一下。");
        tickOne(cfg, "water", now, "元气提醒 · 喝口水吧", "该补充水分啦，去喝一杯温水，顺便伸个懒腰。");
        tickDaily(cfg, now);
    }

    /** 每日定时提醒：cfg.daily = [{id,on,time:"HH:MM",title,msg}]（就寝 / 晨起称重 / 用药等） */
    private void tickDaily(JSONObject cfg, long now) {
        JSONArray arr = cfg.optJSONArray("daily");
        if (arr == null || arr.length() == 0) return;
        String dayKey = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date(now));
        Calendar base = Calendar.getInstance();
        base.setTimeInMillis(now);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null || !it.optBoolean("on", true)) continue;
            String id = it.optString("id", "");
            String time = it.optString("time", "");
            if (id.isEmpty() || !time.matches("\\d{2}:\\d{2}")) continue;
            String[] p = time.split(":");
            Calendar sched = (Calendar) base.clone();
            sched.set(Calendar.HOUR_OF_DAY, Integer.parseInt(p[0]));
            sched.set(Calendar.MINUTE, Integer.parseInt(p[1]));
            sched.set(Calendar.SECOND, 0);
            sched.set(Calendar.MILLISECOND, 0);
            long st = sched.getTimeInMillis();
            // 只在该时间点之后的 30 分钟内触发（进程被系统回收后恢复也不至于在深夜补发）
            if (now < st || now - st > 30 * 60000L) continue;
            String firedKey = "fired_" + id;
            if (dayKey.equals(prefs.getString(firedKey, ""))) continue;
            prefs.edit().putString(firedKey, dayKey).apply();
            final String title = it.optString("title", "元气提醒");
            final String msg = it.optString("msg", "");
            try { notifyApi.sendNotify(nodeId, title, msg); } catch (Throwable ignored) {}
            main.post(new Runnable() {
                @Override public void run() {
                    JSObject ev = new JSObject();
                    ev.put("title", title);
                    ev.put("message", msg);
                    ev.put("at", System.currentTimeMillis());
                    notifyListeners("reminderFired", ev);
                }
            });
        }
    }

    private void tickOne(JSONObject cfg, String key, long now, String title, String fmt) {
        JSONObject c = cfg.optJSONObject(key);
        if (c == null || !c.optBoolean("on", false)) return;
        int interval = Math.max(15, c.optInt("intervalMin", key.equals("sit") ? 45 : 90));
        int startH = c.optInt("startHour", 8);
        int endH = c.optInt("endHour", 22);
        Calendar cal = Calendar.getInstance();
        int h = cal.get(Calendar.HOUR_OF_DAY);
        boolean inWindow = (startH <= endH) ? (h >= startH && h < endH) : (h >= startH || h < endH);
        String lastKey = "last_" + key;
        long last = prefs.getLong(lastKey, 0L);
        if (last == 0L) { prefs.edit().putLong(lastKey, now).apply(); return; }
        if (!inWindow) {
            // 不在提醒时段内：保持滑动基准，进入时段后再等一个完整间隔才提醒
            prefs.edit().putLong(lastKey, now).apply();
            return;
        }
        if (now - last >= interval * 60000L) {
            final String fTitle = title;
            final String fMsg = String.format(fmt, interval);
            try {
                notifyApi.sendNotify(nodeId, fTitle, fMsg);
            } catch (Throwable ignored) {}
            prefs.edit().putLong(lastKey, now).apply();
            main.post(new Runnable() {
                @Override public void run() {
                    JSObject ev = new JSObject();
                    ev.put("title", fTitle);
                    ev.put("message", fMsg);
                    ev.put("at", System.currentTimeMillis());
                    notifyListeners("reminderFired", ev);
                }
            });
        }
    }

    /** 设置提醒：{ sit:{on,intervalMin,startHour,endHour}, water:{...}, daily:[{id,on,time,title,msg}] } */
    @PluginMethod
    public void setReminders(PluginCall call) {
        if (prefs == null) { call.reject("提醒服务不可用"); return; }
        JSONObject cfg = new JSONObject();
        try {
            JSObject data = call.getData();
            if (data != null) {
                Iterator<String> it = data.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = data.opt(k);
                    if (v != null) cfg.put(k, v);
                }
            } else {
                JSObject sit = call.getObject("sit");
                JSObject water = call.getObject("water");
                if (sit != null) cfg.put("sit", new JSONObject(sit.toString()));
                if (water != null) cfg.put("water", new JSONObject(water.toString()));
            }
        } catch (Throwable ignored) {}
        long now = System.currentTimeMillis();
        prefs.edit()
            .putString("rem_cfg", cfg.toString())
            .putLong("last_sit", now)
            .putLong("last_water", now)
            .apply();
        startTicker();
        JSObject o = new JSObject();
        o.put("ok", true);
        call.resolve(o);
    }

    @PluginMethod
    public void clearReminders(PluginCall call) {
        if (prefs != null) prefs.edit().remove("rem_cfg").apply();
        JSObject o = new JSObject();
        o.put("ok", true);
        call.resolve(o);
    }

    @PluginMethod
    public void stop(PluginCall call) {
        wanted = false;
        String id = nodeId;
        if (listening && messageApi != null && id != null) {
            try { messageApi.removeListener(id); } catch (Throwable ignored) {}
        }
        listening = false;
        call.resolve(status());
    }

    @Override
    protected void handleOnDestroy() {
        try { if (listening && messageApi != null && nodeId != null) messageApi.removeListener(nodeId); } catch (Throwable ignored) {}
        listening = false;
        main.removeCallbacks(tickRunnable);
        tickerRunning = false;
        super.handleOnDestroy();
    }
}