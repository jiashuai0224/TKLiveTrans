package com.tklivetrans;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.*;
import java.text.DateFormat;
import java.util.Date;

public final class MainActivity extends Activity {
    private static final int REQUEST_MEDIA_PROJECTION=4201, REQUEST_RECORD_AUDIO=4202;
    private TextView status,audioStatus,transcript;
    private EditText apiKey,testText;
    private CheckBox showOriginalSetting;
    private Spinner originalColorSetting, translatedColorSetting;
    private SeekBar originalSizeSetting, translatedSizeSetting;
    private static final String[] COLOR_NAMES={"白色","黄色","青色","绿色","橙色","粉色","红色"};
    private static final int[] COLOR_VALUES={0xFFFFFFFF,0xFFFFFF00,0xFF00FFFF,0xFF7CFC00,0xFFFF8C00,0xFFFF69B4,0xFFFF5555};

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll=new ScrollView(this);
        LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setPadding(24,24,24,24);
        scroll.addView(root);

        TextView title=new TextView(this); title.setText("TKLiveTrans · 实时翻译测试"); title.setTextSize(23); root.addView(title);
        TextView desc=new TextView(this);
        desc.setText("语音识别：Groq Whisper Large v3（自动检测语言）\n约每 3.5 秒提交一段重叠音频识别。音频会发送给 Groq。\n翻译：Google 翻译免 Key 接口，自动检测原文并翻译为简体中文。");
        desc.setTextSize(14); desc.setPadding(0,12,0,12); root.addView(desc);

        addLabel(root,"Groq Whisper API Key");
        apiKey=new EditText(this); apiKey.setSingleLine(true); apiKey.setHint("gsk_..."); apiKey.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        try {String saved=ApiKeyStore.load(this); if(!saved.isEmpty())apiKey.setText(saved);}catch(Exception ignored){}
        root.addView(apiKey,match());

        addLabel(root,"翻译服务");
        TextView providerInfo=new TextView(this);
        providerInfo.setText("Google 翻译（免 Key）\n自动检测韩语、英语等语言，统一翻译为简体中文。无需填写翻译密钥。该接口为非官方接口，可能限流或变更。");
        providerInfo.setTextSize(14); providerInfo.setPadding(0,4,0,8); root.addView(providerInfo);

        addLabel(root,"测试文本");
        testText=new EditText(this); testText.setText("안녕하세요. 오늘 방송에 와 주셔서 감사합니다."); testText.setMinLines(2);
        root.addView(testText,match());
        Button test=new Button(this); test.setText("测试翻译（韩语/英语 → 中文）");
        test.setOnClickListener(v->testTranslation()); root.addView(test);

        Button save=new Button(this); save.setText("加密保存 GROQ API KEY");
        save.setOnClickListener(v->{String k=apiKey.getText().toString().trim(); if(!k.startsWith("gsk_")){audioStatus.setText("请检查 Groq API Key");return;} try{ApiKeyStore.save(this,k);audioStatus.setText("Groq API Key 已加密保存");}catch(Exception e){audioStatus.setText("保存失败："+e.getMessage());}});
        root.addView(save);

        Button start=new Button(this); start.setText("授权并开始实时识别 + 翻译");
        start.setOnClickListener(v->{try{String k=apiKey.getText().toString().trim();if(k.startsWith("gsk_"))ApiKeyStore.save(this,k);saveTranslationSettings();}catch(Exception e){audioStatus.setText("设置保存失败："+e.getMessage());return;}beginPermissionFlow();}); root.addView(start);
        Button stop=new Button(this); stop.setText("停止采集和识别");
        stop.setOnClickListener(v->{Intent i=new Intent(this,AudioCaptureService.class);i.setAction(AudioCaptureService.ACTION_STOP);startService(i);audioStatus.setText("正在停止…");});root.addView(stop);

