package com.playwtw.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * يلتقط الشاشة (صور JPEG ~10 في الثانية، أكبر ضلع 1280) وصوت التطبيقات (PCM أحادي 24kHz، أندرويد 10+)
 * ويرسلهم للسيرفر بنفس صيغة الآيفون: صورة JPEG كاملة، أو بايت 'A' ثم صوت PCM.
 */
public class ScreenShareService extends Service {
    private static final String CHANNEL = "screen_share";
    private static final int NOTE_ID = 4301;
    private static final String ACTION_STOP = "com.playwtw.app.STOP_SHARE";
    private static final int MAX_SIDE = 1280;
    private static final int QUALITY = 50;
    private static final long MIN_INTERVAL_MS = 100;
    private static final int RATE = 24000;
    private static final int CHUNK = 4800; // ~100ms

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private OkHttpClient http;
    private WebSocket socket;
    private AudioRecord audio;
    private volatile boolean running;
    private volatile boolean connected;
    private long lastSent;

    @Nullable @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        if (intent == null || running) return START_NOT_STICKY;
        showNotification();
        int code = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        String url = intent.getStringExtra("url");
        String token = intent.getStringExtra("token");
        if (data == null || url == null || token == null) { stopSelf(); return START_NOT_STICKY; }
        running = true;
        thread = new HandlerThread("screen-share");
        thread.start();
        handler = new Handler(thread.getLooper());
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) { stopSelf(); return START_NOT_STICKY; }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, handler);
        connect(url, token);
        return START_NOT_STICKY;
    }

    private void showNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "بث الشاشة", NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, ScreenShareService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("PLAY WTW")
            .setContentText("شاشتك مبثوثة الحين")
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "وقّف البث", stopPi)
            .build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(NOTE_ID, n);
    }

    private void connect(String url, String token) {
        Uri u = Uri.parse(url).buildUpon().appendQueryParameter("token", token).build();
        http = new OkHttpClient();
        socket = http.newWebSocket(new Request.Builder().url(u.toString()).build(), new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response r) { connected = true; handler.post(ScreenShareService.this::startCapture); }
            @Override public void onClosed(WebSocket ws, int code, String reason) { stopSelf(); }
            @Override public void onFailure(WebSocket ws, Throwable t, Response r) { stopSelf(); }
        });
    }

    @SuppressLint("MissingPermission")
    private void startCapture() {
        if (!running || projection == null) return;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float scale = Math.min(1f, (float) MAX_SIDE / Math.max(dm.widthPixels, dm.heightPixels));
        final int w = Math.max(2, Math.round(dm.widthPixels * scale) & ~1);
        final int h = Math.max(2, Math.round(dm.heightPixels * scale) & ~1);
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(r -> onImage(r, w, h), handler);
        display = projection.createVirtualDisplay("play-wtw-share", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
        if (Build.VERSION.SDK_INT >= 29) startAudio();
    }

    private void onImage(ImageReader r, int w, int h) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            long now = System.currentTimeMillis();
            if (!connected || now - lastSent < MIN_INTERVAL_MS) return;
            lastSent = now;
            Image.Plane p = img.getPlanes()[0];
            ByteBuffer buf = p.getBuffer();
            int pixelStride = p.getPixelStride(), rowStride = p.getRowStride();
            Bitmap bmp = Bitmap.createBitmap(w + (rowStride - pixelStride * w) / pixelStride, h, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(buf);
            Bitmap crop = bmp.getWidth() == w ? bmp : Bitmap.createBitmap(bmp, 0, 0, w, h);
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            crop.compress(Bitmap.CompressFormat.JPEG, QUALITY, out);
            if (crop != bmp) crop.recycle();
            bmp.recycle();
            WebSocket ws = socket;
            // لو الاتصال مزدحم نتخطى الصورة بدل ما نكدّس
            if (ws != null && ws.queueSize() < 512 * 1024) ws.send(ByteString.of(out.toByteArray()));
        } catch (Throwable ignored) {
        } finally {
            if (img != null) img.close();
        }
    }

    /** صوت التطبيقات الثانية (ألعاب، يوتيوب...). المايك ما ندخله هنا لأنه يروح من الروم الصوتي. */
    @SuppressLint("MissingPermission")
    private void startAudio() {
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
            AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            audio = new AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(Math.max(min, CHUNK * 4))
                .setAudioPlaybackCaptureConfig(cfg).build();
            audio.startRecording();
        } catch (Throwable t) { audio = null; return; } // ما أعطى إذن المايك أو الجوال ما يدعم: يكمل بدون صوت
        final AudioRecord rec = audio;
        new Thread(() -> {
            byte[] pkt = new byte[CHUNK + 1];
            pkt[0] = 0x41;
            while (running && rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                int got = 0;
                while (got < CHUNK && running) {
                    int n = rec.read(pkt, 1 + got, CHUNK - got);
                    if (n <= 0) break;
                    got += n;
                }
                if (got == CHUNK) {
                    WebSocket ws = socket;
                    if (ws != null && ws.queueSize() < 512 * 1024) ws.send(ByteString.of(pkt, 0, pkt.length));
                } else if (got <= 0) break;
            }
        }, "screen-share-audio").start();
    }

    @Override
    public void onDestroy() {
        running = false;
        connected = false;
        try { if (audio != null) { audio.stop(); audio.release(); } } catch (Throwable ignored) { }
        try { if (socket != null) socket.close(1000, "stopped"); } catch (Throwable ignored) { }
        try { if (display != null) display.release(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        try { if (projection != null) projection.stop(); } catch (Throwable ignored) { }
        try { if (http != null) http.dispatcher().executorService().shutdown(); } catch (Throwable ignored) { }
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }
}
