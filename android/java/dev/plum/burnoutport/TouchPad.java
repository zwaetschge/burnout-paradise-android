package dev.plum.burnoutport;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/**
 * Multi-touch racing gamepad overlay for Burnout Paradise.
 *
 * Drives the native XInput/DirectInput port_gamepad_state directly so steering,
 * throttle (RT), brake (LT), boost (A), and handbrake (X) can all be held
 * simultaneously with multiple fingers. Supports both Left/Right direction
 * buttons (default) and a floating analog stick via a 1-tap top-left toggle.
 */
final class TouchPad extends View {
    // Matches PORT_PAD_* bit positions in android/jni/port_host_api.h
    static final int BIT_DPAD_UP        = 1 << 0;
    static final int BIT_DPAD_DOWN      = 1 << 1;
    static final int BIT_DPAD_LEFT      = 1 << 2;
    static final int BIT_DPAD_RIGHT     = 1 << 3;
    static final int BIT_START          = 1 << 4;
    static final int BIT_BACK           = 1 << 5;
    static final int BIT_LEFT_SHOULDER  = 1 << 8;
    static final int BIT_RIGHT_SHOULDER = 1 << 9;
    static final int BIT_A              = 1 << 10;
    static final int BIT_B              = 1 << 11;
    static final int BIT_X              = 1 << 12;
    static final int BIT_Y              = 1 << 13;

    // Matches PORT_GU_INPUT_TOUCH_* in android/jni/port_host_api.h
    static final int TOUCH_DOWN = 0;
    static final int TOUCH_UP   = 1;
    static final int TOUCH_MOVE = 2;

    interface Sink {
        void onPadState(int buttons, float lt, float rt, float lx, float ly);
        void onPassthroughTouch(int type, int x, int y);
    }

    private static final String PREF_NAME = "burnout_touch";
    private static final String PREF_STEER_BUTTONS = "steer_buttons";

    private static final int KIND_BUTTON  = 0;
    private static final int KIND_GAS     = 1;
    private static final int KIND_BRAKE   = 2;
    private static final int KIND_STEER_L = 3;
    private static final int KIND_STEER_R = 4;
    private static final int KIND_STEER_U = 5;
    private static final int KIND_STEER_D = 6;
    private static final int KIND_TOGGLE_MODE = 7;
    private static final int KIND_TOGGLE_VIS  = 8;

    private static final class Ctrl {
        final String label;
        final int bit;
        final int kind;
        final int accent;
        final boolean pill;
        final RectF rect = new RectF();
        boolean down;

        Ctrl(String label, int bit, int kind, int accent, boolean pill) {
            this.label = label;
            this.bit = bit;
            this.kind = kind;
            this.accent = accent;
            this.pill = pill;
        }
    }

    private final Sink sink;
    private final SharedPreferences prefs;
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean steerButtons;
    private boolean userHidden;

    // Right-side controls + top bar
    private final Ctrl btnGas;
    private final Ctrl btnBrake;
    private final Ctrl btnBoost;
    private final Ctrl btnDrift;
    private final Ctrl btnB;
    private final Ctrl btnCam;
    private final Ctrl btnLb;
    private final Ctrl btnRb;
    private final Ctrl btnMap;
    private final Ctrl btnStart;
    private final Ctrl btnMode;
    private final Ctrl btnVis;
    // Left-side direction buttons (active when steerButtons == true)
    private final Ctrl btnLeft;
    private final Ctrl btnRight;
    private final Ctrl btnUp;
    private final Ctrl btnDown;

    private final Ctrl[] allCtrls;

    // Per-pointer tracking (up to 12 simultaneous pointers, zero allocation)
    private static final int MAX_PTRS = 12;
    private final int[] ptrIds = new int[MAX_PTRS];
    private final Ctrl[] ptrCtrl = new Ctrl[MAX_PTRS];
    private final boolean[] ptrPassthrough = new boolean[MAX_PTRS];

    // Floating analog stick state (when steerButtons == false)
    private int stickPtrId = -1;
    private float stickCx, stickCy, stickDx, stickDy, stickRadius;
    private float stickHomeX, stickHomeY;

    // Last pushed state to avoid redundant JNI traffic
    private int lastButtons = -1;
    private float lastLt = -1f, lastRt = -1f, lastLx = -2f, lastLy = -2f;

