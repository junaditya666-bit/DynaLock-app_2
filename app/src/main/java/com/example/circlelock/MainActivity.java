package com.example.circlelock;

import android.app.Activity;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.*;
import java.io.FileOutputStream;

public class MainActivity extends Activity {
    private ValueCallback<Uri[]> picker;
    private WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(this, "AndroidBridge");
        web.setWebChromeClient(new WebChromeClient() {
            // Tanpa ini tombol "Tambah wallpaper" tidak membuka galeri
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (picker != null) picker.onReceiveValue(null);
                picker = cb;
                startActivityForResult(params.createIntent(), 1);
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == 1 && picker != null) {
            picker.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
            picker = null;
        }
    }

    // Tombol Kembali: tutup layar uji atau dialog dulu, baru keluar aplikasi
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("tutupLapisan()", ditutup -> {
            if (!"true".equals(ditutup)) super.onBackPressed();
        });
    }

    private void save(String base64) throws Exception {
        try (FileOutputStream out = openFileOutput("wp.jpg", MODE_PRIVATE)) {
            out.write(Base64.decode(base64, Base64.DEFAULT));
        }
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putLong("v", System.currentTimeMillis()).apply();
    }

    // Dipanggil saat "Tambah wallpaper"
    @JavascriptInterface
    public boolean setWallpaper(String base64) {
        try {
            save(base64);
            WallpaperManager wm = WallpaperManager.getInstance(this);
            WallpaperInfo live = wm.getWallpaperInfo();
            // Kalau live wallpaper kita aktif, cukup ganti file agar efeknya tidak tertimpa
            if (live == null || !live.getPackageName().equals(getPackageName())) {
                byte[] d = Base64.decode(base64, Base64.DEFAULT);
                wm.setBitmap(BitmapFactory.decodeByteArray(d, 0, d.length), null, true,
                        WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // Tombol "Terapkan ke HP": simpan pengaturan lalu buka pemasang live wallpaper
    @JavascriptInterface
    public boolean apply(String base64, float x, float y, float size, float opacity, float blur, float fade, float zoom,
                         boolean lens, String circleCurve, String scaleCurve) {
        try {
            getSharedPreferences("cfg", MODE_PRIVATE).edit()
                    .putFloat("x", x).putFloat("y", y).putFloat("size", size)
                    .putFloat("op", opacity).putFloat("blur", blur)
                    .putFloat("fade", fade).putFloat("zoom", zoom)
                    .putBoolean("lens", lens).putString("cr", circleCurve).putString("cs", scaleCurve).apply();
            save(base64);
            try {
                startActivity(new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                        .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                                new ComponentName(this, CircleWallpaper.class)));
            } catch (Exception e) {
                startActivity(new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
