package com.blockblast.bot;

import android.content.Context;
import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

/**
 * Loads bundled Google Fonts Poppins TTF assets and applies clean geometric typography
 * across MainActivity and the floating overlay without requiring AndroidX/aapt2.
 */
public final class UiFonts {

    private static Typeface regular;
    private static Typeface medium;
    private static Typeface semiBold;

    private UiFonts() {}

    public static synchronized void init(Context ctx) {
        if (ctx == null || regular != null) return;
        try {
            regular = Typeface.createFromAsset(ctx.getAssets(), "fonts/Poppins-Regular.ttf");
            medium = Typeface.createFromAsset(ctx.getAssets(), "fonts/Poppins-Medium.ttf");
            semiBold = Typeface.createFromAsset(ctx.getAssets(), "fonts/Poppins-SemiBold.ttf");
        } catch (Throwable ignored) {
            regular = Typeface.SANS_SERIF;
            medium = Typeface.SANS_SERIF;
            semiBold = Typeface.DEFAULT_BOLD;
        }
    }

    public static Typeface regular(Context ctx) {
        init(ctx);
        return regular;
    }

    public static Typeface medium(Context ctx) {
        init(ctx);
        return medium;
    }

    public static Typeface semiBold(Context ctx) {
        init(ctx);
        return semiBold;
    }

    /** Recursively apply Poppins to a view tree (skips explicit monospace log views). */
    public static void applyTree(Context ctx, View root) {
        if (root == null) return;
        init(ctx);
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                applyTree(ctx, vg.getChildAt(i));
            }
        } else if (root instanceof Button) {
            ((Button) root).setTypeface(medium);
        } else if (root instanceof TextView) {
            TextView tv = (TextView) root;
            if (tv.getId() == R.id.tvLog) return;
            Typeface cur = tv.getTypeface();
            boolean isBold = (cur != null && cur.isBold());
            tv.setTypeface(isBold ? semiBold : regular);
        }
    }
}