    TouchPad(Context ctx, Sink sink) {
        super(ctx);
        this.sink = sink;
        this.prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        this.steerButtons = prefs.getBoolean(PREF_STEER_BUTTONS, true);

        for (int i = 0; i < MAX_PTRS; i++) ptrIds[i] = -1;

        btnGas   = new Ctrl(ctx.getString(R.string.pad_gas),       0,                KIND_GAS,         0xFF2ECC71, true);
        btnBrake = new Ctrl(ctx.getString(R.string.pad_brake),     0,                KIND_BRAKE,       0xFFE74C3C, true);
        btnBoost = new Ctrl(ctx.getString(R.string.pad_boost),     BIT_A,            KIND_BUTTON,      0xFFF39C12, false);
        btnDrift = new Ctrl(ctx.getString(R.string.pad_handbrake), BIT_X,            KIND_BUTTON,      0xFF3498DB, false);
        btnB     = new Ctrl("B",                                   BIT_B,            KIND_BUTTON,      0xFFE67E22, false);
        btnCam   = new Ctrl(ctx.getString(R.string.pad_cam),       BIT_Y,            KIND_BUTTON,      0xFF9B59B6, false);
        btnLb    = new Ctrl("LB",                                  BIT_LEFT_SHOULDER,  KIND_BUTTON,    0xFFBDC3C7, true);
        btnRb    = new Ctrl("RB",                                  BIT_RIGHT_SHOULDER, KIND_BUTTON,    0xFFBDC3C7, true);
        btnMap   = new Ctrl(ctx.getString(R.string.pad_map),       BIT_BACK,         KIND_BUTTON,      0xFFBDC3C7, true);
        btnStart = new Ctrl("\u2630",                              BIT_START,        KIND_BUTTON,      0xFFBDC3C7, true);
        btnMode  = new Ctrl("\u25C0\u25B6",                        0,                KIND_TOGGLE_MODE, 0xFF95A5A6, true);
        btnVis   = new Ctrl("\u25CE",                              0,                KIND_TOGGLE_VIS,  0xFF95A5A6, true);

        btnLeft  = new Ctrl("\u25C0",                              0,                KIND_STEER_L,     0xFFECF0F1, true);
        btnRight = new Ctrl("\u25B6",                              0,                KIND_STEER_R,     0xFFECF0F1, true);
        btnUp    = new Ctrl("\u25B2",                              BIT_DPAD_UP,      KIND_STEER_U,     0xFFBDC3C7, true);
        btnDown  = new Ctrl("\u25BC",                              BIT_DPAD_DOWN,    KIND_STEER_D,     0xFFBDC3C7, true);

        allCtrls = new Ctrl[] {
            btnGas, btnBrake, btnBoost, btnDrift, btnB, btnCam,
            btnLb, btnRb, btnMap, btnStart, btnMode, btnVis,
            btnLeft, btnRight, btnUp, btnDown
        };

        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setFakeBoldText(true);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        float dp = getResources().getDisplayMetrics().density;
        float u = Math.min(w / 14.0f, h / 7.2f);
        float marginX = Math.max(18f * dp, w * 0.032f);
        float marginBot = Math.max(18f * dp, h * 0.055f);
        float marginTop = Math.max(12f * dp, h * 0.032f);

        // Top bar (compact, non-intrusive)
        float topH = u * 0.56f;
        float topW = u * 0.96f;
        float gap = u * 0.16f;
        btnMode.rect.set(marginX, marginTop, marginX + topW, marginTop + topH);
        btnLb.rect.set(btnMode.rect.right + gap, marginTop, btnMode.rect.right + gap + topW, marginTop + topH);

        btnVis.rect.set(w - marginX - topH * 1.15f, marginTop, w - marginX, marginTop + topH);
        btnRb.rect.set(btnVis.rect.left - gap - topW, marginTop, btnVis.rect.left - gap, marginTop + topH);

        float midX = w * 0.5f;
        btnMap.rect.set(midX - topW - gap * 0.6f, marginTop, midX - gap * 0.6f, marginTop + topH);
        btnStart.rect.set(midX + gap * 0.6f, marginTop, midX + gap * 0.6f + topW, marginTop + topH);

        // Left side: steering buttons + analog stick home
        float steerW = u * 1.55f;
        float steerH = u * 1.35f;
        float steerGap = u * 0.22f;
        float leftBaseY = h - marginBot - steerH;
        btnLeft.rect.set(marginX, leftBaseY, marginX + steerW, leftBaseY + steerH);
        btnRight.rect.set(btnLeft.rect.right + steerGap, leftBaseY, btnLeft.rect.right + steerGap + steerW, leftBaseY + steerH);

        float udW = u * 0.90f;
        float udH = u * 0.62f;
        float udCenterX = (btnLeft.rect.left + btnRight.rect.right) * 0.5f;
        btnDown.rect.set(udCenterX - udW * 0.5f, leftBaseY - udH - gap * 0.7f, udCenterX + udW * 0.5f, leftBaseY - gap * 0.7f);
        btnUp.rect.set(udCenterX - udW * 0.5f, btnDown.rect.top - udH - gap * 0.45f, udCenterX + udW * 0.5f, btnDown.rect.top - gap * 0.45f);

        stickRadius = u * 1.15f;
        float padEdge = Math.max(8f * dp, u * 0.14f);
        stickHomeX = Math.max(udCenterX, marginX + stickRadius + padEdge);
        stickHomeY = Math.min(leftBaseY + steerH * 0.45f, h - marginBot - stickRadius - padEdge);
        stickHomeY = Math.max(stickHomeY, marginTop + topH + stickRadius + padEdge);
        if (stickPtrId < 0) {
            stickCx = stickHomeX;
            stickCy = stickHomeY;
        }

        // Right side: big ergonomic pedals (BRAKE + GAS) + BOOST/DRIFT/B/CAM
        float pedalW = u * 1.55f;
        float pedalH = u * 1.45f;
        float pedalGap = u * 0.24f;
        float rightBaseY = h - marginBot - pedalH;
        btnGas.rect.set(w - marginX - pedalW, rightBaseY, w - marginX, rightBaseY + pedalH);
        btnBrake.rect.set(btnGas.rect.left - pedalGap - pedalW, rightBaseY, btnGas.rect.left - pedalGap, rightBaseY + pedalH);

        float actD = u * 1.16f;
        float boostCx = btnGas.rect.centerX() - u * 0.08f;
        float boostCy = btnGas.rect.top - actD * 0.62f;
        btnBoost.rect.set(boostCx - actD * 0.5f, boostCy - actD * 0.5f, boostCx + actD * 0.5f, boostCy + actD * 0.5f);

        float driftCx = btnBrake.rect.centerX() + u * 0.05f;
        float driftCy = btnBrake.rect.top - actD * 0.62f;
        btnDrift.rect.set(driftCx - actD * 0.5f, driftCy - actD * 0.5f, driftCx + actD * 0.5f, driftCy + actD * 0.5f);

        float smD = u * 0.86f;
        float bCx = btnGas.rect.right - smD * 0.48f;
        float bCy = btnBoost.rect.top - smD * 0.62f;
        btnB.rect.set(bCx - smD * 0.5f, bCy - smD * 0.5f, bCx + smD * 0.5f, bCy + smD * 0.5f);

        float camCx = btnDrift.rect.centerX();
        float camCy = btnDrift.rect.top - smD * 0.62f;
        btnCam.rect.set(camCx - smD * 0.5f, camCy - smD * 0.5f, camCx + smD * 0.5f, camCy + smD * 0.5f);

        strokePaint.setStrokeWidth(Math.max(2f, dp * 1.6f));
    }

