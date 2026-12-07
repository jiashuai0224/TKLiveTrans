package com.tklivetrans;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.DateFormat;
import java.util.Date;

public final class MainActivity extends Activity {
    private TextView status;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);
        TextView title = new TextView(this);
        title.setText("TKLiveTrans · Prototype 0.1");
        title.setTextSize(22);
        root.addView(title);
        TextView desc = new TextView(this);
        desc.setText("第一阶段：TikTok 直播间状态检测\n目标版本：TikTok 48.0.4\n当前尚未启用音频捕获或翻译。\n\n请在 LSPosed 中启用本模块，并将作用域勾选为 TikTok。");
        desc.setTextSize(15);
        desc.setPadding(0, 24, 0, 24);
        root.addView(desc);
        status = new TextView(this);
        status.setTextSize(14);
        root.addView(status);
        TextView refresh = new TextView(this);
        refresh.setText("刷新状态");
        refresh.setTextSize(16);
        refresh.setGravity(Gravity.CENTER);
        refresh.setPadding(20, 28, 20, 28);
        refresh.setOnClickListener(v -> updateStatus());
        root.addView(refresh);
        setContentView(root);
        updateStatus();
    }
    @Override protected void onResume() { super.onResume(); updateStatus(); }
    private void updateStatus() {
        if (status == null) return;
        var p = getSharedPreferences("status", MODE_PRIVATE);
        String type = p.getString("type", "尚未收到事件");
        String owner = p.getString("owner", "-");
        String method = p.getString("method", "-");
        long time = p.getLong("time", 0L);
        String when = time == 0L ? "-" : DateFormat.getDateTimeInstance().format(new Date(time));
        status.setText("最近事件：" + type + "\n类：" + owner + "\n方法：" + method + "\n时间：" + when);
    }
}
