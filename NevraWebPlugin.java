package com.nevra.browser;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.view.MotionEvent;
import android.view.View;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.browser.customtabs.CustomTabsIntent;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.util.ArrayList;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

// WebView native Nevra: tampil di antara bilah atas dan toolbar bawah (milik UI HTML), dengan dukungan unduhan.
@CapacitorPlugin(name = "NevraWeb")
public class NevraWebPlugin extends Plugin {
    // Jaringan iklan/pengalih yang umum membajak klik. Daftar ini kecil dan bisa diperluas.
    private static final String[] AD_HOSTS = {
            "trafficdeposit.com", "exoclick.com", "exosrv.com", "exdynsrv.com", "magsrv.com", "realsrv.com",
            "juicyads.com", "trafficjunky.net", "trafficjunky.com", "trafficstars.com", "tsyndicate.com",
            "popads.net", "popcash.net", "propellerads.com", "adsterra.com", "highperformanceformat.com",
            "adcash.com", "clickadu.com"
    };
    private static volatile boolean adBlock = true;

    private static boolean isAd(String url) {
        if (!adBlock || url == null) return false;
        try {
            String h = Uri.parse(url).getHost();
            if (h == null) return false;
            for (String d : AD_HOSTS) {
                if (h.equals(d) || h.endsWith("." + d)) return true;
            }
        } catch (Exception e) {
            // anggap bukan iklan
        }
        return false;
    }

    private static WebView sWeb;
    private static NevraWebPlugin sSelf;
    private WebView web;
    private View customView;
    private WebChromeClient.CustomViewCallback customCb;
    private static final int FILE_CHOOSER_REQ = 1001;
    private ValueCallback<Uri[]> fileChooserCb;
    private String lastAuthSite = "";

    static boolean goBackIfPossible() {
        if (sSelf != null && sSelf.customView != null) {
            sSelf.hideFullscreen();
            return true;
        }
        if (sWeb != null && sWeb.getVisibility() == View.VISIBLE && sWeb.canGoBack()) {
            sWeb.goBack();
            return true;
        }
        return false;
    }

