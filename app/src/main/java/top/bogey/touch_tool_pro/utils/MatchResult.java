package top.bogey.touch_tool_pro.utils;

import android.graphics.Rect;

/**
 * Match result returned by the native image matcher. [rect] is relative
 * to the searched bitmap; [value] is the similarity in percent (0..100).
 */
public class MatchResult {
    public Rect rect;
    public int value;

    public MatchResult(double d3, int i3, int i4, int i5, int i6) {
        this.value = (int) Math.round(d3 * 100.0d);
        this.rect = new Rect(i3, i4, i5 + i3, i6 + i4);
    }

    public int getValue() {
        return this.value;
    }
}
