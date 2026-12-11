package net.kdt.pojavlaunch.customcontrols.buttons;

import android.annotation.SuppressLint;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;

import net.kdt.pojavlaunch.LwjglGlfwKeycode;
import net.kdt.pojavlaunch.R;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.customcontrols.ControlData;
import net.kdt.pojavlaunch.customcontrols.ControlJoystickData;
import net.kdt.pojavlaunch.customcontrols.ControlLayout;
import net.kdt.pojavlaunch.customcontrols.handleview.EditControlSideDialog;

import org.lwjgl.glfw.CallbackBridge;

/**
 * Virtual WASD joystick.
 *
 * Self-contained view (no dependency on the JoystickView library internals):
 *  - keys are sent straight from onTouchEvent, no polling thread, so no added input delay
 *  - W/A/S/D are decided per axis with hysteresis, so diagonals are easy to hit and don't flicker
 *  - the view bounds are the TOUCH area, the visible circle is drawn a bit smaller inside it
 *  - the finger is tracked by pointer id: other fingers (jump, camera...) never disturb it,
 *    and dragging outside of the view keeps working
 *  - keys are always released on cancel / detach / hide, so W can never get stuck
 */
@SuppressLint("ViewConstructor")
public class ControlJoystick extends View implements ControlInterface {
    public final static int DIRECTION_FORWARD_LOCK = 8;

    // Keys
    private static final int KEY_FORWARD = LwjglGlfwKeycode.GLFW_KEY_W;
    private static final int KEY_BACKWARD = LwjglGlfwKeycode.GLFW_KEY_S;
    private static final int KEY_LEFT = LwjglGlfwKeycode.GLFW_KEY_A;
    private static final int KEY_RIGHT = LwjglGlfwKeycode.GLFW_KEY_D;
    private static final int KEY_FORWARD_LOCK = LwjglGlfwKeycode.GLFW_KEY_LEFT_CONTROL;

    // Geometry: the touch area is the whole view, the visible circle is smaller
    private static final float VISUAL_RATIO = 0.80f;
    private static final float KNOB_RATIO = 0.38f;

    // Input tuning (all relative to the travel distance of the knob)
    private static final float DEADZONE_ENTER = 0.20f;
    private static final float DEADZONE_EXIT = 0.14f;
    // sin(21deg) / sin(13deg): a second axis kicks in at ~21deg off-axis, drops at ~13deg
    private static final float AXIS_PRESS = 0.36f;
    private static final float AXIS_RELEASE = 0.22f;

    private static final float LOCK_EXTRA_DP = 44f;
    private static final long RETURN_ANIM_MS = 90L;
    private static final int INVALID_POINTER = -1;

    private ControlJoystickData mControlData;

    // Drawing
    private final Paint mBasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mKnobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mKnobRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int mAccentColor = Color.WHITE;

    // Geometry cache (px)
    private float mCenterX, mCenterY;
    private float mBaseRadius, mKnobRadius, mTravel, mLockExtra;

    // Touch state
    private int mPointerId = INVALID_POINTER;
    private float mOriginX, mOriginY;
    private float mKnobX, mKnobY;
    private boolean mEngaged = false;
    private boolean mFixedCenter = false;
    private boolean mForwardLockEnabled = false;
    private boolean mForwardLocked = false;

    // Key state
    private boolean mKeyForward, mKeyBackward, mKeyLeft, mKeyRight;

    // Knob "return to rest" animation
    private boolean mReturning = false;
    private long mReturnStart;
    private float mReturnFromX, mReturnFromY, mReturnToX, mReturnToY;

