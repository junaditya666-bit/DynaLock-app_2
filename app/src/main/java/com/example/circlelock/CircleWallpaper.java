package com.example.circlelock;

import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.content.*;
import android.graphics.*;
import android.service.wallpaper.WallpaperService;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.SurfaceHolder;
import android.view.animation.LinearInterpolator;
import java.util.Arrays;

/** Circle animation sebagai live wallpaper: terkunci = lingkaran + blur, dibuka = membesar. */
public class CircleWallpaper extends WallpaperService {
    @Override
    public Engine onCreateEngine() { return new CircleEngine(); }

    // Format kurva: "mode,x1,y1,x2,y2,puncakX,puncakY" (mode b = bezier, e = elastis)
    private static final String DEF = "b,0,0,0.58,1,0.3,1.25";

    private static float[] parse(String text) {
        String[] a = text.split(",");
        float[] c = new float[7];
        c[0] = a[0].equals("e") ? 1 : 0;
        for (int i = 1; i < 7; i++) c[i] = Float.parseFloat(a[i]);
        return c;
    }

    // Rumusnya sama persis dengan ease() di index.html
    private static float ease(float[] c, float x) {
        if (x <= 0) return 0;
        if (x >= 1) return 1;
        if (c[0] == 1) {
            double hx = c[5], d = -Math.log(c[6] - 1) / hx, f = Math.PI / hx;
            return (float) (1 - Math.exp(-d * x) * Math.cos(f * x) + x * Math.exp(-d) * Math.cos(f));
        }
        float a = 0, b = 1, t = 0;
        for (int i = 0; i < 24; i++) {
            t = (a + b) / 2;
            if (bez(t, c[1], c[3]) < x) a = t; else b = t;
        }
        return bez(t, c[2], c[4]);
    }

    private static float bez(float t, float p1, float p2) {
        float u = 1 - t;
        return 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t;
    }

    private class CircleEngine extends Engine {
        private final Paint smooth = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private float[] curveR = parse(DEF), curveS = parse(DEF);
        private boolean lens;
        private final Matrix crop = new Matrix();
        private boolean pending = true; // efek "layar menyala" belum diputar
        private float soft, zoom, goal;
        private Bitmap photo, frost;
        private ValueAnimator anim;
        private float x, y, size, op, pr, ps; // progres lingkaran & skala: 0 = terkunci, 1 = terbuka
        private int w, h, tint;
        private long version = -1;

        private final Handler handler = new Handler(Looper.getMainLooper());
        private KeyguardManager keyguard;
        private DisplayManager displays;
        private boolean lastOn;

        // Cadangan: jalankan walau layar belum dilaporkan menyala
        private final Runnable lockLater = this::startLock;

        // Selama layar kunci tampil, cek terus supaya buka kunci langsung ketahuan
        // (USER_PRESENT sering terlambat sekitar 1 detik)
        private final Runnable watch = new Runnable() {
            @Override
            public void run() {
                if (keyguard.isKeyguardLocked()) handler.postDelayed(this, 30);
                else unlock();
            }
        };

        // Status layar langsung dari sistem, lebih cepat daripada broadcast SCREEN_ON
        private final DisplayManager.DisplayListener screen = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayRemoved(int id) {}
            @Override
            public void onDisplayChanged(int id) {
                if (id != Display.DEFAULT_DISPLAY) return;
                boolean on = screenOn();
                if (on == lastOn) return; // abaikan perubahan kecerahan / refresh rate
                lastOn = on;
                if (on) wake(); else sleep();
            }
        };

