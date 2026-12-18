package com.aurapulse.musicvisualizer;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.media.audiofx.Visualizer;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;

public class EdgeLightingService extends Service {

    public static final String ACTION_START = "com.aurapulse.ACTION_START_OVERLAY";
    public static final String ACTION_STOP = "com.aurapulse.ACTION_STOP_OVERLAY";
    public static final String ACTION_AOD_DISMISSED = "com.aurapulse.ACTION_AOD_DISMISSED";
    public static final String ACTION_AOD_TIMEOUT = "com.aurapulse.ACTION_AOD_TIMEOUT";
    public static final String EXTRA_PRESET = "extra_preset";
    public static final String EXTRA_COLOR = "extra_color";
    public static final String EXTRA_THICKNESS = "extra_thickness";
    public static final String EXTRA_SPEED = "extra_speed";
    public static final String EXTRA_MODE = "extra_mode";
    public static final String EXTRA_AOD_ENABLED = "extra_aod_enabled";

    // v3 channel: a new channel id is required because Android never applies a
    // changed importance/sound to a channel the user already has. The old
    // IMPORTANCE_LOW v2 channel stays unused for existing installs.
    private static final String CHANNEL_ID = "aurapulse_edge_lights_v3";
    private static final int NOTIFICATION_ID = 78601;
    private static final String PREFS_NAME = "aurapulse_edge_lights";
    private static final String KEY_AOD_ENABLED = "edge_aod_enabled";

    private WindowManager windowManager;
    private EdgeLightView overlayView;
    private WindowManager.LayoutParams currentParams;
    private boolean isOverlayAttached = false;

    private PowerManager.WakeLock wakeLock;

    // Real audio reactivity: FFT bands from the system output mix
    // (Visualizer session 0), so the edge wave reacts to music playing
    // in ANY app, even after AuraPulse is closed. Needs RECORD_AUDIO;
    // without it (or if the OEM returns silence) the light falls back
    // to the flowing gradient animation.
    private Visualizer visualizer;
    static final float[] audioBands = new float[24];
    static volatile float bassLevel = 0f;
    static volatile long lastAudioAtMs = 0L;
    private boolean isReceiverRegistered = false;

    private String currentPreset = "dynamic-rainbow";
    private String currentColor = "#00f0ff";
    private int currentThickness = 6;
    private int currentSpeed = 3;
    private String currentMode = "all-edges";
    // AOD mode: when true, lights keep running after screen-off in the
    // pure-black AOD activity until the user unlocks, taps, or presses
    // Cancel in the notification. Default true (see onStartCommand).
    private boolean aodEnabled = true;
    private boolean aodActive = false;
    // Once the AOD has shown for this lock cycle and ended (power button
    // pressed while it was showing, tap, or 2-minute timeout), do NOT
    // launch it again on the next screen-off. Without this, pressing
    // power to turn the screen off fired ACTION_SCREEN_OFF, which
    // relaunched the AOD and woke the screen again - the user could
    // never actually turn the screen off while lights were on.
    // Cleared on unlock (USER_PRESENT) and on a fresh ACTION_START.
    private boolean aodSuppressed = false;

