package com.y700.pilot;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/**
 * M1 阶段占位界面：仅展示读取到的配置与守护状态文件内容。
 * M3 将按 ui/app-design.html 定稿稿替换为完整极简 App UI（横竖屏双布局 + 双胶囊 + 大开关 + 状态卡 + 透明度滑杆）。
 */
public class MainActivity extends Activity {
    private TextView tv;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        tv = new TextView(this);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(16f);
        tv.setPadding(48, 48, 48, 48);
        setContentView(tv);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        PilotConfig c = PilotConfig.readFrom(PilotPaths.CONFIG_FILE);
        DaemonStatus s = DaemonStatus.read();
        tv.setText("Y700 Pilot · M1 工程骨架\n\n"
                + "route_enabled=" + c.routeEnabled + "\n"
                + "badge_opacity=" + c.badgeOpacity + "\n\n"
                + "daemon pid=" + s.pid + "\n"
                + "grab_state=" + s.grabState + "\n"
                + "target_display_id=" + s.targetDisplayId + "\n"
                + "pointer_mode=" + s.pointerMode + "\n"
                + "heartbeat_ms=" + s.heartbeatMs);
    }
}