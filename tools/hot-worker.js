// Cloudflare Pages advanced-mode worker.
// Android OTA enabled. iOS native updater UA 1.7+ has fixed webView.reload and version-checked markOk -> real OTA allowed.
// Old iOS native updater (UA 1.6) and iOS WebView browser fallback (old IPAs) are kept on version 1.0.0 so they never run broken OTA.
export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const assetResponse = await env.ASSETS.fetch(request);
    if (url.pathname !== '/hot-update.json' || request.method !== 'GET') {
      return assetResponse;
    }
    const ua = request.headers.get('user-agent') || '';
    // 修复 2.9.3：新版 iOS 原生热更新器 UA 升级为 VitalityHotUpdate/2.0 iOS，
    // 旧门禁只认 1.7~1.x，导致新客户端被误判成旧版、云端版本被改写成 1.0.0。
    // 现按语义版本判断：主版本 >=2 或 1.7+ 都视为已修复的原生热更新器。
    const verMatch = ua.match(/vitalityhotupdate\/(\d+)\.(\d+)/i);
    const isFixedIOSNative = /ios/i.test(ua) && !!verMatch &&
      (parseInt(verMatch[1], 10) >= 2 || (parseInt(verMatch[1], 10) === 1 && parseInt(verMatch[2], 10) >= 7));
    if (isFixedIOSNative) return assetResponse;

    const isIOS = /iphone|ipad|ipod|vitalityhotupdate\/[^\s]+ ios/i.test(ua);
    if (!isIOS) return assetResponse;

    try {
      const manifest = await assetResponse.clone().json();
      manifest.version = '1.0.0';
      manifest.iosOtaDisabled = true;
      manifest.notes = '请安装最新完整 IPA（内置新版热更新器）';
      return new Response(JSON.stringify(manifest), {
        status: 200,
        headers: {
          'Content-Type': 'application/json; charset=utf-8',
          'Cache-Control': 'no-cache, max-age=0',
          'Access-Control-Allow-Origin': '*',
          'X-Content-Type-Options': 'nosniff',
        },
      });
    } catch (_) {
      return assetResponse;
    }
  },
};
