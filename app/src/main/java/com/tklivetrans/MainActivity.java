package com.tklivetrans;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.DateFormat;
import java.util.Date;

public final class MainActivity extends Activity {
    private static final int REQUEST_MEDIA_PROJECTION = 4201, REQUEST_RECORD_AUDIO = 4202;
    private TextView status, audioStatus, transcript;
    private EditText apiKey;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);

        TextView title = new TextView(this); title.setText("TKLiveTrans · ASR Test 0.3"); title.setTextSize(23); root.addView(title);
        TextView desc = new TextView(this);
        desc.setText("第三阶段：免费在线多语言语音识别\n识别服务：Groq Whisper Large v3（自动检测语言）\n每约 8 秒发送一段直播音频用于识别；音频不会写入本地文件。识别请求会发送到 Groq。\n\n先在 Groq 控制台创建 API Key，再粘贴到下面。免费额度和限制以服务商账户页面为准。");
        desc.setTextSize(15); desc.setPadding(0, 16, 0, 12); root.addView(desc);

        apiKey = new EditText(this); apiKey.setSingleLine(true); apiKey.setHint("粘贴 Groq API Key（gsk_...）"); apiKey.setInputType( android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        try { String saved = ApiKeyStore.load(this); if (!saved.isEmpty()) apiKey.setText(saved); } catch (Exception ignored) {}
        root.addView(apiKey, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button save = new Button(this); save.setText("加密保存 API Key"); save.setOnClickListener(v -> {
            String k = apiKey.getText().toString().trim();
            if (!k.startsWith("gsk_")) { audioStatus.setText("请检查 API Key 格式"); return; }
            try { ApiKeyStore.save(this, k); audioStatus.setText("API Key 已使用 Android Keystore 加密保存"); }
            catch (Exception e) { audioStatus.setText("保存失败：" + e.getMessage()); }
        }); root.addView(save);

        Button start = new Button(this); start.setText("授权并开始实时识别"); start.setOnClickListener(v -> {
            try { String k=apiKey.getText().toString().trim(); if (k.startsWith("gsk_")) ApiKeyStore.save(this,k); }
            catch(Exception e) { audioStatus.setText("API Key 保存失败：" + e.getMessage()); return; }
            beginPermissionFlow();
        }); root.addView(start);

        Button stop = new Button(this); stop.setText("停止采集和识别"); stop.setOnClickListener(v -> {
            Intent i=new Intent(this,AudioCaptureService.class); i.setAction(AudioCaptureService.ACTION_STOP); startService(i);
            audioStatus.setText("正在停止…");
        }); root.addView(stop);

        audioStatus = new TextView(this); audioStatus.setTextSize(16); audioStatus.setPadding(0,12,0,12); root.addView(audioStatus);
        transcript = new TextView(this); transcript.setTextSize(16); transcript.setText("识别文本将在这里显示"); root.addView(transcript);
        status = new TextView(this); status.setTextSize(13); status.setPadding(0,16,0,0); root.addView(status);
        Button refresh = new Button(this); refresh.setText("刷新状态和识别文本"); refresh.setOnClickListener(v -> updateStatus()); root.addView(refresh);
        setContentView(root); updateStatus();
    }

    private void beginPermissionFlow() {
        if (Build.VERSION.SDK_INT < 29) { audioStatus.setText("需要 Android 10 或更高版本"); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO); return;
        }
        requestProjectionConsent();
    }
    private void requestProjectionConsent() {
        MediaProjectionManager m=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(m.createScreenCaptureIntent(),REQUEST_MEDIA_PROJECTION);
    }
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g) {
        super.onRequestPermissionsResult(r,p,g);
        if(r==REQUEST_RECORD_AUDIO) { if(g.length>0 && g[0]==PackageManager.PERMISSION_GRANTED) requestProjectionConsent(); else audioStatus.setText("未获得录音权限"); }
    }
    @Override protected void onActivityResult(int r,int c,Intent d) {
        super.onActivityResult(r,c,d);
        if(r==REQUEST_MEDIA_PROJECTION) {
            if(c==RESULT_OK && d!=null) {
                Intent s=new Intent(this,AudioCaptureService.class).setAction(AudioCaptureService.ACTION_START);
                s.putExtra(AudioCaptureService.EXTRA_RESULT_CODE,c); s.putExtra(AudioCaptureService.EXTRA_RESULT_DATA,d);
                if(Build.VERSION.SDK_INT>=26) startForegroundService(s); else startService(s);
                audioStatus.setText("已授权，正在启动采集和在线识别");
            } else audioStatus.setText("已取消系统捕获授权");
        }
    }
    @Override protected void onResume(){super.onResume();updateStatus();}
    private void updateStatus() {
        if(status==null)return;
        var p=getSharedPreferences("status",MODE_PRIVATE);
        long t=p.getLong("time",0);
        status.setText("直播间事件："+p.getString("type","尚未收到")+
                "\n类："+p.getString("owner","-")+"\n方法："+p.getString("method","-")+
                "\n时间："+(t==0?"-":DateFormat.getDateTimeInstance().format(new Date(t))));
        var a=getSharedPreferences("audio",MODE_PRIVATE);
        audioStatus.setText("音频/识别状态："+a.getString("status","尚未开始")+
                "\n"+a.getString("detail","")+"\nRMS："+a.getLong("rms",0));
        transcript.setText("最近识别内容：\n"+getSharedPreferences("transcript",MODE_PRIVATE).getString("text","等待主播讲话…"));
    }
}