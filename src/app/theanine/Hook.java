package app.theanine;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {

    private static final String CHANNEL_ID = "theanine_media";
    private static final int NOTIFY_ID = 0x74686561;

    private static volatile AudioTrack track;
    private static MediaSession session;
    private static boolean initialized;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!lpparam.packageName.equals(lpparam.processName)) {
            return;
        }

        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (initialized) {
                    return;
                }
                initialized = true;
                Application app = (Application) param.thisObject;
                startMedia(app);
                new Thread(Hook::startLoop, "theanine-audio").start();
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
                    AudioTrack t = track;
                    if (t != null && t.getState() == AudioTrack.STATE_INITIALIZED) {
                        t.play();
                        setSessionState(PlaybackState.STATE_PLAYING);
                    }
                }

                @Override
                public void onPause() {
                    AudioTrack t = track;
                    if (t != null && t.getState() == AudioTrack.STATE_INITIALIZED) {
                        t.pause();
                        setSessionState(PlaybackState.STATE_PAUSED);
                    }
                }
            }, new Handler(Looper.getMainLooper()));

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
        try {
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
            t.write(pcm, 0, pcm.length);
            t.setLoopPoints(0, size / 2, -1);
            t.setVolume(0f);
            t.play();
            track = t;
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }
}