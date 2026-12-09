package com.dafen.hyperosbrightness;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(padding, padding, padding, padding);

        TextView title = new TextView(this);
        title.setText("HyperOS 亮度修复");
        title.setTextSize(24);
        root.addView(title);

        TextView body = new TextView(this);
        body.setTextSize(16);
        body.setPadding(0, padding, 0, 0);
        body.setText(
                "当前版本：按原生窗口逻辑恢复亮度。\n\n"
                        + "1. 在 LSPosed 中启用本模块。\n"
                        + "2. 作用域只勾选“系统框架/System Framework”。\n"
                        + "3. 重启手机。\n"
                        + "4. 视频窗口只使用自己的临时亮度。\n"
                        + "5. 切换到其他应用时清除旧视频覆盖。\n"
                        + "6. 返回仍存活的视频窗口时允许重新应用。\n\n"
                        + "日志标签：HyperOSBrightnessHook\n\n"
                        + "如果 System Framework 加载失败，模块会自动保持原系统行为。");
        root.addView(body);

        setContentView(root);
    }
}

