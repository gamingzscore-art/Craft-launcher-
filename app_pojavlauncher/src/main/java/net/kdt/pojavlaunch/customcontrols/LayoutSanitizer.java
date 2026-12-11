package net.kdt.pojavlaunch.customcontrols;

import net.kdt.pojavlaunch.LwjglGlfwKeycode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

public class LayoutSanitizer {

    private static boolean isSaneData(ControlData controlData, boolean[] madeChanges) {
        if (controlData == null) return false;

        float width = controlData.getWidth();
        float height = controlData.getHeight();
        controlData.setWidth(controlData.getWidth());
        controlData.setHeight(controlData.getHeight());
        if (controlData instanceof ControlJoystickData) {
            float size = Math.min(controlData.getWidth(), controlData.getHeight());
            controlData.setWidth(size);
            controlData.setHeight(size);
        }
        if (width != controlData.getWidth() || height != controlData.getHeight()) madeChanges[0] = true;

        if (controlData.keycodes == null) {
            controlData.keycodes = new int[4];
            java.util.Arrays.fill(controlData.keycodes, LwjglGlfwKeycode.GLFW_KEY_UNKNOWN);
            madeChanges[0] = true;
        } else if (controlData.keycodes.length != 4) {
            int[] keycodes = new int[4];
            java.util.Arrays.fill(keycodes, LwjglGlfwKeycode.GLFW_KEY_UNKNOWN);
            System.arraycopy(controlData.keycodes, 0, keycodes, 0, Math.min(controlData.keycodes.length, keycodes.length));
            controlData.keycodes = keycodes;
            madeChanges[0] = true;
        }

        try {
            controlData.insertDynamicPos(controlData.dynamicX);
            controlData.insertDynamicPos(controlData.dynamicY);
            return true;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean isSaneEntry(Object dataEntry, boolean[] madeChanges) {
        if (dataEntry instanceof ControlData) {
            return isSaneData((ControlData) dataEntry, madeChanges);
        }
        if (!(dataEntry instanceof ControlDrawerData)) return false;

        ControlDrawerData drawer = (ControlDrawerData) dataEntry;
        if (!isSaneData(drawer.properties, madeChanges) || drawer.buttonProperties == null) return false;
        if (drawer.orientation == null) {
            drawer.orientation = ControlDrawerData.Orientation.LEFT;
            madeChanges[0] = true;
        }

        Iterator<ControlData> buttons = drawer.buttonProperties.iterator();
        while (buttons.hasNext()) {
            if (!isSaneData(buttons.next(), madeChanges)) {
                buttons.remove();
                madeChanges[0] = true;
            }
        }
        return true;
    }

    private static boolean sanitizeList(List<?> controlDataList) {
        boolean madeChanges = false;
        Iterator<?> iterator = controlDataList.iterator();
        while(iterator.hasNext()) {
            Object entry = iterator.next();
            boolean[] entryChanges = {false};
            if (!isSaneEntry(entry, entryChanges)) {
                madeChanges = true;
                iterator.remove();
            }
            if (entryChanges[0]) madeChanges = true;
        }
        return madeChanges;
    }

    /**
     * Check all buttons in a control layout and ensure they're sane (contain values valid enough
     * to be displayed properly). Removes any buttons deemed not sane.
     * @param controls the original control layout.
     * @return whether the sanitization process made any changes to the layout
     */
    public static boolean sanitizeLayout(CustomControls controls) {
        if (controls == null) return false;

        boolean madeChanges = false;
        if (controls.mControlDataList == null) {
            controls.mControlDataList = new ArrayList<>();
            madeChanges = true;
        }
        if (controls.mDrawerDataList == null) {
            controls.mDrawerDataList = new ArrayList<>();
            madeChanges = true;
        }
        if (controls.mJoystickDataList == null) {
            controls.mJoystickDataList = new ArrayList<>();
            madeChanges = true;
        }

        if (sanitizeList(controls.mControlDataList)) madeChanges = true;
        if(sanitizeList(controls.mDrawerDataList)) madeChanges = true;
        if(sanitizeList(controls.mJoystickDataList)) madeChanges = true;
        return madeChanges;
    }
}