    // BroadcastReceiver: screen-off switches to AOD mode (if enabled) instead
    // of just killing the lights, and screen-on / unlock restores the overlay.
    private final BroadcastReceiver screenStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                // Hide the normal overlay first in every case.
                if (overlayView != null) {
                    overlayView.stopAnimation();
                    overlayView.setVisibility(View.GONE);
                }
                if (AodEdgeLightingActivity.isActive() || aodActive) {
                    // The AOD was showing and the screen just turned off:
                    // the user pressed the power button to really turn the
                    // screen off. Respect that - dismiss the AOD and do
                    // not relaunch it until the next unlock + lock cycle.
                    // (Previously this relaunched the AOD, woke the screen
                    // again, and the screen could never stay off.)
                    aodSuppressed = true;
                    disableScreenOffAodMode();
                } else if (aodEnabled && !aodSuppressed) {
                    // First screen-off of this lock cycle: show the black
                    // AOD with edge lights exactly once.
                    enableScreenOffAodMode();
                }
                // If aodSuppressed, the screen simply stays off. The
                // lights service itself keeps running; only the display
                // is off. Unlocking clears the suppression.
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                aodSuppressed = false;
                // ONLY unlock ends AOD and resumes the overlay.
                // ACTION_SCREEN_ON must NOT dismiss the AOD: the AOD itself
                // wakes the screen (wake lock + setTurnScreenOn), so screen-on
                // fires right after the AOD appears. Dismissing on screen-on
                // made the AOD vanish at once, the overlay resume, the screen
                // time out after 1-2 minutes, and the AOD wake the screen
                // again - an endless on/off cycle every 1-2 minutes.
                disableScreenOffAodMode();
                if (overlayView != null) {
                    overlayView.setVisibility(View.VISIBLE);
                    overlayView.startAnimation();
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                if (AodEdgeLightingActivity.isActive() || aodActive) {
                    // AOD itself woke the screen; it stays on top.
                    return;
                }
                // The normal overlay window cannot draw over the lock
                // screen, so on a locked wake the RGB vanished until
                // unlock. Show the AOD light screen over the lock
                // screen instead; unlock (USER_PRESENT) swaps back to
                // the overlay, tap dismisses to the lock screen.
                boolean locked = false;
                try {
                    KeyguardManager km = (KeyguardManager)
                            context.getSystemService(Context.KEYGUARD_SERVICE);
                    locked = km != null && km.isKeyguardLocked();
                } catch (Exception ignored) {}
                if (locked && aodEnabled) {
                    aodSuppressed = false;
                    enableScreenOffAodMode();
                } else if (overlayView != null) {
                    overlayView.setVisibility(View.VISIBLE);
                    overlayView.startAnimation();
                }
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        try {
            aodEnabled = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_AOD_ENABLED, true);
        } catch (Exception ignored) {}
        createNotificationChannel();

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenStateReceiver, filter);
        }
        isReceiverRegistered = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_AOD_DISMISSED.equals(intent.getAction())) {
            // User tapped the AOD while the screen is on: the normal overlay
            // was hidden on screen-off, so show it again. The lights stay
            // ON - this never stops the service. Suppress the AOD for the
            // rest of this lock cycle so the next screen timeout does not
            // wake the screen again.
            aodActive = false;
            aodSuppressed = true;
            if (overlayView != null) {
                overlayView.setVisibility(View.VISIBLE);
                overlayView.startAnimation();
            }
            return START_STICKY;
        }
        if (intent != null && ACTION_AOD_TIMEOUT.equals(intent.getAction())) {
            // AOD showed for its full 2 minutes and finished itself.
            // Suppress relaunch so the screen can now really turn off
            // and stay off until unlock.
            aodActive = false;
            aodSuppressed = true;
            return START_STICKY;
        }
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            // Notification "Cancel / Turn Off" pressed: stop everything now.
            stopAudioVisualizer();
            disableScreenOffAodMode();
            removeOverlay();
            NativeBridgePlugin.setEdgeOverlayActive(this, false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
            stopSelf();
            return START_NOT_STICKY;
        }

        // Must check overlay permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        String preset = intent != null ? intent.getStringExtra(EXTRA_PRESET) : "dynamic-rainbow";
        String color = intent != null ? intent.getStringExtra(EXTRA_COLOR) : "#00f0ff";
        int thickness = intent != null ? intent.getIntExtra(EXTRA_THICKNESS, 6) : 6;
        int speed = intent != null ? intent.getIntExtra(EXTRA_SPEED, 3) : 3;
        String mode = intent != null ? intent.getStringExtra(EXTRA_MODE) : "all-edges";
        if (intent != null && intent.hasExtra(EXTRA_AOD_ENABLED)) {
            aodEnabled = intent.getBooleanExtra(EXTRA_AOD_ENABLED, true);
            try {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putBoolean(KEY_AOD_ENABLED, aodEnabled).apply();
            } catch (Exception ignored) {}
        }

        currentPreset = preset;
        currentColor = color;
        currentThickness = thickness;
        currentSpeed = speed;
        currentMode = mode;
        NativeBridgePlugin.setEdgeOverlayActive(this, true);
        // A fresh start never resumes a stale AOD screen, and clears any
        // AOD suppression from the previous lock cycle.
        aodSuppressed = false;
        disableScreenOffAodMode();

        Notification notification = buildForegroundNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable t) {
            try {
                startForeground(NOTIFICATION_ID, notification);
            } catch (Throwable ignored) {}
        }

        attachOrUpdateOverlay(preset, color, thickness, speed, mode);
        startAudioVisualizer();

        return START_STICKY;
    }

    private void startAudioVisualizer() {
        if (visualizer != null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                return; // JS asks for the permission when applying lights
            }
            visualizer = new Visualizer(0); // system output mix
            int[] range = Visualizer.getCaptureSizeRange();
            int captureSize = Math.min(1024, range[1]);
            visualizer.setCaptureSize(captureSize);
            visualizer.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer v, byte[] waveform, int samplingRate) {}

                @Override
                public void onFftDataCapture(Visualizer v, byte[] fft, int samplingRate) {
                    if (fft == null || fft.length < 16) return;
                    int bins = fft.length / 2;
                    float bassSum = 0f;
                    for (int band = 0; band < audioBands.length; band++) {
                        // Log-spaced bands so bass/mids get most of the edge
                        double frac0 = Math.pow(band / (double) audioBands.length, 1.8);
                        double frac1 = Math.pow((band + 1) / (double) audioBands.length, 1.8);
                        int from = Math.max(1, (int) (frac0 * bins));
                        int to = Math.max(from + 1, (int) (frac1 * bins));
                        float peak = 0f;
                        for (int i = from; i < to && i < bins; i++) {
                            float re = fft[i * 2];
                            float im = fft[i * 2 + 1];
                            float mag = (float) Math.hypot(re, im) / 128f;
                            if (mag > peak) peak = mag;
                        }
                        float level = Math.min(1f, peak * 1.6f);
                        float prev = audioBands[band];
                        // Fast attack, slower release: beat punch, smooth fall
                        audioBands[band] = level > prev
                                ? prev + (level - prev) * 0.75f
                                : prev + (level - prev) * 0.30f;
                        if (band < 3) bassSum += audioBands[band];
                    }
                    bassLevel = bassSum / 3f;
                    lastAudioAtMs = System.currentTimeMillis();
                }
            }, Visualizer.getMaxCaptureRate(), false, true);
            visualizer.setEnabled(true);
        } catch (Throwable t) {
            // Some OEMs block the global mix; flowing animation remains.
            try { if (visualizer != null) visualizer.release(); } catch (Throwable ignored) {}
            visualizer = null;
        }
    }

    private void stopAudioVisualizer() {
        try {
            if (visualizer != null) {
                visualizer.setEnabled(false);
                visualizer.release();
            }
        } catch (Throwable ignored) {}
        visualizer = null;
        bassLevel = 0f;
        lastAudioAtMs = 0L;
    }

    private void attachOrUpdateOverlay(String preset, String color, int thickness, int speed, String mode) {
        if (overlayView == null) {
            overlayView = new EdgeLightView(this);
        }

        overlayView.updateParams(preset, color, thickness, speed, mode);

        if (!isOverlayAttached) {
            int layoutFlag;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                layoutFlag = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            } else {
                layoutFlag = WindowManager.LayoutParams.TYPE_PHONE;
            }

            // Query physical real screen dimensions so bottom borders reach the absolute physical edge of the glass
            DisplayMetrics dm = new DisplayMetrics();
            windowManager.getDefaultDisplay().getRealMetrics(dm);

            currentParams = new WindowManager.LayoutParams(
                    dm.widthPixels,
                    dm.heightPixels,
                    layoutFlag,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
            );
            currentParams.gravity = Gravity.TOP | Gravity.START;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                currentParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            }

            try {
                windowManager.addView(overlayView, currentParams);
                isOverlayAttached = true;
            } catch (Exception e) {
                e.printStackTrace();
            }
        } else if (currentParams != null) {
            // Re-sync physical display bounds on rotation or display change
            DisplayMetrics dm = new DisplayMetrics();
            windowManager.getDefaultDisplay().getRealMetrics(dm);
            currentParams.width = dm.widthPixels;
            currentParams.height = dm.heightPixels;
            try {
                windowManager.updateViewLayout(overlayView, currentParams);
            } catch (Exception ignored) {}
        }
    }

    private void enableScreenOffAodMode() {
        // Exactly once per screen-off: never re-launch while AOD is already
        // showing. The guard is only isActive(): aodActive is set by the
        // service and is not cleared when the user dismisses the AOD by
        // tapping it, so using it here would block every later screen-off.
        // The activity itself wakes the screen once (wake lock +
        // setTurnScreenOn) and holds it while showing; nothing re-wakes it.
        if (AodEdgeLightingActivity.isActive()) {
            return;
        }
        try {
            Intent aodIntent = new Intent(this, AodEdgeLightingActivity.class);
            aodIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            aodIntent.putExtra(EXTRA_PRESET, currentPreset);
            aodIntent.putExtra(EXTRA_COLOR, currentColor);
            aodIntent.putExtra(EXTRA_THICKNESS, currentThickness);
            aodIntent.putExtra(EXTRA_SPEED, currentSpeed);
            aodIntent.putExtra(EXTRA_MODE, currentMode);
            startActivity(aodIntent);
            aodActive = true;
        } catch (Exception e) {
            // Background activity starts can be blocked on some OEM ROMs.
            // Log and stay off - never retry in a loop.
            e.printStackTrace();
            aodActive = false;
        }
    }

    private void disableScreenOffAodMode() {
        aodActive = false;
        try {
            AodEdgeLightingActivity.dismissIfActive();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void removeOverlay() {
        if (isOverlayAttached && overlayView != null) {
            try {
                overlayView.stopAnimation();
                windowManager.removeView(overlayView);
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                isOverlayAttached = false;
                overlayView = null;
                currentParams = null;
            }
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopAudioVisualizer();
        disableScreenOffAodMode();
        NativeBridgePlugin.setEdgeOverlayActive(this, false);
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(screenStateReceiver);
            } catch (Exception ignored) {}
            isReceiverRegistered = false;
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        removeOverlay();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // IMPORTANCE_DEFAULT so the persistent notification and its
            // Cancel action stay visible in the shade (IMPORTANCE_LOW
            // collapses them). No sound or vibration, by design.
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Dynamic RGB Edge Lighting",
                    NotificationManager.IMPORTANCE_DEFAULT
            );
            channel.setDescription("Shows active AuraPulse edge lighting and cancel controls");
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setShowBadge(false);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildForegroundNotification() {
        Intent appIntent = new Intent(this, MainActivity.class);
        appIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPending = PendingIntent.getActivity(
                this,
                0,
                appIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
        );

        Intent stopIntent = new Intent(this, EdgeLightingService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this,
                1,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
        );

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        builder.setContentTitle("✨ AuraPulse Dynamic Lights ON")
                .setContentText("RGB edge lighting active continuously. Tap Cancel below to turn off.")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(contentPending)
                .setOngoing(true)
                .setOnlyAlertOnce(true);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            builder.setVisibility(Notification.VISIBILITY_PUBLIC);
            builder.setCategory(Notification.CATEGORY_SERVICE);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Cancel / Turn Off Dynamic Lights",
                    stopPending
            );
        }

        return builder.build();
    }

    // Custom View that renders the edge lighting
    public static class EdgeLightView extends View {
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix shaderMatrix = new Matrix();
        private ValueAnimator animator;
        private float animationProgress = 0f;

        private String preset = "dynamic-rainbow";
        private int primaryColor = Color.parseColor("#00f0ff");
        private float thicknessDp = 6f;
        private int speed = 3;
        private boolean isSidesOnly = false;
        private boolean isAodBlackBackdrop = false;

        public EdgeLightView(Context context) {
            super(context);
            init();
        }

        private void init() {
            borderPaint.setStyle(Paint.Style.STROKE);
            glowPaint.setStyle(Paint.Style.STROKE);
            glowPaint.setStrokeCap(Paint.Cap.ROUND);
            borderPaint.setStrokeCap(Paint.Cap.ROUND);

            startAnimation();
        }

        public void setAodBlackBackdrop(boolean enabled) {
            this.isAodBlackBackdrop = enabled;
            invalidate();
        }

        public void updateParams(String preset, String colorHex, int thickness, int speedVal, String mode) {
            this.preset = preset != null ? preset : "dynamic-rainbow";
            try {
                this.primaryColor = Color.parseColor(colorHex);
            } catch (Exception e) {
                this.primaryColor = Color.parseColor("#00f0ff");
            }
            this.thicknessDp = Math.max(3, thickness);
            this.speed = Math.max(1, Math.min(5, speedVal));
            this.isSidesOnly = "vivo-music".equals(mode)
                    || (preset != null && (preset.startsWith("vivo-") || preset.contains("soundwave")));

            startAnimation();
            invalidate();
        }

        private void startAnimation() {
            if (animator != null) {
                animator.cancel();
            }

            // Duration: 1 (fast: 1.5s) to 5 (smoothest 3.5s)
            long duration = (long) (6000 / Math.max(1, speed));
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(duration);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setInterpolator(new LinearInterpolator());
            animator.addUpdateListener(animation -> {
                animationProgress = (float) animation.getAnimatedValue();
                invalidate();
            });
            animator.start();
        }

        public void stopAnimation() {
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            int width = getWidth();
            int height = getHeight();
            if (width <= 0 || height <= 0) return;

            // When in Screen-Off AOD mode, fill pure OLED black (#000000) so AMOLED display stays black
            if (isAodBlackBackdrop) {
                canvas.drawColor(Color.BLACK);
            }

            float density = getResources().getDisplayMetrics().density;
            float strokeW = thicknessDp * density;
            float glowW = strokeW * 2.8f;

            borderPaint.setStrokeWidth(strokeW);
            glowPaint.setStrokeWidth(glowW);

            float halfStroke = strokeW / 2f;

            boolean audioLive = System.currentTimeMillis() - lastAudioAtMs < 600
                    && bassLevel > 0.02f;
            if (isSidesOnly && audioLive) {
                drawAudioReactiveSides(canvas, width, height, density);
            } else if (isSidesOnly) {
                // Vivo Silk Soundwave / Left & Right Edges Only
                drawSidesOnly(canvas, width, height, strokeW);
            } else {
                // Full screen 4-border continuous animated dynamic RGB glow
                drawAllBorders(canvas, width, height, halfStroke);
            }
        }

        private void drawAllBorders(Canvas canvas, int width, int height, float halfStroke) {
            // Proportional smooth corner curve that hugs curved smartphone displays
            float cornerRadius = 32f * getResources().getDisplayMetrics().density;
            // Draw rectangle from (halfStroke, halfStroke) all the way to (width - halfStroke, height - halfStroke)
            RectF rect = new RectF(halfStroke, halfStroke, width - halfStroke, height - halfStroke);

            int[] colors;
            if ("toxic-aurora".equals(preset)) {
                colors = new int[]{
                        Color.parseColor("#39ff14"),
                        Color.parseColor("#00ff88"),
                        Color.parseColor("#00ffcc"),
                        Color.parseColor("#ccff00"),
                        Color.parseColor("#39ff14")
                };
            } else if ("sunset-glow".equals(preset)) {
                colors = new int[]{
                        Color.parseColor("#ff0033"),
                        Color.parseColor("#ff5500"),
                        Color.parseColor("#ffaa00"),
                        Color.parseColor("#ffee00"),
                        Color.parseColor("#ff0033")
                };
            } else {
                // 7-color Dynamic Rainbow Flow
                colors = new int[]{
                        Color.parseColor("#ff0077"),
                        Color.parseColor("#9900ff"),
                        Color.parseColor("#00f0ff"),
                        Color.parseColor("#00ff66"),
                        Color.parseColor("#ffff00"),
                        Color.parseColor("#ff5500"),
                        Color.parseColor("#ff0077")
                };
            }

            float cx = width / 2f;
            float cy = height / 2f;

            SweepGradient sweep = new SweepGradient(cx, cy, colors, null);
            shaderMatrix.reset();
            shaderMatrix.postRotate(animationProgress * 360f, cx, cy);
            sweep.setLocalMatrix(shaderMatrix);

            borderPaint.setShader(sweep);
            glowPaint.setShader(sweep);
            boolean audioLive = System.currentTimeMillis() - lastAudioAtMs < 600;
            float pulse = audioLive ? 1f + bassLevel * 1.8f : 1f;
            borderPaint.setStrokeWidth(borderPaint.getStrokeWidth() * pulse);
            glowPaint.setStrokeWidth(glowPaint.getStrokeWidth() * pulse);
            glowPaint.setAlpha(audioLive ? (int) (120 + bassLevel * 135) : 140);
            borderPaint.setAlpha(255);

            // Draw fixed rounded rectangle on screen edges (corners follow screen curvature)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, glowPaint);
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, borderPaint);
        }

        private void drawSidesOnly(Canvas canvas, int width, int height, float strokeW) {
            int c1 = primaryColor;
            int c2 = Color.parseColor("#9900ff");
            int c3 = Color.parseColor("#00ffea");

            int[] sideColors = new int[]{ c1, c2, c3, c1 };

            LinearGradient gradient = new LinearGradient(
                    0, 0, 0, height,
                    sideColors,
                    new float[]{ 0f, 0.33f, 0.66f, 1f },
                    Shader.TileMode.REPEAT
            );

            shaderMatrix.reset();
            shaderMatrix.postTranslate(0, animationProgress * height);
            gradient.setLocalMatrix(shaderMatrix);

            borderPaint.setShader(gradient);
            glowPaint.setShader(gradient);
            glowPaint.setAlpha(150);
            borderPaint.setAlpha(255);

            // Left Edge
            float lx = strokeW / 2f;
            canvas.drawLine(lx, 0, lx, height, glowPaint);
            canvas.drawLine(lx, 0, lx, height, borderPaint);

            // Right Edge
            float rx = width - (strokeW / 2f);
            canvas.drawLine(rx, 0, rx, height, glowPaint);
            canvas.drawLine(rx, 0, rx, height, borderPaint);
        }

        // Segmented bars along both edges, length driven by real FFT
        // bands - this is the preview look, now reacting to actual
        // music from any app instead of a fake flowing gradient.
        private void drawAudioReactiveSides(Canvas canvas, int width, int height, float density) {
            Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            barPaint.setStyle(Paint.Style.FILL);
            int segments = 30;
            float segH = height / (float) segments;
            float gap = segH * 0.32f;
            float maxBar = 30f * density;
            float minBar = 3f * density;
            for (int i = 0; i < segments; i++) {
                // Mirror bands around the centre: bass in the middle
                int band = Math.abs(i - segments / 2) * audioBands.length / (segments / 2);
                if (band >= audioBands.length) band = audioBands.length - 1;
                float level = audioBands[band];
                float barLen = minBar + level * maxBar;
                float hue = (i / (float) segments * 300f + animationProgress * 120f) % 360f;
                barPaint.setColor(Color.HSVToColor(
                        new float[]{hue, 0.85f, 0.55f + level * 0.45f}));
                float top = i * segH + gap / 2f;
                float bottom = (i + 1) * segH - gap / 2f;
                canvas.drawRoundRect(new RectF(0, top, barLen, bottom),
                        gap / 2f, gap / 2f, barPaint);
                canvas.drawRoundRect(new RectF(width - barLen, top, width, bottom),
                        gap / 2f, gap / 2f, barPaint);
            }
        }
    }
}
