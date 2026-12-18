package com.xuyuan.lanmirror;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * Zero-brightness black overlay used by the projection fallback mode to
 * "turn the screen off" without sleeping/locking the device: the display
 * stays on (so MediaProjection keeps composing) while the backlight is 0.
 */
public class ScreenOffActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 0f;
        getWindow().setAttributes(lp);
        TextView tv = new TextView(this);
        tv.setText("屏幕已关闭 · 电脑端点「亮屏」恢复");
        tv.setTextColor(0xFF1A1A1A);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(12);
        setContentView(tv);
        if (getIntent() != null && getIntent().getBooleanExtra("finish", false)) finish();
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && intent.getBooleanExtra("finish", false)) finish();
    }

    @Override
    public void onBackPressed() {
        // Stay black; restore from the browser toolbar.
    }
}