        // Broadcast tetap dipakai sebagai cadangan; yang datang terlambat diabaikan
        private final BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                String a = i.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(a)) { if (!screenOn()) sleep(); }
                else if (Intent.ACTION_SCREEN_ON.equals(a)) wake();
                else unlock();
            }
        };

        @Override
        public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            keyguard = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            displays = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            lastOn = screenOn();
            displays.registerDisplayListener(screen, handler);
            IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(receiver, f);
        }

        @Override
        public void onDestroy() {
            stop();
            handler.removeCallbacksAndMessages(null);
            displays.unregisterDisplayListener(screen);
            unregisterReceiver(receiver);
            super.onDestroy();
        }

        // Perintah langsung dari System UI ke wallpaper: paling cepat sampai
        @Override
        public Bundle onCommand(String action, int px, int py, int pz, Bundle extras, boolean result) {
            if ("android.wallpaper.wakingup".equals(action)) wake();
            else if ("android.wallpaper.keyguardgoingaway".equals(action)) unlock(); // Android 14+
            return super.onCommand(action, px, py, pz, extras, result);
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (width != w || height != h) version = -1; // blur dihitung ulang hanya bila ukuran berubah
            w = width;
            h = height;
            load();
            if (isVisible()) onVisibilityChanged(true); else draw();
        }

        @Override
        public void onSurfaceRedrawNeeded(SurfaceHolder holder) { draw(); }

        @Override
        public void onVisibilityChanged(boolean visible) {
            if (!visible || w == 0) return;
            load();
            if (isPreview()) { stop(); pr = ps = 0; draw(); }
            else if (!keyguard.isKeyguardLocked()) unlock();
            else if (pending) wake();
            else { draw(); watchLock(); }
        }

        private void stop() { if (anim != null) anim.cancel(); }

        private boolean screenOn() {
            Display d = displays.getDisplay(Display.DEFAULT_DISPLAY);
            return d != null && d.getState() == Display.STATE_ON;
        }

        private void watchLock() {
            handler.removeCallbacks(watch);
            handler.postDelayed(watch, 30);
        }

        // Layar mati: langsung siapkan frame awal (normal) untuk penyalaan berikutnya
        private void sleep() {
            handler.removeCallbacks(watch);
            handler.removeCallbacks(lockLater);
            pending = true;
            stop();
            pr = ps = 1;
            draw();
        }

        private void wake() {
            if (!pending || w == 0 || isPreview() || !keyguard.isKeyguardLocked()) return;
            handler.removeCallbacks(lockLater);
            if (screenOn()) startLock(); else handler.postDelayed(lockLater, 400);
        }

        // Layar menyala: dari ukuran normal (p=1) menyusut ke ukuran layar kunci (p=0), tanpa jeda
        private void startLock() {
            if (!pending || !keyguard.isKeyguardLocked()) return;
            pending = false;
            load();
            stop();
            pr = ps = 1;
            draw();
            animateTo(0);
            watchLock();
        }

        private void unlock() {
            handler.removeCallbacks(watch);
            handler.removeCallbacks(lockLater);
            pending = false;
            animateTo(1);
        }

        private void animateTo(float to) {
            if (anim != null && anim.isStarted() && goal == to) return;
            stop();
            goal = to;
            if (pr == to && ps == to) { draw(); return; }
            final float r0 = pr, s0 = ps;
            anim = ValueAnimator.ofFloat(0, 1);
            anim.setDuration(800);
            anim.setInterpolator(new LinearInterpolator());
            anim.addUpdateListener(a -> {
                float k = (Float) a.getAnimatedValue();
                pr = r0 + (to - r0) * ease(curveR, k);
                ps = s0 + (to - s0) * ease(curveS, k);
                draw();
            });
            anim.start();
        }

        private void load() {
            SharedPreferences s = getSharedPreferences("cfg", MODE_PRIVATE);
            long v = s.getLong("v", 0);
            if (v == version || w == 0) return;
            version = v;
            x = s.getFloat("x", .5f);
            y = s.getFloat("y", .22f);
            size = s.getFloat("size", .34f);
            op = s.getFloat("op", .3f);
            soft = s.getFloat("fade", .5f);
            zoom = s.getFloat("zoom", 1.2f);
            lens = s.getBoolean("lens", false);
            curveR = parse(s.getString("cr", DEF));
            curveS = parse(s.getString("cs", DEF));
            Bitmap src = BitmapFactory.decodeFile(getFileStreamPath("wp.jpg").getPath());
            if (src == null) {
                src = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
                src.eraseColor(0xFF4A3B7C);
            }
            photo = src;
            Bitmap sharp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            float k = Math.max((float) w / src.getWidth(), (float) h / src.getHeight());
            crop.setScale(k, k);
            crop.postTranslate((w - src.getWidth() * k) / 2, (h - src.getHeight() * k) / 2);
            new Canvas(sharp).drawBitmap(src, crop, smooth);
            frost = blur(sharp, s.getFloat("blur", 48));
        }

        // Perkecil lalu box blur 3x; hanya dihitung saat pengaturan berubah
        private Bitmap blur(Bitmap src, float radius) {
            float s = Math.max(1, Math.min(8, radius / 4));
            int bw = Math.round(w / s), bh = Math.round(h / s), r = Math.round(radius / s);
            Bitmap out = Bitmap.createScaledBitmap(src, bw, bh, true).copy(Bitmap.Config.ARGB_8888, true);
            int[] a = new int[bw * bh], b = new int[bw * bh];
            out.getPixels(a, 0, bw, 0, 0, bw, bh);
            if (lens && r > 0) disc(a, b, bw, bh, Math.round(r * 1.6f));
            else for (int i = 0; i < 3 && r > 0; i++) {
                pass(a, b, bw, bh, r);
                pass(b, a, bh, bw, r);
            }
            long red = 0, green = 0, blue = 0;
            for (int c : a) { red += Color.red(c); green += Color.green(c); blue += Color.blue(c); }
            tint = Color.rgb((int) (red / a.length), (int) (green / a.length), (int) (blue / a.length));
            out.setPixels(a, 0, bw, 0, 0, bw, bh);
            return out;
        }

        // Blur satu arah, hasil ditulis terbalik sumbu (dipanggil dua kali = dua arah)
        private void pass(int[] in, int[] out, int w, int h, int r) {
            int n = 2 * r + 1;
            for (int y = 0; y < h; y++) {
                int red = 0, green = 0, blue = 0;
                for (int i = -r; i <= r; i++) {
                    int c = in[y * w + Math.max(0, Math.min(w - 1, i))];
                    red += Color.red(c); green += Color.green(c); blue += Color.blue(c);
                }
                for (int x = 0; x < w; x++) {
                    out[x * h + y] = Color.rgb(red / n, green / n, blue / n);
                    int add = in[y * w + Math.min(w - 1, x + r + 1)];
                    int sub = in[y * w + Math.max(0, x - r)];
                    red += Color.red(add) - Color.red(sub);
                    green += Color.green(add) - Color.green(sub);
                    blue += Color.blue(add) - Color.blue(sub);
                }
            }
        }

        // Blur lensa (bokeh): rata-rata area cakram, bagian terang dibuat lebih mekar
        private void disc(int[] in, int[] out, int w, int h, int r) {
            int[] span = new int[2 * r + 1];
            int n = 0;
            for (int i = -r; i <= r; i++) {
                span[i + r] = (int) Math.round(Math.sqrt(r * r - i * i));
                n += 2 * span[i + r] + 1;
            }
            Arrays.fill(out, 0xFF000000);
            long[] sum = new long[(w + 1) * h];
            for (int shift = 16; shift >= 0; shift -= 8) {
                for (int y = 0; y < h; y++)
                    for (int x = 0; x < w; x++) {
                        long v = (in[y * w + x] >> shift) & 255;
                        sum[y * (w + 1) + x + 1] = sum[y * (w + 1) + x] + v * v * v;
                    }
                for (int y = 0; y < h; y++)
                    for (int x = 0; x < w; x++) {
                        long total = 0;
                        for (int i = -r; i <= r; i++) {
                            int o = Math.max(0, Math.min(h - 1, y + i)) * (w + 1);
                            int a = x - span[i + r], b = x + span[i + r] + 1;
                            total += sum[o + Math.min(w, b)] - sum[o + Math.max(0, a)];
                            if (a < 0) total -= a * (sum[o + 1] - sum[o]);
                            if (b > w) total += (b - w) * (sum[o + w] - sum[o + w - 1]);
                        }
                        out[y * w + x] |= (int) Math.round(Math.cbrt((double) total / n)) << shift;
                    }
            }
            System.arraycopy(out, 0, in, 0, in.length);
        }

        private void draw() {
            SurfaceHolder holder = getSurfaceHolder();
            if (photo == null || !holder.getSurface().isValid()) return;
            Canvas c = holder.lockHardwareCanvas();
            if (c == null) return;
            try {
                float cx = x * w, cy = y * h, f = Math.max(1, w * .2f * soft);
                float full = (float) Math.hypot(Math.max(x, 1 - x) * w, Math.max(y, 1 - y) * h) + f;
                float radius = Math.max(1, pr < 0 ? size * w * Math.max(.05f, 1 + pr) : size * w + (full - size * w) * pr);
                float s = Math.max(1, zoom + (1 - zoom) * ps); // skala wallpaper: zoom saat terkunci, 1 saat terbuka
                float dx = w * (s - 1) / 2, dy = h * (s - 1) / 2;
                c.drawBitmap(frost, null, new RectF(-dx, -dy, w + dx, h + dy), smooth);
                c.drawColor((tint & 0x00FFFFFF) | ((int) (op * 255) << 24));
                Shader fade = new RadialGradient(cx, cy, radius + f,
                        new int[]{Color.BLACK, Color.BLACK, Color.TRANSPARENT},
                        new float[]{0, Math.max(0, (radius - f) / (radius + f)), 1},
                        Shader.TileMode.CLAMP);
                Shader image = new BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                Matrix m = new Matrix(crop);
                m.postScale(s, s, w / 2f, h / 2f);
                image.setLocalMatrix(m);
                circle.setShader(new ComposeShader(image, fade, PorterDuff.Mode.DST_IN));
                c.drawCircle(cx, cy, radius + f, circle);
            } finally {
                holder.unlockCanvasAndPost(c);
            }
        }
    }
}