        addLabel(root,"悬浮字幕外观设置");
        showOriginalSetting=new CheckBox(this); showOriginalSetting.setText("同时显示主播原文"); root.addView(showOriginalSetting);
        addLabel(root,"中文字幕颜色");
        translatedColorSetting=new Spinner(this); translatedColorSetting.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,COLOR_NAMES)); root.addView(translatedColorSetting);
        addLabel(root,"原文颜色");
        originalColorSetting=new Spinner(this); originalColorSetting.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,COLOR_NAMES)); root.addView(originalColorSetting);
        addLabel(root,"中文字幕字号");
        translatedSizeSetting=new SeekBar(this); translatedSizeSetting.setMax(22); root.addView(translatedSizeSetting);
        addLabel(root,"原文字号");
        originalSizeSetting=new SeekBar(this); originalSizeSetting.setMax(20); root.addView(originalSizeSetting);
        Button saveSubtitleSettings=new Button(this); saveSubtitleSettings.setText("保存字幕外观设置"); saveSubtitleSettings.setOnClickListener(v->saveSubtitleSettings()); root.addView(saveSubtitleSettings);
        loadSubtitleSettings();

        Button showFloat=new Button(this); showFloat.setText("开启直播悬浮字幕");
        showFloat.setOnClickListener(v->{
            if(android.provider.Settings.canDrawOverlays(this)){
                startService(new Intent(this,FloatingSubtitleService.class).setAction(FloatingSubtitleService.ACTION_SHOW));
                audioStatus.setText("悬浮字幕已启动；可直接拖动字幕调整位置。");
            }else{
                Intent permission=new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,android.net.Uri.parse("package:"+getPackageName()));
                startActivity(permission);
                audioStatus.setText("请在系统设置中允许 TKLiveTrans 显示在其他应用上层，然后返回本应用再次点击。");
            }
        });root.addView(showFloat);
        Button hideFloat=new Button(this); hideFloat.setText("关闭直播悬浮字幕");
        hideFloat.setOnClickListener(v->{startService(new Intent(this,FloatingSubtitleService.class).setAction(FloatingSubtitleService.ACTION_HIDE));audioStatus.setText("已请求关闭悬浮字幕");});root.addView(hideFloat);

        audioStatus=new TextView(this);audioStatus.setTextSize(15);audioStatus.setPadding(0,12,0,12);root.addView(audioStatus);
        transcript=new TextView(this);transcript.setTextSize(16);root.addView(transcript);
        status=new TextView(this);status.setTextSize(13);status.setPadding(0,16,0,0);root.addView(status);
        Button refresh=new Button(this);refresh.setText("刷新状态和识别文本");refresh.setOnClickListener(v->updateStatus());root.addView(refresh);
        setContentView(scroll);
        loadTranslationSettings(); loadSubtitleSettings(); updateStatus();
    }

    private void loadSubtitleSettings(){
        var p=getSharedPreferences("subtitle_settings",MODE_PRIVATE);
        showOriginalSetting.setChecked(p.getBoolean("show_original",false));
        translatedColorSetting.setSelection(Math.max(0,colorIndex(p.getInt("translated_color",0xFFFFFFFF))));
        originalColorSetting.setSelection(Math.max(0,colorIndex(p.getInt("original_color",0xFFFFFFFF))));
        translatedSizeSetting.setProgress(Math.max(0,Math.min(22,p.getInt("translated_size",21)-14)));
        originalSizeSetting.setProgress(Math.max(0,Math.min(20,p.getInt("original_size",16)-12)));
    }
    private int colorIndex(int color){for(int i=0;i<COLOR_VALUES.length;i++)if(COLOR_VALUES[i]==color)return i;return 0;}
    private void saveSubtitleSettings(){
        getSharedPreferences("subtitle_settings",MODE_PRIVATE).edit()
            .putBoolean("show_original",showOriginalSetting.isChecked())
            .putInt("translated_color",COLOR_VALUES[translatedColorSetting.getSelectedItemPosition()])
            .putInt("original_color",COLOR_VALUES[originalColorSetting.getSelectedItemPosition()])
            .putInt("translated_size",translatedSizeSetting.getProgress()+14)
            .putInt("original_size",originalSizeSetting.getProgress()+12).apply();
        audioStatus.setText("字幕设置已保存；悬浮字幕会自动应用新设置。");
    }
    private LinearLayout.LayoutParams match(){return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);}
    private void addLabel(LinearLayout root,String text){TextView t=new TextView(this);t.setText(text);t.setPadding(0,12,0,4);root.addView(t);}
    private void loadTranslationSettings(){
        getSharedPreferences("translation",MODE_PRIVATE).edit()
                .putString("target","zh-CN").remove("provider").apply();
    }
    private void saveTranslationSettings(){
        getSharedPreferences("translation",MODE_PRIVATE).edit()
                .putString("target","zh-CN").remove("provider").apply();
        audioStatus.setText("翻译服务已固定为 Google 翻译，目标语言：简体中文");
    }
    private void testTranslation(){
        saveTranslationSettings();
        String sample=testText.getText().toString().trim();
        if(sample.isEmpty()){audioStatus.setText("请先输入测试文本");return;}
        audioStatus.setText("正在请求 Google 翻译…");
        new Thread(()->{try{String result=TranslationClient.test(this,sample);runOnUiThread(()->audioStatus.setText("翻译测试成功：\n"+result));}
            catch(Exception e){runOnUiThread(()->audioStatus.setText("Google 翻译失败：\n"+e.getClass().getSimpleName()+": "+e.getMessage()));}},"TKLT-Translate-Test").start();
    }

    private void beginPermissionFlow(){
        if(Build.VERSION.SDK_INT<29){audioStatus.setText("需要 Android 10 或更高版本");return;}
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},REQUEST_RECORD_AUDIO);return;}
        requestProjectionConsent();
    }
    private void requestProjectionConsent(){MediaProjectionManager m=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);startActivityForResult(m.createScreenCaptureIntent(),REQUEST_MEDIA_PROJECTION);}
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==REQUEST_RECORD_AUDIO){if(g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)requestProjectionConsent();else audioStatus.setText("未获得录音权限");}}
    @Override protected void onActivityResult(int r,int c,Intent d){super.onActivityResult(r,c,d);if(r==REQUEST_MEDIA_PROJECTION){if(c==RESULT_OK&&d!=null){Intent s=new Intent(this,AudioCaptureService.class).setAction(AudioCaptureService.ACTION_START);s.putExtra(AudioCaptureService.EXTRA_RESULT_CODE,c);s.putExtra(AudioCaptureService.EXTRA_RESULT_DATA,d);if(Build.VERSION.SDK_INT>=26)startForegroundService(s);else startService(s);audioStatus.setText("已授权，正在启动采集、识别和翻译");}else audioStatus.setText("已取消系统捕获授权");}}
    @Override protected void onResume(){super.onResume();updateStatus();}
    private void updateStatus(){
        if(status==null)return;
        var p=getSharedPreferences("status",MODE_PRIVATE);long t=p.getLong("time",0);
        status.setText("直播间事件："+p.getString("type","尚未收到")+"\n类："+p.getString("owner","-")+"\n方法："+p.getString("method","-")+"\n时间："+(t==0?"-":DateFormat.getDateTimeInstance().format(new Date(t))));
        var a=getSharedPreferences("audio",MODE_PRIVATE);
        audioStatus.setText("音频/识别状态："+a.getString("status","尚未开始")+"\n"+a.getString("detail","")+"\nRMS："+a.getLong("rms",0));
        var tr=getSharedPreferences("transcript",MODE_PRIVATE);
        transcript.setText("识别原文：\n"+tr.getString("text","等待主播讲话…")+"\n\n中文翻译：\n"+tr.getString("translated","等待翻译…"));
    }
}
