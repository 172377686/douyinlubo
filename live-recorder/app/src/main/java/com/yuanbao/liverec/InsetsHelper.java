package com.yuanbao.liverec;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;

/**
 * Android 16（API 36）专属适配：targetSdk 36 起系统强制 edge-to-edge，
 * windowOptOutEdgeToEdgeEnforcement 不再生效，应用必须自己处理系统栏与挖孔区域。
 *
 * 这里只在 API >= 36 生效：
 *  1) 显式 setDecorFitsSystemWindows(false)，内容绘制到系统栏后方
 *  2) 用 WindowInsets.Type.systemBars() | displayCutout() 给根布局补 top/bottom padding
 *  3) 按夜间模式设置状态栏图标明暗，保证图标在透明状态栏上可读
 *
 * 低于 Android 16 的系统保持原有（非强制 edge-to-edge）行为，不做任何改动。
 */
public final class InsetsHelper {

    private InsetsHelper() { }

    public static void apply(final Activity a, final View root, final boolean withTopExtra) {
        if (Build.VERSION.SDK_INT < 36 || a == null || root == null) return;
        // Android 16 已强制 edge-to-edge，废弃的 setDecorFitsSystemWindows 不再需要调用

        final int extraTop = withTopExtra
                ? a.getResources().getDimensionPixelSize(R.dimen.top_extra) : 0;
        final int extraBottom = withTopExtra
                ? a.getResources().getDimensionPixelSize(R.dimen.bottom_extra) : 0;

        try {
            a.getWindow().getDecorView().setOnApplyWindowInsetsListener(
                    new View.OnApplyWindowInsetsListener() {
                        @Override
                        public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                            try {
                                android.graphics.Insets bars = insets.getInsets(
                                        WindowInsets.Type.systemBars()
                                                | WindowInsets.Type.displayCutout());
                                root.setPadding(root.getPaddingLeft(),
                                        bars.top + extraTop,
                                        root.getPaddingRight(),
                                        bars.bottom + extraBottom);
                            } catch (Throwable ignored) { }
                            return insets;   // 不消费，子 View 仍可收到
                        }
                    });
            a.getWindow().getDecorView().requestApplyInsets();
        } catch (Throwable t) {
            android.util.Log.e("HlsRec", "insets listener failed", t);
        }

        try {
            WindowInsetsController c = a.getWindow().getInsetsController();
            if (c != null) {
                boolean night = (a.getResources().getConfiguration().uiMode
                        & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
                c.setSystemBarsAppearance(
                        night ? 0 : WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
            }
        } catch (Throwable ignored) { }
    }
}
