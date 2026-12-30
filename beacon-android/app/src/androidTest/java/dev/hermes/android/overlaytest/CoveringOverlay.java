package dev.hermes.android.overlaytest;

import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * 269: the real thing Beacon has to defend against, drawn from the test APK's own UID in its own process. It never takes a touch,
 * so it covers the screen without changing what a tap does; only a window that asks Android to hide overlays keeps it off.
 */
public final class CoveringOverlay extends Service {
    /** Half-strength magenta, which no part of Beacon's own screens is: the device test counts these pixels in a screenshot. */
    public static final int COLOUR = 0x80FF00FF;

    private WindowManager manager;
    private View sheet;
    private final Handler stopHandler = new Handler(Looper.getMainLooper());
    private final Runnable stopSheet = this::stopSelf;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (sheet == null) {
            manager = (WindowManager) getSystemService(WINDOW_SERVICE);
            sheet = new View(this);
            sheet.setBackgroundColor(COLOUR);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            manager.addView(sheet, params);
        }
        stopHandler.removeCallbacks(stopSheet);
        stopHandler.postDelayed(stopSheet, 60_000L);
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        stopHandler.removeCallbacks(stopSheet);
        if (sheet != null && manager != null) {
            try { manager.removeView(sheet); } catch (RuntimeException ignored) { }
        }
        sheet = null;
        super.onDestroy();
    }
}