    public ControlJoystick(ControlLayout parent, ControlJoystickData data) {
        super(parent.getContext());
        setOutlineProvider(null);

        mBasePaint.setStyle(Paint.Style.FILL);
        mGlowPaint.setStyle(Paint.Style.FILL);
        mGlowPaint.setColor(Color.WHITE);
        mGlowPaint.setAlpha(22);
        mRingPaint.setStyle(Paint.Style.STROKE);
        mKnobPaint.setStyle(Paint.Style.FILL);
        mKnobRingPaint.setStyle(Paint.Style.STROKE);
        mKnobRingPaint.setStrokeWidth(Tools.dpToPx(1.5f));

        final TypedValue value = new TypedValue();
        if (getContext().getTheme().resolveAttribute(R.attr.colorAccent, value, true)) {
            mAccentColor = value.data;
        }

        mControlData = data;
        setProperties(preProcessProperties(data, parent));
        injectBehaviors();
    }

    private static void sendKey(int key, boolean isDown) {
        CallbackBridge.sendKeyPress(key, CallbackBridge.getCurrentMods(), isDown);
    }

    /* ------------------------------------------------------------------ */
    /* ControlInterface                                                     */
    /* ------------------------------------------------------------------ */

    @Override
    public View getControlView() {
        return this;
    }

    @Override
    public ControlData getProperties() {
        return mControlData;
    }

    @Override
    public void setProperties(ControlData properties, boolean changePos) {
        mControlData = (ControlJoystickData) properties;
        float size = Math.min(mControlData.getWidth(), mControlData.getHeight());
        mControlData.setWidth(size);
        mControlData.setHeight(size);
        mControlData.isHideable = true;
        ControlInterface.super.setProperties(properties, changePos);

        mFixedCenter = mControlData.absolute;
        mForwardLockEnabled = mControlData.forwardLock;
        if (!mForwardLockEnabled && mForwardLocked) unlockForward();
        invalidate();
    }

    @Override
    public void removeButton() {
        getControlLayoutParent().getLayout().mJoystickDataList.remove(getProperties());
        getControlLayoutParent().removeView(this);
    }

    @Override
    public void cloneButton() {
        ControlJoystickData data = new ControlJoystickData(mControlData);
        getControlLayoutParent().addJoystickButton(data);
    }

    /**
     * No GradientDrawable here: a square background would paint over the (larger) touch area.
     * The colors are applied to the paints instead and drawn as a circle in onDraw.
     */
    @Override
    public void setBackground() {
        ControlLayout layout = getControlLayoutParent();
        float layoutScale = layout != null ? layout.getLayoutScale() / 100f : 1f;
        float strokeWidth = Tools.dpToPx(getProperties().strokeWidth * layoutScale);

        mBasePaint.setColor(getProperties().bgColor);

        if (strokeWidth > 0.5f) {
            mRingPaint.setColor(getProperties().strokeColor);
            mRingPaint.setStrokeWidth(strokeWidth);
        } else {
            // Default look: a thin subtle ring so the stick stays visible on any background
            mRingPaint.setColor(Color.WHITE);
            mRingPaint.setAlpha(90);
            mRingPaint.setStrokeWidth(Tools.dpToPx(1.5f));
        }
        invalidate();
    }

    @Override
    public void sendKeyPresses(boolean isDown) {/*STUB since non swipeable*/ }

    @Override
    public void loadEditValues(EditControlSideDialog editControlPopup) {
        editControlPopup.loadJoystickValues(mControlData);
    }