    private FrameLayout.LayoutParams lp(int top, int bottom) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        p.topMargin = top;
        p.bottomMargin = bottom;
        return p;
    }

    private void ui(Runnable r) {
        getActivity().runOnUiThread(r);
    }

    private void state(String ev, WebView v, String u) {
        JSObject o = new JSObject();
        o.put("url", u == null ? "" : u);
        String t = v.getTitle();
        o.put("title", t == null ? "" : t);
        o.put("canGoBack", v.canGoBack());
        o.put("canGoForward", v.canGoForward());
        notifyListeners(ev, o);
    }

    private void showFullscreen(View view, WebChromeClient.CustomViewCallback cb) {
        if (customView != null) {
            cb.onCustomViewHidden();
            return;
        }
        customView = view;
        customCb = cb;
        ViewGroup root = (ViewGroup) getActivity().findViewById(android.R.id.content);
        root.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        getActivity().getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private void hideFullscreen() {
        if (customView == null) return;
        ViewGroup root = (ViewGroup) getActivity().findViewById(android.R.id.content);
        root.removeView(customView);
        customView = null;
        if (customCb != null) {
            customCb.onCustomViewHidden();
            customCb = null;
        }
        getActivity().getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
    }

    private void openInCustomTab(String url) {
        try {
            CustomTabsIntent tabs = new CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build();
            tabs.launchUrl(getActivity(), Uri.parse(url));
        } catch (Exception e) {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                getActivity().startActivity(intent);
            } catch (Exception ignored) {
                Toast.makeText(getActivity(), "Tidak ada browser untuk membuka halaman ini",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    // Beri tahu UI (JS) bahwa login dialihkan ke Chrome/Custom Tab, supaya UI bisa
    // menjelaskan: selesaikan login di sana, dan situsnya bisa dibuka lagi di Chrome
    // lewat tombol globe di address bar. Sesi Custom Tab TIDAK pindah ke WebView,
    // itu batasan Android, bukan bug: cookie Chrome dan cookie WebView beda tempat.
    private void notifyAuthExternal(String authUrl, String siteUrl) {
        try {
            JSObject o = new JSObject();
            o.put("url", authUrl == null ? "" : authUrl);
            o.put("site", siteUrl == null ? "" : siteUrl);
            o.put("retryOnTrustedBrowser", true);
            notifyListeners("authExternal", o);
        } catch (Exception ignored) {
        }
    }

    private void openAuthInCustomTab(String authUrl) {
        // OAuth popup tidak boleh dipindahkan sendirian ke Custom Tab:
        // beberapa situs (mis. Google Identity Services popup) membutuhkan
        // window.opener/postMessage dari halaman asal. Jika hanya URL Google
        // yang dibuka di Custom Tab, callback popup terputus dan situs
        // menampilkan "Sign-in was interrupted".
        //
        // Buka ulang HALAMAN ASAL di browser tepercaya. Pengguna kemudian
        // menekan tombol login sekali lagi di sana, sehingga halaman dan
        // popup OAuth berjalan dalam konteks browser yang sama.
        String site = web != null ? web.getUrl() : null;
        if (site != null && (site.startsWith("https://") || site.startsWith("http://"))) {
            lastAuthSite = site;
        }
        String target = (lastAuthSite != null && !lastAuthSite.isEmpty()) ? lastAuthSite : authUrl;
        notifyAuthExternal(authUrl, target);
        openInCustomTab(target);
    }

    // UA seperti Chrome mobile asli: hapus penanda WebView ("; wv" dan "Version/4.0").
    // Banyak situs (bukan cuma Google) menolak login kalau UA-nya ketahuan WebView.
    // Ini TIDAK menjamin Google mau login di dalam WebView — Google juga mengecek
    // header lain — makanya login Google tetap dilempar ke Custom Tab di bawah.
    private String chromeLikeUserAgent(Context ctx) {
        try {
            String def = WebSettings.getDefaultUserAgent(ctx);
            if (def == null || def.isEmpty()) def = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
            def = def.replace("; wv", "").replace("Version/4.0 ", "").replace("Version/4.0", "");
            return def;
        } catch (Exception e) {
            return "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
        }
    }

    private void applyBrowserSettings(WebView w) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(true);
        // PENTING: banyak tombol login / OAuth / wallet memakai window.open().
        // Dulu false, jadi popup login tidak pernah terbuka.
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setAllowContentAccess(true);
        try { s.setTextZoom(100); } catch (Exception ignored) {}
        try { s.setUserAgentString(chromeLikeUserAgent(w.getContext())); } catch (Exception ignored) {}
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(w, true);
    }

    private static boolean hostEnds(String host, String suffix) {
        return host.equals(suffix) || host.endsWith("." + suffix);
    }

    // Provider login yang memblokir WebView dan HARUS dibuka di Custom Tab (Chrome asli).
    // Daftar ini sengaja luas supaya berlaku ke semua web, bukan cuma KieDex / Google.
    private boolean isExternalAuthUrl(String url) {
        if (url == null) return false;
        Uri uri;
        try { uri = Uri.parse(url); } catch (Exception e) { return false; }
        String host = uri.getHost();
        if (host == null) return false;
        host = host.toLowerCase(java.util.Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(java.util.Locale.ROOT);
        String full = url.toLowerCase(java.util.Locale.ROOT);
        // Google / YouTube
        if (hostEnds(host, "accounts.google.com") || hostEnds(host, "accounts.youtube.com")
                || hostEnds(host, "oauth2.googleapis.com")) return true;
        // Microsoft
        if (hostEnds(host, "login.microsoftonline.com") || hostEnds(host, "login.live.com")
                || hostEnds(host, "login.microsoft.com")) return true;
        // Apple
        if (hostEnds(host, "appleid.apple.com")) return true;
        // Facebook / Meta — hanya halaman OAuth-nya, bukan facebook.com biasa
        if (hostEnds(host, "facebook.com") && (path.contains("/dialog/oauth") || path.contains("/login"))) return true;
        // GitHub / Discord / X / LinkedIn OAuth
        if (hostEnds(host, "github.com") && path.contains("/login/oauth")) return true;
        if (hostEnds(host, "discord.com") && path.contains("/oauth2")) return true;
        if ((hostEnds(host, "api.twitter.com") || hostEnds(host, "x.com")) && path.contains("/oauth")) return true;
        if (hostEnds(host, "linkedin.com") && path.contains("/oauth")) return true;
        // Telegram OAuth
        if (hostEnds(host, "oauth.telegram.org")) return true;
        // Provider generik: host auth0 / okta / cognito, atau path oauth/authorize di host login khusus
        if (host.contains("auth0") || host.contains("okta") || host.contains("cognito")) return true;
        if ((full.contains("oauth2/authorize") || full.contains("oauth/authorize"))
                && (host.contains("google") || host.contains("facebook") || host.contains("microsoft")
                || host.contains("apple") || host.contains("github") || host.contains("discord"))) return true;
        return false;
    }

    private void ensure() {
        if (web != null) return;
        ViewGroup root = (ViewGroup) getActivity().findViewById(android.R.id.content);
        web = new WebView(getActivity());
        sWeb = web;
        sSelf = this;
        applyBrowserSettings(web);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String u = r.getUrl().toString();
                if (isAd(u)) {
                    notifyListeners("popupBlocked", new JSObject());
                    return true;
                }
                if (isExternalAuthUrl(u)) {
                    openAuthInCustomTab(u);
                    return true;
                }
                if (u.startsWith("http://") || u.startsWith("https://")) return false;
                JSObject o = new JSObject();
                o.put("url", u);
                notifyListeners("blocked", o);
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                if (isAd(r.getUrl().toString())) {
                    return new WebResourceResponse("text/plain", "utf-8", new java.io.ByteArrayInputStream(new byte[0]));
                }
                return super.shouldInterceptRequest(v, r);
            }

            @Override
            public void onPageStarted(WebView v, String u, Bitmap f) {
                state("pageStarted", v, u);
            }

            @Override
            public void onPageFinished(WebView v, String u) {
                try { CookieManager.getInstance().flush(); } catch (Exception ignored) {}
                state("pageFinished", v, u);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView v, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                if (!isUserGesture) {
                    notifyListeners("popupBlocked", new JSObject());
                    return false;
                }
                // Tangkap alamat tujuan popup lewat WebView sementara, lalu putuskan: iklan diblokir, lainnya dibuka di halaman ini.
                // WebView sementara ini WAJIB dikasih setting yang sama (JS nyala, UA Chrome),
                // kalau tidak popup login yang pakai JS redirect tidak akan pernah kebaca alamatnya.
                final WebView tmp = new WebView(getActivity());
                applyBrowserSettings(tmp);
                tmp.setWebViewClient(new WebViewClient() {
                    private boolean done = false;

                    private void handle(String u) {
                        if (done || u == null || u.equals("about:blank")) return;
                        done = true;
                        if (isExternalAuthUrl(u)) {
                            openAuthInCustomTab(u);
                        } else if (isAd(u) || !(u.startsWith("http://") || u.startsWith("https://"))) {
                            notifyListeners("popupBlocked", new JSObject());
                        } else {
                            web.loadUrl(u);
                        }
                        new Handler(Looper.getMainLooper()).post(() -> tmp.destroy());
                    }

                    @Override
                    public boolean shouldOverrideUrlLoading(WebView t, WebResourceRequest r) {
                        handle(r.getUrl().toString());
                        return true;
                    }

                    @Override
                    public void onPageStarted(WebView t, String u, Bitmap f) {
                        handle(u);
                    }

                    @Override
                    public void onPageFinished(WebView t, String u) {
                        handle(u);
                    }
                });
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(tmp);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback cb) {
                showFullscreen(view, cb);
            }

            @Override
            public void onHideCustomView() {
                hideFullscreen();
            }

            @Override
            public void onReceivedIcon(WebView v, Bitmap icon) {
                try {
                    if (icon == null) return;
                    Bitmap b = icon.getWidth() > 64 ? Bitmap.createScaledBitmap(icon, 64, 64, true) : icon;
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    b.compress(Bitmap.CompressFormat.PNG, 100, bos);
                    String data = "data:image/png;base64,"
                            + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
                    JSObject o = new JSObject();
                    String u = v.getUrl();
                    o.put("url", u == null ? "" : u);
                    o.put("icon", data);
                    notifyListeners("favicon", o);
                } catch (Exception e) {
                    // abaikan: UI memakai ikon cadangan
                }
            }

            @Override
            public void onProgressChanged(WebView v, int p) {
                JSObject o = new JSObject();
                o.put("progress", p);
                notifyListeners("progress", o);
            }

            // Banyak situs login / KYC minta upload file (KTP, foto) — tanpa ini tombol upload mati.
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileChooserCb != null) fileChooserCb.onReceiveValue(null);
                fileChooserCb = cb;
                try {
                    Intent intent = params.createIntent();
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    getActivity().startActivityForResult(intent, FILE_CHOOSER_REQ);
                    return true;
                } catch (Exception e) {
                    try {
                        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        getActivity().startActivityForResult(Intent.createChooser(intent, "Pilih file"), FILE_CHOOSER_REQ);
                        return true;
                    } catch (Exception ignored) {
                        fileChooserCb = null;
                        cb.onReceiveValue(null);
                        return false;
                    }
                }
            }

            // Situs yang minta kamera / mikrofon (verifikasi wajah, dll) — izinkan untuk halaman https.
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                try { request.grant(request.getResources()); } catch (Exception e) { try { request.deny(); } catch (Exception ignored) {} }
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                try { callback.invoke(origin, true, false); } catch (Exception ignored) {}
            }
        });

        // Hanya memberi tahu UI saat halaman disentuh (agar kolom URL kehilangan fokus); tidak mengubah perilaku WebView.
        web.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                notifyListeners("webTouch", new JSObject());
            }
            return false;
        });

        web.setDownloadListener((url, ua, cd, mime, len) -> {
            Log.i("NevraDownload", "DownloadListener: url=" + url + ", mime=" + mime + ", length=" + len);
            JSObject attempt = new JSObject();
            attempt.put("url", url == null ? "" : url);
            attempt.put("mime", mime == null ? "" : mime);
            attempt.put("size", len);
            notifyListeners("downloadAttempt", attempt);
            try {
                if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
                    throw new IllegalArgumentException("jenis tautan unduhan belum didukung ("
                            + (url == null ? "kosong" : url.split(":")[0]) + ")");
                }
                String name = URLUtil.guessFileName(url, cd, mime);
                String ref = web.getUrl();
                long did;
                try {
                    did = enqueueDownload(url, ua, mime, name, ref, true);
                } catch (Exception first) {
                    Log.e("NevraDownload", "Percobaan 1 gagal", first);
                    try {
                        did = enqueueDownload(url, null, mime, name, null, false);
                    } catch (Exception second) {
                        throw new RuntimeException(first.getClass().getSimpleName() + ": " + first.getMessage()
                                + " | percobaan 2 - " + second.getClass().getSimpleName() + ": " + second.getMessage());
                    }
                }
                Log.i("NevraDownload", "enqueue berhasil, id=" + did + ", name=" + name);
                JSObject o = new JSObject();
                o.put("id", did);
                o.put("name", name);
                o.put("url", url);
                o.put("mime", mime == null ? "" : mime);
                o.put("size", len);
                notifyListeners("download", o);
            } catch (Exception e) {
                String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
                Log.e("NevraDownload", "Gagal memulai unduhan", e);
                Toast.makeText(getActivity(), "Unduhan gagal: " + msg, Toast.LENGTH_LONG).show();
                JSObject o = new JSObject();
                o.put("error", msg);
                o.put("url", url == null ? "" : url);
                notifyListeners("downloadError", o);
            }
        });

        root.addView(web, lp(0, 0));
    }

    private long enqueueDownload(String url, String ua, String mime, String name, String ref, boolean publicDir) {
        DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
        if (mime != null && !mime.isEmpty()) r.setMimeType(mime);
        r.setTitle(name);
        r.setDescription("Nevra Browser");
        if (publicDir) {
            String ck = CookieManager.getInstance().getCookie(url);
            if (ck != null) r.addRequestHeader("Cookie", ck);
            if (ua != null) r.addRequestHeader("User-Agent", ua);
            if (ref != null && ref.startsWith("http")) r.addRequestHeader("Referer", ref);
        }
        r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        if (publicDir) {
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
        } else {
            r.setDestinationInExternalFilesDir(getActivity(), Environment.DIRECTORY_DOWNLOADS, name);
        }
        DownloadManager dm = (DownloadManager) getActivity().getSystemService(Context.DOWNLOAD_SERVICE);
        return dm.enqueue(r);
    }

    // Dipanggil dari MainActivity.onActivityResult (dan dari Capacitor kalau ia meneruskan).
    // fileChooserCb di-nol-kan dulu, jadi kalau dipanggil dua kali, panggilan kedua aman (return).
    public static void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (sSelf != null) sSelf.handleFileChooserResult(requestCode, resultCode, data);
    }

    private void handleFileChooserResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != FILE_CHOOSER_REQ || fileChooserCb == null) return;
        ValueCallback<Uri[]> cb = fileChooserCb;
        fileChooserCb = null;
        try {
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    ClipData clip = data.getClipData();
                    ArrayList<Uri> list = new ArrayList<>();
                    for (int i = 0; i < clip.getItemCount(); i++) list.add(clip.getItemAt(i).getUri());
                    results = list.toArray(new Uri[0]);
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            cb.onReceiveValue(results);
        } catch (Exception e) {
            try { cb.onReceiveValue(null); } catch (Exception ignored) {}
        }
    }

    @Override
    protected void handleOnActivityResult(int requestCode, int resultCode, Intent data) {
        super.handleOnActivityResult(requestCode, resultCode, data);
        handleFileChooserResult(requestCode, resultCode, data);
    }

    @PluginMethod
    public void toast(final PluginCall call) {
        final String t = call.getString("text");
        ui(() -> {
            Toast.makeText(getActivity(), t == null ? "" : t, Toast.LENGTH_LONG).show();
            call.resolve();
        });
    }

    @PluginMethod
    public void accent(final PluginCall call) {
        JSObject o = new JSObject();
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                int c = getActivity().getResources().getColor(android.R.color.system_accent1_200, getActivity().getTheme());
                o.put("color", String.format("#%06X", 0xFFFFFF & c));
            }
        } catch (Exception e) {
            // abaikan: JS memakai warna cadangan
        }
        call.resolve(o);
    }

    @PluginMethod
    public void setAdBlock(final PluginCall call) {
        Boolean on = call.getBoolean("on", true);
        adBlock = on == null || on;
        call.resolve();
    }

    @PluginMethod
    public void open(final PluginCall call) {
        final String url = call.getString("url");
        final int top = call.getInt("top", 0);
        final int bottom = call.getInt("bottom", 0);
        ui(() -> {
            ensure();
            web.setLayoutParams(lp(top, bottom));
            web.setVisibility(View.VISIBLE);
            if (url != null && !url.isEmpty()) web.loadUrl(url);
            call.resolve();
        });
    }

    @PluginMethod
    public void openExternal(final PluginCall call) {
        final String url = call.getString("url");
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            call.reject("URL tidak valid");
            return;
        }
        ui(() -> {
            try {
                openInCustomTab(url);
                call.resolve();
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    // Buka situs yang sedang dibuka di WebView, di Chrome/Custom Tab.
    // Dipakai setelah login Google selesai di Custom Tab: karena sesi Chrome tidak
    // pindah ke WebView, cara supaya tetap login adalah lanjutkan situs itu di Chrome.
    // Kalau situsnya terakhir dibuka dari login (lastAuthSite), pakai itu; kalau tidak, pakai URL WebView sekarang.
    @PluginMethod
    public void openCurrentSiteInCustomTab(final PluginCall call) {
        ui(() -> {
            try {
                String url = null;
                if (lastAuthSite != null && !lastAuthSite.isEmpty()) url = lastAuthSite;
                else if (web != null) url = web.getUrl();
                if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
                    call.reject("Tidak ada situs yang sedang dibuka");
                    return;
                }
                openInCustomTab(url);
                call.resolve();
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    @PluginMethod
    public void show(final PluginCall call) {
        final int top = call.getInt("top", 0);
        final int bottom = call.getInt("bottom", 0);
        ui(() -> {
            if (web != null) {
                web.setLayoutParams(lp(top, bottom));
                web.setVisibility(View.VISIBLE);
            }
            call.resolve();
        });
    }

    @PluginMethod
    public void hide(final PluginCall call) {
        ui(() -> {
            if (web != null) web.setVisibility(View.GONE);
            call.resolve();
        });
    }

    @PluginMethod
    public void back(final PluginCall call) {
        ui(() -> {
            if (web != null && web.canGoBack()) web.goBack();
            call.resolve();
        });
    }

    @PluginMethod
    public void forward(final PluginCall call) {
        ui(() -> {
            if (web != null && web.canGoForward()) web.goForward();
            call.resolve();
        });
    }

    @PluginMethod
    public void reload(final PluginCall call) {
        ui(() -> {
            if (web != null) web.reload();
            call.resolve();
        });
    }

    @PluginMethod
    public void openDownloads(final PluginCall call) {
        try {
            Intent i = new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getActivity().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    private DownloadManager dm() {
        return (DownloadManager) getActivity().getSystemService(Context.DOWNLOAD_SERVICE);
    }

    private long idOf(PluginCall call) {
        Double d = call.getDouble("id");
        return d == null ? -1L : d.longValue();
    }

    @PluginMethod
    public void queryDownloads(final PluginCall call) {
        try {
            JSArray ids = call.getArray("ids");
            JSArray out = new JSArray();
            DownloadManager.Query q = new DownloadManager.Query();
            if (ids != null && ids.length() > 0) {
                long[] arr = new long[ids.length()];
                for (int i = 0; i < ids.length(); i++) arr[i] = ids.getLong(i);
                q.setFilterById(arr);
            }
            Cursor c = dm().query(q);
            if (c != null) {
                try {
                    while (c.moveToNext()) {
                        JSObject o = new JSObject();
                        o.put("id", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)));
                        o.put("status", c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)));
                        o.put("total", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)));
                        o.put("done", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)));
                        String title = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE));
                        o.put("title", title == null ? "" : title);
                        String uri = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_URI));
                        o.put("uri", uri == null ? "" : uri);
                        o.put("t", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP)));
                        o.put("reason", c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)));
                        out.put(o);
                    }
                } finally {
                    c.close();
                }
            }
            JSObject res = new JSObject();
            res.put("items", out);
            call.resolve(res);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void openFile(final PluginCall call) {
        try {
            long id = idOf(call);
            Uri uri = dm().getUriForDownloadedFile(id);
            String mime = dm().getMimeTypeForDownloadedFile(id);
            if (uri == null) {
                call.reject("File tidak ditemukan");
                return;
            }
            if ("application/vnd.android.package-archive".equals(mime)) {
                openDownloads(call);
                return;
            }
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, mime == null ? "*/*" : mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            getActivity().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void shareFile(final PluginCall call) {
        try {
            long id = idOf(call);
            Uri uri = dm().getUriForDownloadedFile(id);
            String mime = dm().getMimeTypeForDownloadedFile(id);
            if (uri == null) {
                call.reject("File tidak ditemukan");
                return;
            }
            Intent s = new Intent(Intent.ACTION_SEND);
            s.setType(mime == null ? "*/*" : mime);
            s.putExtra(Intent.EXTRA_STREAM, uri);
            s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent ch = Intent.createChooser(s, "Bagikan file");
            ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getActivity().startActivity(ch);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void removeDownload(final PluginCall call) {
        try {
            dm().remove(idOf(call));
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }
}
