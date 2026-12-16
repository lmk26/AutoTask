package top.bogey.touch_tool_pro.utils;

import android.graphics.Bitmap;
import android.graphics.Rect;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Image matching engine backed by libnative.so (OpenCV). The package and
 * class name must stay as-is: the JNI symbols
 * (Java_top_bogey_touch_tool_pro_utils_DisplayUtils_*) are bound to this
 * exact class name.
 *
 * Ported from the reference app for image finding support.
 */
public abstract class DisplayUtils {

    static {
        System.loadLibrary("native");
    }

    public static native List<MatchResult> nativeMatchAllTemplate(Bitmap bitmap, Bitmap bitmap2, int i3);

    public static native List<MatchResult> nativeMatchColor(Bitmap bitmap, int[] iArr, int i3);

    public static native MatchResult nativeMatchTemplate(Bitmap bitmap, Bitmap bitmap2);

    /**
     * Color matching: returns a list of hit rects sorted by similarity
     * (descending), already offset to the search area origin.
     */
    public static synchronized ArrayList l(Bitmap bitmap, int[] iArr, Rect rect, int i3) {
        Bitmap bitmap2;
        if (bitmap == null) {
            return null;
        }
        if (rect.isEmpty()) {
            bitmap2 = null;
        } else {
            bitmap = p(bitmap, rect);
            if (bitmap == null) {
                return null;
            }
            bitmap2 = bitmap;
        }
        List<MatchResult> listNativeMatchColor = nativeMatchColor(bitmap, iArr, i3);
        if (bitmap2 != null) {
            bitmap2.recycle();
        }
        if (listNativeMatchColor == null) {
            return null;
        }
        listNativeMatchColor.sort(Comparator.comparingInt(MatchResult::getValue));
        ArrayList<Rect> arrayList = new ArrayList<>();
        for (int size = listNativeMatchColor.size() - 1; size >= 0; size--) {
            MatchResult matchResult = listNativeMatchColor.get(size);
            matchResult.rect.offset(rect.left, rect.top);
            arrayList.add(matchResult.rect);
        }
        return arrayList;
    }

    /**
     * Template matching with a similarity threshold. Returns the hit rect
     * (offset to the search area origin) or null when below the threshold.
     */
    public static synchronized Rect m(Bitmap bitmap, Bitmap bitmap2, int i3, Rect rect) {
        MatchResult matchResultN = n(bitmap, bitmap2, rect);
        if (matchResultN == null) {
            return null;
        }
        if (Math.min(100, i3) > matchResultN.value) {
            return null;
        }
        matchResultN.rect.offset(rect.left, rect.top);
        return matchResultN.rect;
    }

    /**
     * Single template matching within an optional search area. Returns the
     * raw match result (rect relative to the searched bitmap).
     */
    public static synchronized MatchResult n(Bitmap bitmap, Bitmap bitmap2, Rect rect) {
        Bitmap bitmap3 = null;
        if (bitmap == null || bitmap2 == null) {
            return null;
        }
        if (!rect.isEmpty()) {
            bitmap = p(bitmap, rect);
            if (bitmap == null) {
                return null;
            }
            bitmap3 = bitmap;
        }
        MatchResult matchResultNativeMatchTemplate = nativeMatchTemplate(bitmap, bitmap2);
        if (bitmap3 != null) {
            bitmap3.recycle();
        }
        return matchResultNativeMatchTemplate;
    }

    /**
     * Crops a region from the bitmap.
     */
    public static Bitmap p(Bitmap bitmap, Rect rect) {
        if (bitmap == null) {
            return null;
        }
        try {
            return Bitmap.createBitmap(bitmap, rect.left, rect.top, rect.width(), rect.height());
        } catch (Throwable t) {
            return null;
        }
    }
}