    private boolean isCtrlVisible(Ctrl c) {
        if (c == btnVis) return true;
        if (userHidden) return false;
        if (c == btnLeft || c == btnRight || c == btnUp || c == btnDown) return steerButtons;
        return true;
    }

    private Ctrl hitTest(float x, float y) {
        float pad = Math.min(getWidth(), getHeight()) * 0.015f;
        for (Ctrl c : allCtrls) {
            if (!isCtrlVisible(c)) continue;
            if (x >= c.rect.left - pad && x <= c.rect.right + pad &&
                y >= c.rect.top - pad && y <= c.rect.bottom + pad) {
                return c;
            }
        }
        return null;
    }

    private int findSlot(int ptrId) {
        for (int i = 0; i < MAX_PTRS; i++) if (ptrIds[i] == ptrId) return i;
        return -1;
    }

    private int allocSlot(int ptrId) {
        int s = findSlot(ptrId);
        if (s >= 0) return s;
        for (int i = 0; i < MAX_PTRS; i++) {
            if (ptrIds[i] == -1) {
                ptrIds[i] = ptrId;
                return i;
            }
        }
        return -1;
    }

    private void releaseSlot(int slot) {
        if (slot < 0) return;
        ptrIds[slot] = -1;
        ptrCtrl[slot] = null;
        ptrPassthrough[slot] = false;
    }

