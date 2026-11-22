package app.theanine;

import android.Manifest;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {

    private static final String CHANNEL_ID = "theanine_media";
    private static final int NOTIFY_ID = 0x74686561;
    private static final long WATCHDOG_MS = 45_000L;

    private static final Object audioLock = new Object();
    private static final Set<Method> hookedMethods = ConcurrentHashMap.newKeySet();

    private static Context appContext;
    private static Handler mainHandler;
    private static volatile AudioTrack track;
    private static MediaSession session;
    private static PowerManager.WakeLock wakeLock;
    private static View overlay;
    private static volatile boolean paused;
    private static boolean initialized;

    private static final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!paused) {
                ensureAlive();
            }
            if (mainHandler != null) {
                mainHandler.postDelayed(this, WATCHDOG_MS);
            }
        }
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!lpparam.packageName.equals(lpparam.processName)) {
            return;
        }

        hookServices();

        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (initialized) {
                    return;
                }
                initialized = true;

                Application app = (Application) param.thisObject;
                appContext = app;
                mainHandler = new Handler(Looper.getMainLooper());

                hookTrimMemory(app);
                acquireWakeLock(app);
                attachOverlay(app);
                startMedia(app);
                new Thread(Hook::startLoop, "theanine-audio").start();
                mainHandler.postDelayed(watchdog, WATCHDOG_MS);
            }
        });
    }

    private static void hookServices() {
        XposedHelpers.findAndHookMethod(Service.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Method m = findMethod(
                        param.thisObject.getClass(),
                        "onStartCommand",
                        Intent.class,
                        int.class,
                        int.class
                );
                if (m == null || !hookedMethods.add(m)) {
                    return;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        Object res = p.getResult();
                        if (res instanceof Integer && (Integer) res == Service.START_NOT_STICKY) {
                            p.setResult(Service.START_STICKY);
                        }
                    }
                });
            }
        });
    }

    private static void hookTrimMemory(Application app) {
        Method m = findMethod(app.getClass(), "onTrimMemory", int.class);
        if (m == null || !hookedMethods.add(m)) {
            return;
        }
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                int level = (Integer) param.args[0];
                if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                    param.setResult(null);
                }
            }
        });
    }

    private static void startMedia(Context context) {
        try {
            CharSequence label = context.getPackageManager()
                    .getApplicationLabel(context.getApplicationInfo());
            String title = label != null ? label.toString() : context.getPackageName();

            session = new MediaSession(context, "theanine");
            session.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    paused = false;
                    AudioTrack t = track;
                    boolean resumed = false;
                    if (t != null && t.getState() == AudioTrack.STATE_INITIALIZED) {
                        try {
                            t.play();
                            resumed = t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING;
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!resumed) {
                        new Thread(Hook::startLoop, "theanine-audio").start();
                    }
                    if (appContext != null) {
                        acquireWakeLock(appContext);
                        attachOverlay(appContext);
                    }
                    if (session != null && !session.isActive()) {
                        session.setActive(true);
                    }
                    setSessionState(PlaybackState.STATE_PLAYING);
                }

                @Override
                public void onPause() {
                    paused = true;
                    AudioTrack t = track;
                    if (t != null && t.getState() == AudioTrack.STATE_INITIALIZED) {
                        try {
                            t.pause();
                        } catch (Throwable ignored) {
                        }
                    }
                    releaseWakeLock();
                    detachOverlay();
                    setSessionState(PlaybackState.STATE_PAUSED);
                }
            }, mainHandler);

            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Theanine")
                    .build());

            setSessionState(PlaybackState.STATE_PLAYING);
            session.setActive(true);

            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) {
                return;
            }

            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Theanine",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);

            Notification notification = new Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle(title)
                    .setContentText("Keep alive")
                    .setOngoing(true)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setStyle(new Notification.MediaStyle()
                            .setMediaSession(session.getSessionToken()))
                    .build();

            nm.notify(NOTIFY_ID, notification);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static void setSessionState(int state) {
        if (session == null) {
            return;
        }
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(state, 0L, 1.0f)
                .build());
    }

    private static void startLoop() {
        synchronized (audioLock) {
            if (paused) {
                return;
            }
            try {
                if (track != null) {
                    try {
                        track.release();
                    } catch (Throwable ignored) {
                    }
                    track = null;
                }

                int rate = 8000;
                int minBuf = AudioTrack.getMinBufferSize(
                        rate,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                );
                int size = Math.max(minBuf, rate * 2);
                if (size % 2 != 0) {
                    size++;
                }

                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();

                AudioFormat format = new AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build();

                AudioTrack t = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(size)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();

                byte[] pcm = new byte[size];
                pcm[0] = 1;
                t.write(pcm, 0, pcm.length);
                t.setLoopPoints(0, size / 2, -1);
                t.setVolume(0.001f);
                t.play();
                track = t;
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
        }
    }

    private static void ensureAlive() {
        AudioTrack t = track;
        if (t == null
                || t.getState() != AudioTrack.STATE_INITIALIZED
                || t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
            new Thread(Hook::startLoop, "theanine-audio").start();
        }
        if (session != null && !session.isActive()) {
            try {
                session.setActive(true);
                setSessionState(PlaybackState.STATE_PLAYING);
            } catch (Throwable ignored) {
            }
        }
        if (appContext != null) {
            acquireWakeLock(appContext);
            attachOverlay(appContext);
        }
    }

    private static void acquireWakeLock(Context context) {
        if (context.checkSelfPermission(Manifest.permission.WAKE_LOCK)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            if (wakeLock == null) {
                PowerManager pm = context.getSystemService(PowerManager.class);
                if (pm == null) {
                    return;
                }
                wakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        context.getPackageName() + ":theanine"
                );
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void attachOverlay(Context context) {
        if (overlay != null || !Settings.canDrawOverlays(context)) {
            return;
        }
        try {
            WindowManager wm = context.getSystemService(WindowManager.class);
            if (wm == null) {
                return;
            }
            View view = new View(context);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
            );
            lp.gravity = Gravity.TOP | Gravity.START;
            wm.addView(view, lp);
            overlay = view;
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static void detachOverlay() {
        View v = overlay;
        Context ctx = appContext;
        overlay = null;
        if (v == null || ctx == null) {
            return;
        }
        try {
            WindowManager wm = ctx.getSystemService(WindowManager.class);
            if (wm != null) {
                wm.removeView(v);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... types) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, types);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }
}