package com.castbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

public class CastService extends Service {
    static {
        System.loadLibrary("native_sender");
    }

    private static final String TAG = "CastBridge";
    // Playback-capture rates to try, in order. Some devices only grant 48 kHz.
    private static final int[] CAPTURE_RATES = {44100, 48000};

    // Cast state shared with MainActivity (same process). The service owns
    // the state; the activity only publishes STARTING before the asynchronous
    // startForegroundService() delivery.
    public static final int STATE_IDLE = 0;
    public static final int STATE_STARTING = 1;
    public static final int STATE_RUNNING = 2;

    private static volatile int state = STATE_IDLE;
    private static volatile String stateHost = "";
    private static volatile String lastError = "";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static int getState() {
        return state;
    }

    public static String getStateHost() {
        return stateHost;
    }

    public static String getLastError() {
        return lastError;
    }

    public static boolean isActive() {
        int s = state;
        return s == STATE_STARTING || s == STATE_RUNNING;
    }

    // Called by MainActivity just before startForegroundService(): the
    // service's onStartCommand runs asynchronously, often after onResume(),
    // so the UI needs a starting state until the service takes over.
    public static void markStarting(String host) {
        stateHost = host == null ? "" : host;
        lastError = "";
        state = STATE_STARTING;
    }

    public static void markStopping() {
        stateHost = "";
        state = STATE_IDLE;
    }

    // Called from native_sender.cpp on the native pump thread when the AirPlay
    // session fails to start or is closed by the receiver. Stop the service
    // (which unmutes the phone and removes the notification) and keep the
    // message for the UI.
    static void onNativeError(String message) {
        final String msg = (message == null || message.isEmpty())
                ? "connection failed" : message;
        lastError = msg;
        MAIN.post(() -> {
            // Ignore a stale callback if a newer start has already cleared it.
            if (!msg.equals(lastError)) return;
            CastService svc = instance;
            if (svc != null) svc.stopSelf();
        });
    }

    private static volatile CastService instance;
    private static volatile int remoteVolume = 40;

    public static int getRemoteVolume() {
        return remoteVolume;
    }

    public static void setRemoteVolume(int v) {
        remoteVolume = Math.max(0, Math.min(100, v));
        CastService svc = instance;
        if (svc != null) svc.nativeSetVolume(remoteVolume);
    }

    public static void adjustRemoteVolume(int delta) {
        setRemoteVolume(remoteVolume + delta);
    }

    // --- phone-speaker mute (test) ---
    private static volatile boolean phoneMuted = false;
    private static volatile int savedVolume = -1;

    public static boolean isPhoneMuted() {
        return phoneMuted;
    }