    private void recomputeAndPush() {
        for (Ctrl c : allCtrls) c.down = false;
        for (int i = 0; i < MAX_PTRS; i++) {
            if (ptrIds[i] != -1 && ptrCtrl[i] != null) {
                ptrCtrl[i].down = true;
            }
        }

        int buttons = 0;
        for (Ctrl c : allCtrls) {
            if (c.down && c.bit != 0) buttons |= c.bit;
        }

        float rt = btnGas.down ? 1.0f : 0.0f;
        float lt = btnBrake.down ? 1.0f : 0.0f;
        float lx = 0.0f;
        float ly = 0.0f;

        if (steerButtons) {
            if (btnLeft.down && !btnRight.down) lx = -1.0f;
            else if (btnRight.down && !btnLeft.down) lx = 1.0f;
            if (btnUp.down && !btnDown.down) ly = -1.0f;
            else if (btnDown.down && !btnUp.down) ly = 1.0f;
        } else if (stickPtrId >= 0 && stickRadius > 1f) {
            lx = Math.max(-1.0f, Math.min(1.0f, stickDx / stickRadius));
            ly = Math.max(-1.0f, Math.min(1.0f, stickDy / stickRadius));
        }

        if (buttons != lastButtons || lt != lastLt || rt != lastRt || lx != lastLx || ly != lastLy) {
            lastButtons = buttons;
            lastLt = lt;
            lastRt = rt;
            lastLx = lx;
            lastLy = ly;
            sink.onPadState(buttons, lt, rt, lx, ly);
        }
        invalidate();
    }

    void resetAll() {
        for (int i = 0; i < MAX_PTRS; i++) releaseSlot(i);
        stickPtrId = -1;
        stickDx = 0f;
        stickDy = 0f;
        stickCx = stickHomeX;
        stickCy = stickHomeY;
        recomputeAndPush();
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        int idx = ev.getActionIndex();
        int ptrId = ev.getPointerId(idx);

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                float x = ev.getX(idx);
                float y = ev.getY(idx);
                Ctrl hit = hitTest(x, y);
                if (hit == btnVis) {
                    userHidden = !userHidden;
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    if (userHidden) resetAll();
                    else invalidate();
                    return true;
                }
                if (hit == btnMode) {
                    steerButtons = !steerButtons;
                    prefs.edit().putBoolean(PREF_STEER_BUTTONS, steerButtons).apply();
                    stickPtrId = -1;
                    stickDx = stickDy = 0f;
                    stickCx = stickHomeX;
                    stickCy = stickHomeY;
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    recomputeAndPush();
                    return true;
                }
                if (hit != null) {
                    int slot = allocSlot(ptrId);
                    if (slot >= 0) {
                        ptrCtrl[slot] = hit;
                        ptrPassthrough[slot] = false;
                    }
                    recomputeAndPush();
                    return true;
                }
                // Floating analog stick on left half when analog mode is selected
                if (!userHidden && !steerButtons && stickPtrId < 0 && x < getWidth() * 0.45f && y > getHeight() * 0.22f) {
                    float padEdge = stickRadius + getResources().getDisplayMetrics().density * 6f;
                    stickPtrId = ptrId;
                    stickCx = Math.max(padEdge, Math.min(getWidth() * 0.45f, x));
                    stickCy = Math.max(padEdge, Math.min(getHeight() - padEdge, y));
                    stickDx = 0f;
                    stickDy = 0f;
                    recomputeAndPush();
                    return true;
                }
                // Empty upper-screen tap passes through to menu/splash tap handler
                if (y < getHeight() * 0.55f) {
                    int slot = allocSlot(ptrId);
                    if (slot >= 0) {
                        ptrCtrl[slot] = null;
                        ptrPassthrough[slot] = true;
                    }
                    sink.onPassthroughTouch(TOUCH_DOWN, (int) x, (int) y);
                }
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                int count = ev.getPointerCount();
                boolean changed = false;
                for (int p = 0; p < count; p++) {
                    int id = ev.getPointerId(p);
                    float x = ev.getX(p);
                    float y = ev.getY(p);
                    if (id == stickPtrId) {
                        float dx = x - stickCx;
                        float dy = y - stickCy;
                        float dist = (float) Math.hypot(dx, dy);
                        if (dist > stickRadius && dist > 1f) {
                            float s = stickRadius / dist;
                            dx *= s;
                            dy *= s;
                        }
                        stickDx = dx;
                        stickDy = dy;
                        changed = true;
                        continue;
                    }
                    int slot = findSlot(id);
                    if (slot < 0) continue;
                    if (ptrPassthrough[slot]) {
                        sink.onPassthroughTouch(TOUCH_MOVE, (int) x, (int) y);
                        continue;
                    }
                    Ctrl cur = ptrCtrl[slot];
                    if (cur != null) {
                        // Allow smooth thumb slide between Left<->Right steering and Gas<->Brake pedals
                        if (cur == btnLeft || cur == btnRight) {
                            Ctrl next = (x < (btnLeft.rect.right + btnRight.rect.left) * 0.5f) ? btnLeft : btnRight;
                            if (next != cur) { ptrCtrl[slot] = next; changed = true; }
                        } else if (cur == btnGas || cur == btnBrake) {
                            Ctrl next = (x < (btnBrake.rect.right + btnGas.rect.left) * 0.5f) ? btnBrake : btnGas;
                            if (next != cur) { ptrCtrl[slot] = next; changed = true; }
                        }
                    }
                }
                if (changed) recomputeAndPush();
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                if (ptrId == stickPtrId) {
                    stickPtrId = -1;
                    stickDx = 0f;
                    stickDy = 0f;
                    stickCx = stickHomeX;
                    stickCy = stickHomeY;
                    recomputeAndPush();
                    return true;
                }
                int slot = findSlot(ptrId);
                if (slot >= 0) {
                    boolean pt = ptrPassthrough[slot];
                    float x = ev.getX(idx);
                    float y = ev.getY(idx);
                    releaseSlot(slot);
                    if (pt) sink.onPassthroughTouch(TOUCH_UP, (int) x, (int) y);
                    else recomputeAndPush();
                }
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                resetAll();
                return true;
        }
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (getWidth() <= 0 || getHeight() <= 0) return;

