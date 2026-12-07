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
    private EditText apiKey,microsoftKey,microsoftRegion,testText;
    private Spinner provider;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll=new ScrollView(this);
        LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setPadding(24,24,24,24);
        scroll.addView(root);

        TextView title=new TextView(this); title.setText("TKLiveTrans · 实时翻译测试"); title.setTextSize(23); root.addView(title);
        TextView desc=new TextView(this);
        desc.setText("语音识别：Groq Whisper Large v3（自动检测语言）\\n每约 8 秒上传一段音频识别。音频会发送给 Groq。\\n翻译：Microsoft Translator（Azure 免费 F0 额度）或 MyMemory 备用。");
        desc.setTextSize(14); desc.setPadding(0,12,0,12); root.addView(desc);

        addLabel(root,"Groq Whisper API Key");
        apiKey=new EditText(this); apiKey.setSingleLine(true); apiKey.setHint("gsk_..."); apiKey.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        try {String saved=ApiKeyStore.load(this); if(!saved.isEmpty())apiKey.setText(saved);}catch(Exception ignored){}
        root.addView(apiKey,match());

        addLabel(root,"翻译源");
        provider=new Spinner(this);
        provider.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,new String[]{TranslationClient.MICROSOFT,TranslationClient.MYMEMORY}));
        root.addView(provider,match());

        addLabel(root,"Microsoft Translator API Key（Azure 门户获取）");
        microsoftKey=new EditText(this); microsoftKey.setSingleLine(true); microsoftKey.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(microsoftKey,match());
        addLabel(root,"Microsoft Translator 区域（单服务 Global 可留空；区域资源按门户填写）");
        microsoftRegion=new EditText(this); microsoftRegion.setSingleLine(true); microsoftRegion.setHint("例如 westus2；Global 单服务资源留空");
        root.addView(microsoftRegion,match());

        addLabel(root,"测试文本");
        testText=new EditText(this); testText.setText("안녕하세요. 오늘 방송에 와 주셔서 감사합니다."); testText.setMinLines(2);
        root.addView(testText,match());
        Button saveTranslation=new Button(this); saveTranslation.setText("保存翻译设置");
        saveTranslation.setOnClickListener(v->saveTranslationSettings()); root.addView(saveTranslation);
        Button test=new Button(this); test.setText("测试翻译（韩语/英语 → 中文）");
        test.setOnClickListener(v->testTranslation()); root.addView(test);

        Button save=new Button(this); save.setText("加密保存 GROQ API KEY");
        save.setOnClickListener(v->{String k=apiKey.getText().toString().trim(); if(!k.startsWith("gsk_")){audioStatus.setText("请检查 Groq API Key");return;} try{ApiKeyStore.save(this,k);audioStatus.setText("Groq API Key 已加密保存");}catch(Exception e){audioStatus.setText("保存失败："+e.getMessage());}});
        root.addView(save);

        Button start=new Button(this); start.setText("授权并开始实时识别 + 翻译");
        start.setOnClickListener(v->{try{String k=apiKey.getText().toString().trim();if(k.startsWith("gsk_"))ApiKeyStore.save(this,k);saveTranslationSettings();}catch(Exception e){audioStatus.setText("设置保存失败："+e.getMessage());return;}beginPermissionFlow();}); root.addView(start);
        Button stop=new Button(this); stop.setText("停止采集和识别");
        stop.setOnClickListener(v->{Intent i=new Intent(this,AudioCaptureService.class);i.setAction(AudioCaptureService.ACTION_STOP);startService(i);audioStatus.setText("正在停止…");});root.addView(stop);

        audioStatus=new TextView(this);audioStatus.setTextSize(15);audioStatus.setPadding(0,12,0,12);root.addView(audioStatus);
        transcript=new TextView(this);transcript.setTextSize(16);root.addView(transcript);
        status=new TextView(this);status.setTextSize(13);status.setPadding(0,16,0,0);root.addView(status);
        Button refresh=new Button(this);refresh.setText("刷新状态和识别文本");refresh.setOnClickListener(v->updateStatus());root.addView(refresh);
        setContentView(scroll);
        loadTranslationSettings(); updateStatus();
    }

    private LinearLayout.LayoutParams match(){return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);}
    private void addLabel(LinearLayout root,String text){TextView t=new TextView(this);t.setText(text);t.setPadding(0,12,0,4);root.addView(t);}
    private void loadTranslationSettings(){
        var p=getSharedPreferences("translation",MODE_PRIVATE);
        String selected=p.getString("provider",TranslationClient.MICROSOFT);
        provider.setSelection(TranslationClient.MYMEMORY.equals(selected)?1:0);
        microsoftKey.setText(p.getString("microsoft_key",""));
        microsoftRegion.setText(p.getString("microsoft_region",""));
    }
    private void saveTranslationSettings(){
        String selected=provider.getSelectedItem().toString();
        getSharedPreferences("translation",MODE_PRIVATE).edit()
                .putString("provider",selected).putString("microsoft_key",microsoftKey.getText().toString().trim())
                .putString("microsoft_region",microsoftRegion.getText().toString().trim()).putString("target","zh-Hans").apply();
        audioStatus.setText("翻译设置已保存："+selected);
    }
    private void testTranslation(){
        saveTranslationSettings();
        String sample=testText.getText().toString().trim();
        if(sample.isEmpty()){audioStatus.setText("请先输入测试文本");return;}
        audioStatus.setText("正在请求翻译服务…");
        new Thread(()->{try{String result=TranslationClient.test(this,sample);runOnUiThread(()->audioStatus.setText("翻译测试成功：\\n"+result));}
            catch(Exception e){runOnUiThread(()->audioStatus.setText("翻译测试失败：\\n"+e.getClass().getSimpleName()+": "+e.getMessage()));}},"TKLT-Translate-Test").start();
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
        status.setText("直播间事件："+p.getString("type","尚未收到")+"\\n类："+p.getString("owner","-")+"\\n方法："+p.getString("method","-")+"\\n时间："+(t==0?"-":DateFormat.getDateTimeInstance().format(new Date(t))));
        var a=getSharedPreferences("audio",MODE_PRIVATE);
        audioStatus.setText("音频/识别状态："+a.getString("status","尚未开始")+"\\n"+a.getString("detail","")+"\\nRMS："+a.getLong("rms",0));
        var tr=getSharedPreferences("transcript",MODE_PRIVATE);
        transcript.setText("识别原文：\\n"+tr.getString("text","等待主播讲话…")+"\\n\\n中文翻译：\\n"+tr.getString("translated","等待翻译…"));
    }
}