    public static boolean togglePhoneMute() {
        CastService svc = instance;
        if (svc == null) return false;
        AudioManager am = (AudioManager) svc.getSystemService(AUDIO_SERVICE);
        if (!phoneMuted) {
            savedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            phoneMuted = true;
        } else {
            // Restore only a volume we actually recorded — never invent one.
            if (savedVolume >= 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0);
            }
            phoneMuted = false;
        }
        return phoneMuted;
    }

    private AudioRecord record;
    private Thread thread;
    private MediaSession session;
    private MediaProjection projection;
    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override public void onStop() {
            // The projection ended from outside (user tapped "Stop now" on the
            // cast affordance, or the system revoked it). A mediaProjection
            // foreground service must not outlive its projection, so stop.
            stopSelf();
        }
    };
    private volatile boolean stop = false;
    private int rate = 44100;

    // Live capture diagnostics: actual negotiated rate, peak sample magnitude
    // since the last poll, cumulative read errors, frames read.
    static volatile int diagRate;
    static volatile int diagPeak;
    static volatile int diagErrors;
    static volatile long diagFrames;

    static boolean isRunning() { return state == STATE_RUNNING; }

    static int takePeak() {
        int p = diagPeak;
        diagPeak = 0;
        return p;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String host = intent == null ? null : intent.getStringExtra("host");
        host = host == null ? "" : host.trim();

        // Android requires startForeground() within ~5 s of
        // startForegroundService(), even when the start request turns out to
        // be invalid and the service stops immediately.
        NotificationChannel ch = new NotificationChannel(
                "cast", "Casting", NotificationManager.IMPORTANCE_LOW);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(ch);
        startForeground(1, buildNotification(host, null));

        if (intent == null) {
            failStart("could not start casting");
            return START_NOT_STICKY;
        }
        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        if (host.isEmpty()) {
            failStart("enter a speaker address first");
            return START_NOT_STICKY;
        }
        if (data == null) {
            failStart("capture permission missing");
            return START_NOT_STICKY;
        }
        lastError = "";

        // Remote-volume media session: while this session is the active one,
        // the phone's volume keys drive the SPEAKER's volume (the behaviour
        // cast apps have) instead of the phone's own stream.
        session = new MediaSession(this, "CastBridge");
        session.setActive(true);
        session.setPlaybackState(new PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                .build());
        session.setPlaybackToRemote(new VolumeProvider(
                VolumeProvider.VOLUME_CONTROL_RELATIVE, 100, remoteVolume) {
            @Override
            public void onAdjustVolume(int direction) {
                CastService.adjustRemoteVolume(direction * 5);
                setCurrentVolume(remoteVolume);
            }

            @Override
            public void onSetVolumeTo(int volume) {
                CastService.setRemoteVolume(volume);
                setCurrentVolume(remoteVolume);
            }
        });
        nm.notify(1, buildNotification(host, session.getSessionToken()));

        MediaProjection mp = ((MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE))
                .getMediaProjection(resultCode, data);
        if (mp == null) {
            failStart("could not start capture");
            return START_NOT_STICKY;
        }
        mp.registerCallback(projectionCallback, new android.os.Handler(getMainLooper()));
        projection = mp;

        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build();

        // Some devices only allow 48 kHz capture. Try every rate, and keep the
        // first failure reason so the message says WHY capture could not start.
        StringBuilder captureError = new StringBuilder();
        for (int captureRate : CAPTURE_RATES) {
            record = buildRecord(cfg, captureRate, captureError);
            if (record != null) {
                rate = captureRate;
                break;
            }
        }
        if (record == null) {
            failStart(captureError.length() == 0
                    ? "could not start audio capture"
                    : "could not start audio capture: " + captureError);
            return START_NOT_STICKY;
        }
        // The device may silently override the requested rate, so tell the
        // native sender the rate the record ACTUALLY runs at.
        int actual = record.getSampleRate();
        if (actual > 0) rate = actual;

        int rc = nativeStart(host, rate);
        if (rc != 0 || !lastError.isEmpty()) {
            if (record != null) {
                record.release();
                record = null;
            }
            failStart(rc == 0 ? null
                    : (lastError.isEmpty() ? "could not start AirPlay sender" : null));
            return START_NOT_STICKY;
        }
        instance = this;
        stateHost = host;
        state = STATE_RUNNING;

        nativeSetVolume(remoteVolume);

        diagRate = rate;
        diagPeak = 0;
        diagErrors = 0;
        diagFrames = 0;

        record.startRecording();
        thread = new Thread(() -> {
            short[] buf = new short[2048];
            while (!stop) {
                AudioRecord rec = record;
                if (rec == null) break;
                int got = rec.read(buf, 0, buf.length);
                if (got > 0) {
                    int pk = 0;
                    for (int i = 0; i < got; i++) {
                        int a = buf[i] < 0 ? -buf[i] : buf[i];
                        if (a > pk) pk = a;
                    }
                    if (pk > diagPeak) diagPeak = pk;
                    diagFrames += got;
                    nativeWrite(buf, got);
                } else if (got < 0) {
                    diagErrors++;
                    if (got == AudioRecord.ERROR_DEAD_OBJECT
                            || got == AudioRecord.ERROR_INVALID_OPERATION
                            || got == AudioRecord.ERROR) break;
                    try { Thread.sleep(20); } catch (InterruptedException ignored) {}
                }
            }
        }, "capture");
        thread.start();
        if (!phoneMuted) togglePhoneMute();   // mute the phone by default
        return START_NOT_STICKY;
    }

    private Notification buildNotification(String host, MediaSession.Token token) {
        Notification.Builder b = new Notification.Builder(this, "cast")
                .setContentTitle(host.isEmpty() ? "CastBridge" : "Casting to " + host)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(0xFF5B9DFF);
        if (token != null) {
            b.setStyle(new Notification.MediaStyle().setMediaSession(token));
        }
        return b.build();
    }

    private void failStart(String message) {
        if (message != null && !message.isEmpty()) {
            lastError = message;
        } else if (lastError.isEmpty()) {
            lastError = "could not start casting";
        }
        stopSelf();
    }

    /**
     * Builds one playback-capture AudioRecord at {@code rate}. Returns null
     * when the device refuses, logging why and appending the first reason to
     * {@code errorOut} so the UI can show it instead of a bare "failed".
     */
    private AudioRecord buildRecord(AudioPlaybackCaptureConfiguration cfg, int rate,
                                    StringBuilder errorOut) {
        AudioRecord r = null;
        String why;
        String log;
        try {
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            r = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(rate * 4)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            if (r != null && r.getState() == AudioRecord.STATE_INITIALIZED) {
                return r;
            }
            why = r == null ? "no AudioRecord returned"
                    : "not initialized (state " + r.getState() + ")";
            log = why;
        } catch (Exception e) {
            // e.g. UnsupportedOperationException "Error: could not register audio policy"
            String msg = e.getMessage();
            why = (msg == null || msg.isEmpty()) ? e.getClass().getSimpleName() : msg;
            log = e.getClass().getSimpleName() + ": " + why;
        }
        // An unusable record still owns its registered audio policy
        // (unregisterAudioPolicyOnRelease) — release it instead of leaking it.
        if (r != null) {
            try { r.release(); } catch (Exception ignored) {}
        }
        Log.w(TAG, "audio capture at " + rate + " Hz failed: " + log);
        if (errorOut.length() == 0) errorOut.append(why);
        return null;
    }

    @Override
    public void onDestroy() {
        stop = true;
        if (record != null) {
            try { record.stop(); } catch (Exception ignored) {}
            record.release();
            record = null;
        }
        if (thread != null) {
            try { thread.join(1000); } catch (InterruptedException ignored) {}
            thread = null;
        }
        nativeStop();
        if (session != null) {
            session.release();
            session = null;
        }
        if (projection != null) {
            // The callback fires stopSelf() again — harmless when going away.
            try { projection.unregisterCallback(projectionCallback); } catch (Exception ignored) {}
            try { projection.stop(); } catch (Exception ignored) {}
            projection = null;
        }
        if (phoneMuted) {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (savedVolume >= 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0);
            }
            phoneMuted = false;
        }
        instance = null;
        stateHost = "";
        state = STATE_IDLE;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private native int nativeStart(String host, int rate);
    private native void nativeWrite(short[] pcm, int samples);
    private native void nativeSetVolume(int pct);
    private native void nativeStop();
}