        // Draw floating analog stick when in analog mode
        if (!userHidden && !steerButtons && stickRadius > 1f) {
            fillPaint.setColor(stickPtrId >= 0 ? 0x36FFFFFF : 0x1EFFFFFF);
            strokePaint.setColor(stickPtrId >= 0 ? 0xCCFFFFFF : 0x66FFFFFF);
            canvas.drawCircle(stickCx, stickCy, stickRadius, fillPaint);
            canvas.drawCircle(stickCx, stickCy, stickRadius, strokePaint);
            fillPaint.setColor(stickPtrId >= 0 ? 0x99FFFFFF : 0x55FFFFFF);
            canvas.drawCircle(stickCx + stickDx, stickCy + stickDy, stickRadius * 0.42f, fillPaint);
        }

        for (Ctrl c : allCtrls) {
            if (!isCtrlVisible(c)) continue;
            String label = c.label;
            if (c == btnMode) label = steerButtons ? "\u25C0\u25B6" : "\u25CE";
            if (c == btnVis)  label = userHidden ? "+" : "\u2212";

            int rgb = c.accent & 0x00FFFFFF;
            int fillAlpha   = c.down ? 0x7A : (c == btnVis && userHidden ? 0x22 : 0x2C);
            int strokeAlpha = c.down ? 0xEE : (c == btnVis && userHidden ? 0x44 : 0x88);
            int textAlpha   = c.down ? 0xFF : (c == btnVis && userHidden ? 0x66 : 0xCC);

            fillPaint.setColor((fillAlpha << 24) | rgb);
            strokePaint.setColor((strokeAlpha << 24) | rgb);
            textPaint.setColor((textAlpha << 24) | 0xFFFFFF);

            if (c.pill) {
                float r = Math.min(c.rect.width(), c.rect.height()) * 0.28f;
                canvas.drawRoundRect(c.rect, r, r, fillPaint);
                canvas.drawRoundRect(c.rect, r, r, strokePaint);
            } else {
                float r = Math.min(c.rect.width(), c.rect.height()) * 0.5f;
                canvas.drawCircle(c.rect.centerX(), c.rect.centerY(), r, fillPaint);
                canvas.drawCircle(c.rect.centerX(), c.rect.centerY(), r, strokePaint);
            }

            float minDim = Math.min(c.rect.width(), c.rect.height());
            float ts = label.length() <= 2 ? minDim * 0.40f : minDim * 0.26f;
            textPaint.setTextSize(ts);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float ty = c.rect.centerY() - (fm.ascent + fm.descent) * 0.5f;
            canvas.drawText(label, c.rect.centerX(), ty, textPaint);
        }
    }
}
