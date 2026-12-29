package com.zhu.vitality;

import android.content.SharedPreferences;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(HealthBridgePlugin.class);
        registerPlugin(MiFitPlugin.class);
        registerPlugin(HotUpdatePlugin.class);
        super.onCreate(savedInstanceState);
        try { bridge.getWebView().setBackgroundColor(0); } catch (Exception ignored) {}
        // 冷启动先用上次的主题涂状态栏，避免深色模式下先闪一条白条；网页加载后再由前端精确同步
        applySavedStatusBar();
    }

    @Override
    public void onResume() {
        super.onResume();
        applySavedStatusBar();
    }

    private void applySavedStatusBar() {
        try {
            SharedPreferences sp = getApplicationContext().getSharedPreferences("vitality_bridge", MODE_PRIVATE);
            boolean dark = sp.getBoolean("last_dark_theme", false);
            HealthBridgePlugin.applyStatusBar(this, dark);
        } catch (Throwable ignored) {}
    }
}
