package org.codeberg.kitb.theanine;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentCallbacks2;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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
    private static final long FGS_START_TIMEOUT_MS = 5_000L;

    private static final String EXTRA_KEEP_ALIVE = "org.codeberg.kitb.theanine.keep_alive";
    private static final String EXTRA_FGS_TYPE = "org.codeberg.kitb.theanine.fgs_type";

    private static final int FGS_DATA_SYNC = 1;
    private static final int FGS_MEDIA_PLAYBACK = 2;
    private static final int FGS_REMOTE_MESSAGING = 512;
    private static final int FGS_SYSTEM_EXEMPTED = 1024;
    private static final int FGS_SPECIAL_USE = 1073741824;

    private static final Object audioLock = new Object();
    private static final Set<Method> hookedMethods = ConcurrentHashMap.newKeySet();
    private static final List<ServiceCandidate> candidates = new ArrayList<>();

    private static Context appContext;
    private static Handler mainHandler;
    private static volatile AudioTrack track;
    private static MediaSession session;
    private static PowerManager.WakeLock wakeLock;
    private static View overlay;
    private static WindowManager overlayWm;
    private static volatile Service activeFgs;
    private static volatile int activeFgsType;
    private static volatile int candidateIndex;
    private static volatile long fgsStartTime;
    private static volatile boolean releasingFgs;
    private static volatile int resumedCount;
    private static volatile boolean paused;
    private static boolean initialized;
    private static String appTitle;
    private static String toggleAction;
    private static Notification currentNotification;

    private static final class ServiceCandidate implements Comparable<ServiceCandidate> {
        final String className;
        final int fgsType;
        final int priority;

        ServiceCandidate(String className, int fgsType, int priority) {
            this.className = className;
            this.fgsType = fgsType;
            this.priority = priority;
        }

        @Override
        public int compareTo(ServiceCandidate o) {
            return Integer.compare(o.priority, priority);
        }
    }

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
        hookActivities();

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
                toggleAction = app.getPackageName() + ".theanine.TOGGLE";

                hookTrimMemory(app);
                collectCandidates(app);
                registerToggleReceiver(app);
                startMedia(app);
                acquireWakeLock(app);
                attachOverlay(app);
                new Thread(Hook::startLoop, "theanine-audio").start();
                mainHandler.postDelayed(watchdog, WATCHDOG_MS);
            }
        });
    }

    private static void hookActivities() {
        XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                resumedCount++;
                if (!paused && appContext != null) {
                    if (activeFgs == null) {
                        startForegroundKeepAlive(appContext, false);
                    }
                    acquireWakeLock(appContext);
                    attachOverlay(appContext);
                }
            }
        });

        XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (resumedCount > 0) {
                    resumedCount--;
                }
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
                    protected void beforeHookedMethod(MethodHookParam p) {
                        Intent intent = (Intent) p.args[0];
                        Service s = (Service) p.thisObject;
                        if (intent != null && intent.getBooleanExtra(EXTRA_KEEP_ALIVE, false)) {
                            int fgsType = intent.getIntExtra(EXTRA_FGS_TYPE, 0);
                            if (promoteToForeground(s, fgsType)) {
                                activeFgs = s;
                                activeFgsType = fgsType;
                                fgsStartTime = 0L;
                                p.setResult(Service.START_STICKY);
                            } else {
                                fgsStartTime = 0L;
                                candidateIndex++;
                                releasingFgs = true;
                                try {
                                    s.stopSelf();
                                } catch (Throwable ignored) {
                                } finally {
                                    releasingFgs = false;
                                }
                                if (appContext != null && mainHandler != null && candidateIndex < candidates.size()) {
                                    mainHandler.post(() -> {
                                        if (!paused && activeFgs == null && resumedCount > 0) {
                                            startForegroundKeepAlive(appContext, false);
                                        }
                                    });
                                }
                                p.setResult(Service.START_NOT_STICKY);
                            }
                            return;
                        }
                        if (intent == null && !paused && activeFgs == null) {
                            ServiceCandidate c = findCandidateByName(s.getClass().getName());
                            if (c != null && promoteToForeground(s, c.fgsType)) {
                                activeFgs = s;
                                activeFgsType = c.fgsType;
                                fgsStartTime = 0L;
                                p.setResult(Service.START_STICKY);
                            }
                        }
                    }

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

        XposedHelpers.findAndHookMethod(Service.class, "stopSelf", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!paused && !releasingFgs && param.thisObject == activeFgs) {
                    param.setResult(null);
                }
            }
        });

        XposedHelpers.findAndHookMethod(Service.class, "stopSelf", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!paused && !releasingFgs && param.thisObject == activeFgs) {
                    param.setResult(null);
                }
            }
        });

        XposedHelpers.findAndHookMethod(Service.class, "stopSelfResult", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!paused && !releasingFgs && param.thisObject == activeFgs) {
                    param.setResult(false);
                }
            }
        });

        XC_MethodHook stopForegroundHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!paused && !releasingFgs && param.thisObject == activeFgs) {
                    param.setResult(null);
                    Service s = activeFgs;
                    if (s != null && mainHandler != null) {
                        mainHandler.post(() -> {
                            if (!paused && activeFgs == s) {
                                promoteToForeground(s, activeFgsType);
                            }
                        });
                    }
                }
            }
        };

        XposedHelpers.findAndHookMethod(Service.class, "stopForeground", boolean.class, stopForegroundHook);
        XposedHelpers.findAndHookMethod(Service.class, "stopForeground", int.class, stopForegroundHook);

        XposedHelpers.findAndHookMethod(Service.class, "onDestroy", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.thisObject == activeFgs) {
                    activeFgs = null;
                    fgsStartTime = 0L;
                }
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

    private static void collectCandidates(Context context) {
        candidates.clear();
        candidateIndex = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                && !hasPermission(context, "android.permission.FOREGROUND_SERVICE")) {
            return;
        }
        try {
            String pkg = context.getPackageName();
            PackageManager pm = context.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SERVICES);
            if (pi == null || pi.services == null) {
                return;
            }
            boolean strictType = Build.VERSION.SDK_INT >= 34
                    && context.getApplicationInfo().targetSdkVersion >= 34;

            for (ServiceInfo si : pi.services) {
                if (!isServiceEligible(pm, pkg, si)) {
                    continue;
                }
                ServiceCandidate c = evaluateCandidate(context, si, strictType);
                if (c != null) {
                    candidates.add(c);
                }
            }
            Collections.sort(candidates);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static boolean isServiceEligible(PackageManager pm, String pkg, ServiceInfo si) {
        if (si == null || si.name == null || si.permission != null) {
            return false;
        }
        if ((si.flags & ServiceInfo.FLAG_ISOLATED_PROCESS) != 0
                || (si.flags & ServiceInfo.FLAG_EXTERNAL_SERVICE) != 0) {
            return false;
        }
        if (si.processName != null && !si.processName.equals(pkg)) {
            return false;
        }
        int state = pm.getComponentEnabledSetting(new ComponentName(pkg, si.name));
        if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER) {
            return false;
        }
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || si.enabled;
    }

    private static ServiceCandidate evaluateCandidate(Context ctx, ServiceInfo si, boolean strictType) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int types = si.getForegroundServiceType();
            if ((types & FGS_MEDIA_PLAYBACK) != 0
                    && (!strictType || hasPermission(ctx, "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"))) {
                return new ServiceCandidate(si.name, FGS_MEDIA_PLAYBACK, 100);
            }
            if ((types & FGS_SPECIAL_USE) != 0
                    && (!strictType || hasPermission(ctx, "android.permission.FOREGROUND_SERVICE_SPECIAL_USE"))) {
                return new ServiceCandidate(si.name, FGS_SPECIAL_USE, 80);
            }
            if ((types & FGS_REMOTE_MESSAGING) != 0
                    && (!strictType || hasPermission(ctx, "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING"))) {
                return new ServiceCandidate(si.name, FGS_REMOTE_MESSAGING, 70);
            }
            if ((types & FGS_SYSTEM_EXEMPTED) != 0
                    && (!strictType || hasPermission(ctx, "android.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED"))) {
                return new ServiceCandidate(si.name, FGS_SYSTEM_EXEMPTED, 60);
            }
            if ((types & FGS_DATA_SYNC) != 0
                    && (!strictType || hasPermission(ctx, "android.permission.FOREGROUND_SERVICE_DATA_SYNC"))) {
                return new ServiceCandidate(si.name, FGS_DATA_SYNC, 50);
            }
            if (!strictType && types == 0) {
                return new ServiceCandidate(si.name, 0, 10);
            }
            return null;
        }
        return new ServiceCandidate(si.name, 0, 10);
    }

    private static ServiceCandidate findCandidateByName(String className) {
        for (ServiceCandidate c : candidates) {
            if (c.className.equals(className)) {
                return c;
            }
        }
        return null;
    }

    private static void startForegroundKeepAlive(Context context, boolean fromBackground) {
        if (candidates.isEmpty() || activeFgs != null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (fgsStartTime != 0L) {
            if (now - fgsStartTime < FGS_START_TIMEOUT_MS) {
                return;
            }
            candidateIndex++;
            fgsStartTime = 0L;
        }
        if (candidateIndex >= candidates.size()) {
            return;
        }

        ServiceCandidate c = candidates.get(candidateIndex);
        Intent intent = new Intent();
        intent.setClassName(context.getPackageName(), c.className);
        intent.putExtra(EXTRA_KEEP_ALIVE, true);
        intent.putExtra(EXTRA_FGS_TYPE, c.fgsType);

        fgsStartTime = now;
        try {
            if (fromBackground) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable t) {
            fgsStartTime = 0L;
            if (!fromBackground) {
                candidateIndex++;
                if (candidateIndex < candidates.size()) {
                    startForegroundKeepAlive(context, false);
                }
            }
        }
    }

    private static boolean promoteToForeground(Service service, int fgsType) {
        Notification notification = currentNotification;
        if (service == null || notification == null) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && fgsType != 0) {
                service.startForeground(NOTIFY_ID, notification, fgsType);
            } else {
                service.startForeground(NOTIFY_ID, notification);
            }
            return true;
        } catch (Throwable t) {
            XposedBridge.log(t);
            return false;
        }
    }

    private static void stopForegroundKeepAlive() {
        Service s = activeFgs;
        activeFgs = null;
        fgsStartTime = 0L;
        if (s == null) {
            return;
        }
        releasingFgs = true;
        try {
            s.stopForeground(Service.STOP_FOREGROUND_DETACH);
            s.stopSelf();
        } catch (Throwable ignored) {
        } finally {
            releasingFgs = false;
        }
    }

    private static void registerToggleReceiver(Context context) {
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (paused) {
                        resumeKeepAlive();
                    } else {
                        pauseKeepAlive();
                    }
                }
            };
            IntentFilter filter = new IntentFilter(toggleAction);
            if (Build.VERSION.SDK_INT >= 33) {
                XposedHelpers.callMethod(
                        context,
                        "registerReceiver",
                        new Class<?>[]{BroadcastReceiver.class, IntentFilter.class, int.class},
                        receiver,
                        filter,
                        4
                );
            } else {
                context.registerReceiver(receiver, filter);
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static void startMedia(Context context) {
        try {
            CharSequence label = context.getPackageManager()
                    .getApplicationLabel(context.getApplicationInfo());
            appTitle = label != null ? label.toString() : context.getPackageName();

            session = new MediaSession(context, "theanine");
            session.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    resumeKeepAlive();
                }

                @Override
                public void onPause() {
                    pauseKeepAlive();
                }

                @Override
                public void onStop() {
                    pauseKeepAlive();
                }
            }, mainHandler);

            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, appTitle)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Theanine")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, -1L)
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
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(channel);

            updateNotification(context, false);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static void updateNotification(Context context, boolean isPaused) {
        try {
            Intent toggleIntent = new Intent(toggleAction).setPackage(context.getPackageName());
            PendingIntent togglePi = PendingIntent.getBroadcast(
                    context,
                    0,
                    toggleIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            int actionIconRes = isPaused
                    ? android.R.drawable.ic_media_play
                    : android.R.drawable.ic_media_pause;
            String actionTitle = isPaused ? "Play" : "Pause";
            Notification.Action action = new Notification.Action.Builder(
                    Icon.createWithResource("android", actionIconRes),
                    actionTitle,
                    togglePi
            ).build();

            Notification.Builder builder = new Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(isPaused
                            ? android.R.drawable.ic_media_pause
                            : android.R.drawable.ic_media_play)
                    .setContentTitle(appTitle)
                    .setContentText(isPaused ? "Paused" : "Keep alive")
                    .setCategory(Notification.CATEGORY_TRANSPORT)
                    .setOngoing(!isPaused)
                    .setShowWhen(false)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .addAction(action);

            Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                PendingIntent contentPi = PendingIntent.getActivity(
                        context,
                        1,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                );
                builder.setContentIntent(contentPi);
            }

            if (session != null) {
                builder.setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0));
            }

            Notification notification = builder.build();
            currentNotification = notification;

            if (!isPaused && activeFgs != null) {
                promoteToForeground(activeFgs, activeFgsType);
                return;
            }

            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(NOTIFY_ID, notification);
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static void resumeKeepAlive() {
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
        if (session != null && !session.isActive()) {
            try {
                session.setActive(true);
            } catch (Throwable ignored) {
            }
        }
        setSessionState(PlaybackState.STATE_PLAYING);
        if (appContext != null) {
            updateNotification(appContext, false);
            acquireWakeLock(appContext);
            attachOverlay(appContext);
            if (activeFgs == null) {
                startForegroundKeepAlive(appContext, resumedCount == 0);
            } else {
                promoteToForeground(activeFgs, activeFgsType);
            }
        }
    }

    private static void pauseKeepAlive() {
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
        stopForegroundKeepAlive();
        setSessionState(PlaybackState.STATE_PAUSED);
        if (appContext != null) {
            updateNotification(appContext, true);
        }
    }

    private static void setSessionState(int state) {
        if (session == null) {
            return;
        }
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_STOP;
        float speed = state == PlaybackState.STATE_PLAYING ? 1.0f : 0.0f;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, speed)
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

                int rate = 48000;
                int minBuf = AudioTrack.getMinBufferSize(
                        rate,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT
                );
                int size = Math.max(minBuf, rate);
                size = (size + 3) & ~3;

                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();

                AudioFormat format = new AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build();

                AudioTrack t = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(size)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();

                byte[] pcm = new byte[size];
                for (int i = 0; i < size; i += 8) {
                    pcm[i] = 2;
                    pcm[i + 2] = 2;
                    if (i + 7 < size) {
                        pcm[i + 4] = (byte) 0xFE;
                        pcm[i + 5] = (byte) 0xFF;
                        pcm[i + 6] = (byte) 0xFE;
                        pcm[i + 7] = (byte) 0xFF;
                    }
                }
                t.write(pcm, 0, pcm.length);
                t.setLoopPoints(0, size / 4, -1);
                t.setVolume(1.0f);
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
            if (activeFgs == null && resumedCount > 0) {
                startForegroundKeepAlive(appContext, false);
            }
        }
    }

    private static void acquireWakeLock(Context context) {
        if (!hasPermission(context, Manifest.permission.WAKE_LOCK)) {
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
            Context uiCtx = context;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                DisplayManager dm = context.getSystemService(DisplayManager.class);
                Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (display != null) {
                    Context displayCtx = context.createDisplayContext(display);
                    uiCtx = (Context) XposedHelpers.callMethod(
                            displayCtx,
                            "createWindowContext",
                            new Class<?>[]{int.class, Bundle.class},
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            null
                    );
                }
            }
            WindowManager wm = uiCtx.getSystemService(WindowManager.class);
            if (wm == null) {
                return;
            }
            View view = new View(uiCtx);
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
            overlayWm = wm;
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static void detachOverlay() {
        View v = overlay;
        WindowManager wm = overlayWm;
        overlay = null;
        overlayWm = null;
        if (v == null || wm == null) {
            return;
        }
        try {
            wm.removeView(v);
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasPermission(Context context, String permission) {
        try {
            return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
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