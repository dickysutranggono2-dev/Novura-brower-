# Nevra Browser
HTML/CSS/JS murni + Capacitor. Tanpa bundler: plugin diakses via `window.Capacitor.Plugins`.

## Struktur
- `www/index.html`, `css/style.css` — UI
- `www/js/app.js` — state, tab, bookmark, riwayat, pengaturan, validasi URL
- `www/js/engine.js` — mesin browsing (native: InAppBrowser; web: iframe)
- `www/js/ads.js` — AdMob (ID TEST)
- `.github/workflows/build.yml` — build APK di cloud
- `assets/` — ikon (di-generate ke semua ukuran Android oleh workflow)

## Build APK tanpa Android Studio (GitHub Actions)
1. Buat repo GitHub (bisa private), push folder ini (`git init && git add . && git commit -m init && git push`).
2. Tab **Actions** → **Build APK** → Run workflow (otomatis juga tiap push ke `main`).
3. Setelah selesai, unduh artifact **nuvora-debug-apk** → `app-debug.apk` → install di HP.

## Preview cepat (Termux)
`cd www && python -m http.server 8080` lalu buka http://localhost:8080 (mode iframe: banyak situs memblokir iframe; di APK memakai WebView native).

## AdMob produksi
- Banner ID: ubah `ADMOB_BANNER_ID` di `www/js/ads.js`, hapus `isTesting:true`.
- App ID: simpan sebagai GitHub secret `ADMOB_APP_ID` (default: ID test Google).
- Jangan klik iklan sendiri saat produksi.

## Login di semua web (perbaikan 25 Nov 2026)

**Yang dibenerin di `native/android/NevraWebPlugin.java`:**
- WebView sekarang pakai User-Agent seperti Chrome mobile asli (penanda `; wv` dihapus), plus `databaseEnabled`, cache, `mixedContentMode` kompatibel, dan `JavaScriptCanOpenWindowsAutomatically=true` — dulu `false`, jadi popup login / OAuth / wallet yang pakai `window.open()` tidak pernah terbuka.
- Cookie pihak ketiga tetap nyala dan di-`flush()` tiap halaman selesai, supaya sesi login tersimpan.
- Popup login (`onCreateWindow`) sekarang dikasih setting yang sama (JS nyala, UA Chrome), dulu WebView sementaranya polos tanpa JS, jadi alamat popup yang pakai redirect JS tidak kebaca.
- Login Google / Microsoft / Apple / Facebook / GitHub / Discord / X / Telegram / Auth0 dilempar ke **Chrome Custom Tab** (Chrome asli), bukan WebView — provider itu memang memblokir login di WebView.
- Tambah `onShowFileChooser` (upload file / KYC), `onPermissionRequest` (kamera/mikrofon untuk verifikasi), dan izin geolokasi — banyak situs login yang butuh ini.

**Yang penting dipahami (bukan bug, batasan Android):**
- Sesi di Custom Tab (Chrome) **tidak pindah otomatis** ke WebView. Cookie Chrome dan cookie WebView beda tempat.
- Jadi alurnya: klik login di KieDex → login Google dibuka di Chrome → selesaikan sampai balik ke KieDex **di dalam Chrome itu** → jangan tutup dengan tombol X sebelum selesai.
- Kalau sudah login di Chrome, tekan tombol **globe 🌐 di address bar** (`openCurrentSiteInCustomTab`) untuk membuka situs yang sama di Chrome dalam keadaan sudah login. Itu yang dipakai di screenshot KieDex kemarin: dashboard-nya sudah login di Custom Tab, tapi WebView-nya memang belum login.
- Web biasa (tanpa Google login) tetap login di WebView seperti biasa.

## Catatan penting
- Plugin `@capgo/inappbrowser` dipakai untuk membuka WebView penuh; toolbar navigasi (back/forward/reload) disediakan plugin. Versi/opsi plugin bisa berubah — jika build error, cek dokumentasi plugin dan sesuaikan `engine.js`.
- Skema selain http/https ditolak; data hanya di `localStorage` perangkat, tanpa server.
- Sebelum rilis Play Store: wajib kebijakan privasi (AdMob memakai ID iklan) dan keystore rilis.