    /* ------------------------------------------------------------------ */
    /* Layout                                                               */
    /* ------------------------------------------------------------------ */

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mCenterX = w / 2f;
        mCenterY = h / 2f;
        float half = Math.min(w, h) / 2f;
        mBaseRadius = half * VISUAL_RATIO;
        mKnobRadius = mBaseRadius * KNOB_RATIO;
        mTravel = mBaseRadius - mKnobRadius * 0.6f;
        mLockExtra = Tools.dpToPx(LOCK_EXTRA_DP);
    }

    @Override
    public boolean hasOverlappingRendering() {
        return false;
    }

    /* ------------------------------------------------------------------ */
    /* Touch handling                                                       */
    /* ------------------------------------------------------------------ */

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                // Already following a finger: never steal a second one
                if (mPointerId != INVALID_POINTER) return true;
                int index = event.getActionIndex();
                beginTracking(event.getPointerId(index), event.getX(index), event.getY(index));
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (mPointerId == INVALID_POINTER) return true;
                int index = event.findPointerIndex(mPointerId);
                if (index < 0) {
                    endTracking(true);
                    return true;
                }
                updateTracking(event.getX(index), event.getY(index));
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                if (event.getPointerId(event.getActionIndex()) == mPointerId) endTracking(false);
                return true;
            }

            case MotionEvent.ACTION_UP:
                endTracking(false);
                return true;

            case MotionEvent.ACTION_CANCEL:
                endTracking(true);
                return true;
        }
        return true;
    }

    private void beginTracking(int pointerId, float x, float y) {
        mPointerId = pointerId;
        mReturning = false;

        // Touching the stick again cancels the forward lock
        if (mForwardLocked) unlockForward();

        if (mFixedCenter) {
            // Absolute: the knob jumps to the finger, relative to the stick center
            mOriginX = mCenterX;
            mOriginY = mCenterY;
        } else {
            // Relative: wherever the finger lands inside the touch area becomes the center
            mOriginX = x;
            mOriginY = y;
        }

        ViewParent parent = getParent();
        if (parent != null) parent.requestDisallowInterceptTouchEvent(true);

        updateTracking(x, y);
    }

    private void updateTracking(float x, float y) {
        if (mTravel <= 0f) return;

        float dx = x - mOriginX;
        float dy = y - mOriginY;
        float dist = (float) Math.sqrt(dx * dx + dy * dy);

        // Forward lock: slide the finger well past the top of the ring, mostly straight up
        if (mForwardLockEnabled && !mForwardLocked
                && -dy > mTravel + mLockExtra && Math.abs(dx) < -dy * 0.5f) {
            lockForward();
        }

        // Knob follows the finger but stays inside the ring (works outside the view too)
        if (dist > mTravel) {
            float scale = mTravel / dist;
            mKnobX = dx * scale;
            mKnobY = dy * scale;
        } else {
            mKnobX = dx;
            mKnobY = dy;
        }

        mEngaged = (dist / mTravel) > (mEngaged ? DEADZONE_EXIT : DEADZONE_ENTER);

        boolean forward = false, backward = false, left = false, right = false;
        if (mEngaged) {
            // y grows downwards. Unit vector -> every axis is judged on the direction only
            float ux = dx / dist;
            float uy = dy / dist;
            forward = axisActive(mKeyForward, -uy);
            backward = axisActive(mKeyBackward, uy);
            left = axisActive(mKeyLeft, -ux);
            right = axisActive(mKeyRight, ux);
        }
        if (mForwardLocked) {
            forward = true;
            backward = false;
        }

        applyKeys(forward, backward, left, right);
        invalidate();
    }

    private static boolean axisActive(boolean currentlyPressed, float component) {
        return component > (currentlyPressed ? AXIS_RELEASE : AXIS_PRESS);
    }

    private void endTracking(boolean cancelled) {
        if (mPointerId == INVALID_POINTER) return;
        mPointerId = INVALID_POINTER;
        mEngaged = false;

        ViewParent parent = getParent();
        if (parent != null) parent.requestDisallowInterceptTouchEvent(false);

        if (cancelled) {
            releaseAll();
            return;
        }

        if (mForwardLocked) {
            applyKeys(true, false, false, false);
            startReturn(0, -mTravel);
        } else {
            applyKeys(false, false, false, false);
            startReturn(0, 0);
        }
    }

    /* ------------------------------------------------------------------ */
    /* Keys                                                                 */
    /* ------------------------------------------------------------------ */

    /** Releases first, then presses, so opposite keys never overlap. */
    private void applyKeys(boolean forward, boolean backward, boolean left, boolean right) {
        if (mKeyForward && !forward) sendKey(KEY_FORWARD, false);
        if (mKeyBackward && !backward) sendKey(KEY_BACKWARD, false);
        if (mKeyLeft && !left) sendKey(KEY_LEFT, false);
        if (mKeyRight && !right) sendKey(KEY_RIGHT, false);

        if (!mKeyForward && forward) sendKey(KEY_FORWARD, true);
        if (!mKeyBackward && backward) sendKey(KEY_BACKWARD, true);
        if (!mKeyLeft && left) sendKey(KEY_LEFT, true);
        if (!mKeyRight && right) sendKey(KEY_RIGHT, true);

        mKeyForward = forward;
        mKeyBackward = backward;
        mKeyLeft = left;
        mKeyRight = right;
    }

    private void lockForward() {
        mForwardLocked = true;
        sendKey(KEY_FORWARD_LOCK, true);
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
    }

    private void unlockForward() {
        mForwardLocked = false;
        sendKey(KEY_FORWARD_LOCK, false);
        if (mPointerId == INVALID_POINTER) {
            applyKeys(false, false, false, false);
            startReturn(0, 0);
        }
    }

    /** Safety net: nothing stays pressed once the stick is gone, hidden or cancelled. */
    private void releaseAll() {
        // A finger was still being tracked: give touch interception back to the parent first
        if (mPointerId != INVALID_POINTER) {
            ViewParent parent = getParent();
            if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
        }
        mPointerId = INVALID_POINTER;
        mEngaged = false;
        if (mForwardLocked) {
            mForwardLocked = false;
            sendKey(KEY_FORWARD_LOCK, false);
        }
        applyKeys(false, false, false, false);
        mKnobX = 0;
        mKnobY = 0;
        mReturning = false;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        releaseAll();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) releaseAll();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) releaseAll();
    }

    /* ------------------------------------------------------------------ */
    /* Drawing                                                              */
    /* ------------------------------------------------------------------ */

    private void startReturn(float toX, float toY) {
        mReturnFromX = mKnobX;
        mReturnFromY = mKnobY;
        mReturnToX = toX;
        mReturnToY = toY;
        mReturnStart = SystemClock.uptimeMillis();
        mReturning = true;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mBaseRadius <= 0f) return;

        if (mReturning) {
            float t = (SystemClock.uptimeMillis() - mReturnStart) / (float) RETURN_ANIM_MS;
            if (t >= 1f) {
                mKnobX = mReturnToX;
                mKnobY = mReturnToY;
                mReturning = false;
            } else {
                float e = 1f - (1f - t) * (1f - t);
                mKnobX = mReturnFromX + (mReturnToX - mReturnFromX) * e;
                mKnobY = mReturnFromY + (mReturnToY - mReturnFromY) * e;
                postInvalidateOnAnimation();
            }
        }

        boolean active = mPointerId != INVALID_POINTER;

        // Base
        canvas.drawCircle(mCenterX, mCenterY, mBaseRadius, mBasePaint);
        if (active) canvas.drawCircle(mCenterX, mCenterY, mBaseRadius, mGlowPaint);
        canvas.drawCircle(mCenterX, mCenterY, mBaseRadius - mRingPaint.getStrokeWidth() / 2f, mRingPaint);

        // Knob
        mKnobPaint.setColor(Color.WHITE);
        mKnobPaint.setAlpha(active || mForwardLocked ? 215 : 140);
        mKnobRingPaint.setColor(mForwardLocked ? mAccentColor : Color.WHITE);
        mKnobRingPaint.setAlpha(mForwardLocked ? 255 : 110);

        float knobX = mCenterX + mKnobX;
        float knobY = mCenterY + mKnobY;
        canvas.drawCircle(knobX, knobY, mKnobRadius, mKnobPaint);
        canvas.drawCircle(knobX, knobY, mKnobRadius, mKnobRingPaint);
    }
}
