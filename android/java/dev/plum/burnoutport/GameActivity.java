package dev.plum.burnoutport;

import android.app.NativeActivity;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupWindow;

import java.io.File;
import java.util.Locale;

/**
 * NativeActivity subclass that hosts the multi-touch racing TouchPad overlay in
 * a fullscreen PopupWindow on top of the Vulkan ANativeWindow surface, and
 * auto-hides it when a real physical gamepad is attached (excluding Xiaomi/POCO
 * fingerprint/uinput phantom devices).
 */
public class GameActivity extends NativeActivity implements InputManager.InputDeviceListener {
    static {
        try {
            System.loadLibrary("port_main");
        } catch (Throwable ignored) { }
    }

    private static native void nativeSetTouchPad(int buttons, float lt, float rt, float lx, float ly);
    private static native void nativePostTouch(int type, int x, int y);

    // Called from port_main before opening any files at the configured location.
    private boolean ownsFilesDir(String path) {
        if (getFilesDir().getAbsolutePath().equals(path)) return true;
        File[] roots = getExternalFilesDirs(null);
        if (roots != null) {
            for (File root : roots) {
                if (root != null && root.getAbsolutePath().equals(path)) return true;
            }
        }
        return false;
    }

    private PopupWindow overlayWindow;
    private TouchPad touchPad;
    private InputManager inputManager;
    private boolean hasPhysicalPad;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
        if (inputManager != null) inputManager.registerInputDeviceListener(this, null);
        hasPhysicalPad = detectPhysicalGamepad();

        touchPad = new TouchPad(this, new TouchPad.Sink() {
            @Override
            public void onPadState(int buttons, float lt, float rt, float lx, float ly) {
                try {
                    nativeSetTouchPad(buttons, lt, rt, lx, ly);
                } catch (UnsatisfiedLinkError ignored) { }
            }

            @Override
            public void onPassthroughTouch(int type, int x, int y) {
                try {
                    nativePostTouch(type, x, y);
                } catch (UnsatisfiedLinkError ignored) { }
            }
        });
        applyImmersiveFlags(touchPad);

        overlayWindow = new PopupWindow(touchPad,
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                false);
        overlayWindow.setBackgroundDrawable(new ColorDrawable(0));
        overlayWindow.setTouchable(true);
        overlayWindow.setFocusable(false);
        overlayWindow.setClippingEnabled(false);
        if (Build.VERSION.SDK_INT >= 29) {
            overlayWindow.setIsLaidOutInScreen(true);
        }

        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null) {
            decor.post(this::syncOverlayVisibility);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            View decor = getWindow() != null ? getWindow().getDecorView() : null;
            if (decor != null) applyImmersiveFlags(decor);
            if (touchPad != null) applyImmersiveFlags(touchPad);
            syncOverlayVisibility();
        }
    }

    @Override
    protected void onPause() {
        if (touchPad != null) touchPad.resetAll();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (inputManager != null) {
            try { inputManager.unregisterInputDeviceListener(this); } catch (Throwable ignored) { }
        }
        dismissOverlay();
        super.onDestroy();
    }

    @Override
    public void onInputDeviceAdded(int deviceId) {
        updatePhysicalGamepadState();
    }

    @Override
    public void onInputDeviceRemoved(int deviceId) {
        updatePhysicalGamepadState();
    }

    @Override
    public void onInputDeviceChanged(int deviceId) {
        updatePhysicalGamepadState();
    }

    private void updatePhysicalGamepadState() {
        boolean now = detectPhysicalGamepad();
        if (now != hasPhysicalPad) {
            hasPhysicalPad = now;
            if (now && touchPad != null) touchPad.resetAll();
            syncOverlayVisibility();
        }
    }

    private void syncOverlayVisibility() {
        if (isFinishing() || isDestroyed() || overlayWindow == null) return;
        if (hasPhysicalPad) {
            dismissOverlay();
            return;
        }
        if (overlayWindow.isShowing()) return;
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor == null || decor.getWindowToken() == null) return;
        try {
            overlayWindow.showAtLocation(decor, Gravity.NO_GRAVITY, 0, 0);
        } catch (Throwable ignored) { }
    }

    private void dismissOverlay() {
        if (overlayWindow != null && overlayWindow.isShowing()) {
            try { overlayWindow.dismiss(); } catch (Throwable ignored) { }
        }
    }

    @SuppressWarnings("deprecation")
    private static void applyImmersiveFlags(View v) {
        v.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private static boolean isRealGamepad(InputDevice dev) {
        if (dev == null || dev.isVirtual()) return false;
        int src = dev.getSources();
        if ((src & InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD) return false;
        String name = dev.getName();
        if (name != null) {
            String low = name.toLowerCase(Locale.ROOT);
            if (low.contains("uinput") || low.contains("fpc") || low.contains("fingerprint")
                    || low.contains("goodix") || low.contains("silead") || low.contains("focaltech")
                    || low.contains("touchscreen") || low.contains("virtual") || low.contains("sensor")) {
                return false;
            }
        }
        boolean[] has = dev.hasKeys(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B);
        return has != null && has.length >= 2 && has[0] && has[1];
    }

    private static boolean detectPhysicalGamepad() {
        for (int id : InputDevice.getDeviceIds()) {
            if (isRealGamepad(InputDevice.getDevice(id))) return true;
        }
        return false;
    }
}
