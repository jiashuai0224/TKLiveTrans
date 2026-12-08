package com.tklivetrans;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.text.DateFormat;
import java.util.Date;

public final class MainActivity extends Activity {
    private static final int REQUEST_MEDIA_PROJECTION=4201, REQUEST_RECORD_AUDIO=4202, REQUEST_MODEL_FOLDER=4203;
    private static final int BG=0xFF0B1020, CARD=0xFF151E32, CARD_ALT=0xFF1B2940;
    private static final int TEXT=0xFFF3F6FC, MUTED=0xFF9EABC2, ACCENT=0xFF54E0C1, BLUE=0xFF6E9CFF;
    private static final String[] COLOR_NAMES={"白色","黄色","青色","绿色","橙色","粉色","红色"};
    private static final int[] COLOR_VALUES={0xFFFFFFFF,0xFFFFFF00,0xFF00FFFF,0xFF7CFC00,0xFFFF8C00,0xFFFF69B4,0xFFFF5555};
    private TextView status,audioStatus,transcript,moduleStatus,versionStatus,operationStatus;
    private EditText testText;
    private TextView modelPathText;
    private boolean pendingShowSubtitle=false;
    private CheckBox showOriginalSetting;
    private Spinner originalColorSetting,translatedColorSetting;
    private SeekBar originalSizeSetting,translatedSizeSetting;
    private final Handler statusHandler=new Handler(Looper.getMainLooper());
    private final Runnable statusRefreshTask=new Runnable(){
        @Override public void run(){
            if(!isFinishing() && status!=null){
                updateStatus();
                statusHandler.postDelayed(this,1000L);
            }
        }
    };

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(0);
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setBackgroundColor(BG);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(dp(20),dp(18),dp(20),dp(28));
        scroll.addView(root);

        LinearLayout hero=new LinearLayout(this);hero.setOrientation(LinearLayout.VERTICAL);hero.setPadding(dp(22),dp(22),dp(22),dp(22));
        hero.setBackground(round(0xFF1A3150,0xFF17243B,22));
        TextView brand=label("TK  /  LIVE TRANSLATOR",12,ACCENT,true);hero.addView(brand);
        TextView title=label("直播实时字幕",29,TEXT,true);LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(-1,-2);tp.topMargin=dp(12);hero.addView(title,tp);
        TextView subtitle=label("本地实时识别主播语音 · 翻译为简体中文字幕",13,0xFFC4D0E4,false);LinearLayout.LayoutParams sp=new LinearLayout.LayoutParams(-1,-2);sp.topMargin=dp(8);hero.addView(subtitle,sp);
        TextView chip=label("●  多语言自动识别     ●  简体中文字幕",11,ACCENT,true);LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.topMargin=dp(18);hero.addView(chip,cp);
        root.addView(hero,match());space(root,18);

        section(root,"01","识别与翻译");
        LinearLayout keyCard=card(root);
        addLabel(keyCard,"本地语音识别模型");
        TextView modelDescription=label("Whisper Tiny 多语言模型：自动识别泰语、越南语、西班牙语、英语、韩语、日语等常见语言。首次使用自动下载约 103 MB 模型文件，之后可离线识别。",11,MUTED,false);
        keyCard.addView(modelDescription,match());
        modelPathText=label("模型保存位置：\\n"+WhisperModelManager.getModelRoot(this).getAbsolutePath(),11,MUTED,false);
        LinearLayout.LayoutParams modelPathParams=match();modelPathParams.topMargin=dp(8);keyCard.addView(modelPathText,modelPathParams);
        Button downloadModel=actionButton("下载 / 检查多语言模型",true);
        LinearLayout.LayoutParams downloadModelParams=match();downloadModelParams.topMargin=dp(10);keyCard.addView(downloadModel,downloadModelParams);
        downloadModel.setOnClickListener(v->{
            downloadModel.setEnabled(false);
            setMessage("正在准备 Whisper Tiny 多语言模型…");
            new Thread(()->{
                try{
                    WhisperModelManager.ensureInstalled(this,message->runOnUiThread(()->setMessage(message)));
                    runOnUiThread(()->setMessage("多语言模型已准备好，可以开始识别。"));
                }catch(Exception e){
                    String message=e.getMessage()==null?"模型下载失败":e.getMessage();
                    runOnUiThread(()->setMessage("模型准备失败："+message));
                }finally{
                    runOnUiThread(()->downloadModel.setEnabled(true));
                }
            },"TKLT-Whisper-Model-Download").start();
        });
        TextView provider=label("语音识别：OpenAI Whisper Tiny 多语言模型（手机本地运行，免费，无需 API Key）\n翻译：Google 翻译网络接口 → 简体中文（需要联网）\n首次使用自动下载模型，之后语音识别可离线运行。",12,MUTED,false);
        LinearLayout.LayoutParams providerParams=match();providerParams.topMargin=dp(10);keyCard.addView(provider,providerParams);
        TextView voiceNote=label("新增 Silero VAD 人声检测：先筛选语音片段，再交给 Whisper；静音、低音量、重复句和常见识别幻觉不会进入字幕或翻译。音乐、伴奏和歌词仍可能被 VAD 误判为人声，无法保证完全过滤；主播说话与音乐重叠时也可能影响识别。",11,MUTED,false);
        LinearLayout.LayoutParams voiceParams=match();voiceParams.topMargin=dp(8);keyCard.addView(voiceNote,voiceParams);

        LinearLayout actions=new LinearLayout(this);actions.setOrientation(LinearLayout.VERTICAL);actions.setPadding(0,dp(12),0,0);
        Button start=actionButton("▶   开始本地多语言实时识别与翻译",true);
        start.setOnClickListener(v->{try{saveTranslationSettings();}catch(Exception e){setMessage("设置保存失败："+e.getMessage());return;}beginPermissionFlow();});
        actions.addView(start,match());
        Button stop=actionButton("■   停止语音采集",false);stop.setOnClickListener(v->{Intent i=new Intent(this,AudioCaptureService.class);i.setAction(AudioCaptureService.ACTION_STOP);startService(i);setMessage("正在停止采集…");});LinearLayout.LayoutParams bp=match();bp.topMargin=dp(8);actions.addView(stop,bp);
        keyCard.addView(actions);

        space(root,18);section(root,"02","悬浮字幕外观");
        LinearLayout styleCard=card(root);
        TextView note=label("直播画面只显示字幕。位置可在直播间直接拖动；外观在这里统一设置。",12,MUTED,false);styleCard.addView(note);space(styleCard,12);
        showOriginalSetting=new CheckBox(this);showOriginalSetting.setText("同时显示主播原文");showOriginalSetting.setTextColor(TEXT);showOriginalSetting.setButtonTintList(android.content.res.ColorStateList.valueOf(ACCENT));styleCard.addView(showOriginalSetting);
        addLabel(styleCard,"中文字幕颜色");translatedColorSetting=colorSpinner();styleCard.addView(translatedColorSetting,match());
        addLabel(styleCard,"原文颜色");originalColorSetting=colorSpinner();styleCard.addView(originalColorSetting,match());
        addLabel(styleCard,"中文字幕字号");translatedSizeSetting=sizeSeek();styleCard.addView(translatedSizeSetting,match());
        addLabel(styleCard,"原文字号");originalSizeSetting=sizeSeek();styleCard.addView(originalSizeSetting,match());
        Button saveStyle=actionButton("保存字幕样式",true);saveStyle.setOnClickListener(v->saveSubtitleSettings());LinearLayout.LayoutParams sbp=match();sbp.topMargin=dp(12);styleCard.addView(saveStyle,sbp);
        loadSubtitleSettings();

        space(root,18);section(root,"03","悬浮字幕控制");
        LinearLayout floatCard=card(root);
        Button showFloat=actionButton("显示悬浮字幕",true);showFloat.setOnClickListener(v->requestShowFloatingSubtitle());floatCard.addView(showFloat,match());
        Button hideFloat=actionButton("隐藏悬浮字幕",false);hideFloat.setOnClickListener(v->{startService(new Intent(this,FloatingSubtitleService.class).setAction(FloatingSubtitleService.ACTION_HIDE));setMessage("已关闭悬浮字幕");});LinearLayout.LayoutParams hbp=match();hbp.topMargin=dp(8);floatCard.addView(hideFloat,hbp);

        space(root,18);section(root,"04","翻译测试与运行状态");
        LinearLayout testCard=card(root);
        testText=new EditText(this);testText.setText("안녕하세요. 오늘 방송에 와 주셔서 감사합니다.");testText.setTextColor(TEXT);testText.setHintTextColor(MUTED);testText.setTextSize(14);testText.setMinLines(2);testText.setPadding(dp(14),dp(12),dp(14),dp(12));testText.setBackground(round(CARD_ALT,CARD_ALT,12));testCard.addView(testText,match());
        Button test=actionButton("测试文本翻译",false);test.setOnClickListener(v->testTranslation());LinearLayout.LayoutParams testp=match();testp.topMargin=dp(8);testCard.addView(test,testp);
        audioStatus=label("识别状态：尚未开始",13,ACCENT,false);audioStatus.setPadding(0,dp(14),0,dp(4));testCard.addView(audioStatus);
        operationStatus=label("操作提示：就绪",11,MUTED,false);operationStatus.setPadding(0,dp(6),0,dp(4));testCard.addView(operationStatus);
        transcript=label("识别原文：等待主播讲话…\n\n中文翻译：等待翻译…",13,TEXT,false);transcript.setPadding(0,dp(10),0,dp(10));testCard.addView(transcript);
        status=label("运行诊断：尚未收到事件",11,MUTED,false);testCard.addView(status);
        Button refresh=actionButton("刷新运行状态",false);refresh.setOnClickListener(v->updateStatus());testCard.addView(refresh,match());

        space(root,18);section(root,"05","模块与版本");
        LinearLayout moduleCard=card(root);
        versionStatus=label("APP 版本：读取中…",13,TEXT,false);moduleCard.addView(versionStatus);
        moduleStatus=label("LSPosed 模块：等待检测…",13,ACCENT,false);LinearLayout.LayoutParams msp=match();msp.topMargin=dp(8);moduleCard.addView(moduleStatus,msp);
        TextView moduleHint=label("模块与 APP 使用同一安装包。更新后通常无需重启手机；请强制停止并重新打开 TikTok，让新进程加载新版模块。只有 LSPosed 明确要求时才重启系统。",12,MUTED,false);LinearLayout.LayoutParams mhp=match();mhp.topMargin=dp(8);moduleCard.addView(moduleHint,mhp);
        Button detectModule=actionButton("重新检测模块状态",false);detectModule.setOnClickListener(v->updateModuleStatus());LinearLayout.LayoutParams dmp=match();dmp.topMargin=dp(10);moduleCard.addView(detectModule,dmp);

        TextView footer=label("TKLiveTrans  •  独立悬浮字幕工具",11,0xFF66748D,false);footer.setGravity(Gravity.CENTER);LinearLayout.LayoutParams fp=match();fp.topMargin=dp(22);root.addView(footer,fp);
        setContentView(scroll);loadTranslationSettings();loadSubtitleSettings();updateStatus();updateModuleStatus();
    }

    private void requestShowFloatingSubtitle(){
        if(android.provider.Settings.canDrawOverlays(this)){
            pendingShowSubtitle=false;
            showFloatingSubtitleNow();
            return;
        }
        pendingShowSubtitle=true;
        try{
            Intent permission=new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:"+getPackageName()));
            startActivity(permission);
            setMessage("请在系统设置中允许“显示在其他应用上层”。授权后返回本 APP，悬浮字幕会自动启动。");
        }catch(Exception e){
            setMessage("无法打开悬浮窗权限设置："+e.getMessage());
        }
    }
    private void showFloatingSubtitleNow(){
        try{
            Intent i=new Intent(this,FloatingSubtitleService.class).setAction(FloatingSubtitleService.ACTION_SHOW);
            if(Build.VERSION.SDK_INT>=26)startForegroundService(i);else startService(i);
            setMessage("悬浮字幕启动请求已发送，可在屏幕上拖动位置。");
        }catch(Exception e){
            setMessage("悬浮字幕启动失败："+e.getClass().getSimpleName()+"："+e.getMessage());
        }
    }
    private int dp(float v){return (int)(v*getResources().getDisplayMetrics().density+0.5f);}
    private GradientDrawable round(int color,int stroke,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));if(stroke!=color)d.setStroke(dp(1),stroke);return d;}
    private TextView label(String text,float size,int color,boolean bold){TextView t=new TextView(this);t.setText(text);t.setTextSize(size);t.setTextColor(color);if(bold)t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);return t;}
    private LinearLayout card(LinearLayout parent){LinearLayout c=new LinearLayout(this);c.setOrientation(LinearLayout.VERTICAL);c.setPadding(dp(16),dp(16),dp(16),dp(16));c.setBackground(round(CARD,CARD,18));LinearLayout.LayoutParams p=match();parent.addView(c,p);return c;}
    private void section(LinearLayout root,String number,String title){LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);TextView n=label(number,12,ACCENT,true);row.addView(n);TextView t=label("   "+title,17,TEXT,true);row.addView(t);LinearLayout.LayoutParams p=match();p.bottomMargin=dp(10);root.addView(row,p);}
    private void addLabel(LinearLayout root,String text){TextView t=label(text,12,MUTED,true);LinearLayout.LayoutParams p=match();p.topMargin=dp(9);p.bottomMargin=dp(7);root.addView(t,p);}
    private void space(LinearLayout root,int h){View v=new View(this);root.addView(v,new LinearLayout.LayoutParams(1,dp(h)));}
    private LinearLayout.LayoutParams match(){return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);}
    private Button actionButton(String text,boolean primary){Button b=new Button(this);b.setText(text);b.setTextSize(14);b.setAllCaps(false);b.setTypeface(Typeface.DEFAULT,Typeface.BOLD);b.setTextColor(primary?BG:TEXT);b.setBackground(round(primary?ACCENT:CARD_ALT,primary?ACCENT:0xFF30405A,14));b.setPadding(dp(12),dp(8),dp(12),dp(8));return b;}
    private Spinner colorSpinner(){Spinner s=new Spinner(this);ArrayAdapter<String>a=new ArrayAdapter<String>(this,android.R.layout.simple_spinner_item,COLOR_NAMES);a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);s.setAdapter(a);return s;}
    private SeekBar sizeSeek(){SeekBar s=new SeekBar(this);s.setMax(22);if(Build.VERSION.SDK_INT>=21)s.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));return s;}
    private void setMessage(String s){if(operationStatus!=null)operationStatus.setText("操作提示："+s);}
    private void loadSubtitleSettings(){if(showOriginalSetting==null)return;var p=getSharedPreferences("subtitle_settings",MODE_PRIVATE);showOriginalSetting.setChecked(p.getBoolean("show_original",false));translatedColorSetting.setSelection(Math.max(0,colorIndex(p.getInt("translated_color",Color.WHITE))));originalColorSetting.setSelection(Math.max(0,colorIndex(p.getInt("original_color",Color.WHITE))));translatedSizeSetting.setProgress(Math.max(0,Math.min(22,p.getInt("translated_size",21)-14)));originalSizeSetting.setProgress(Math.max(0,Math.min(22,p.getInt("original_size",16)-14)));}
    private int colorIndex(int color){for(int i=0;i<COLOR_VALUES.length;i++)if(COLOR_VALUES[i]==color)return i;return 0;}
    private void saveSubtitleSettings(){getSharedPreferences("subtitle_settings",MODE_PRIVATE).edit().putBoolean("show_original",showOriginalSetting.isChecked()).putInt("translated_color",COLOR_VALUES[translatedColorSetting.getSelectedItemPosition()]).putInt("original_color",COLOR_VALUES[originalColorSetting.getSelectedItemPosition()]).putInt("translated_size",translatedSizeSetting.getProgress()+14).putInt("original_size",originalSizeSetting.getProgress()+14).apply();setMessage("字幕样式已保存，悬浮字幕会自动应用。");}
    private void loadTranslationSettings(){
        getSharedPreferences("translation",MODE_PRIVATE).edit().putString("target","zh-CN").remove("provider").apply();
    }
    private void saveTranslationSettings(){
        getSharedPreferences("translation",MODE_PRIVATE).edit().putString("target","zh-CN").remove("provider").apply();
    }
    private void testTranslation(){String sample=testText.getText().toString().trim();if(sample.isEmpty()){setMessage("请输入测试文本");return;}setMessage("正在测试免费翻译接口…");new Thread(()->{try{String result=TranslationClient.test(this,sample);runOnUiThread(()->setMessage("翻译测试成功：\n"+result));}catch(Exception e){runOnUiThread(()->setMessage("翻译失败："+e.getMessage()));}},"TKLT-Translate-Test").start();}
    private void beginPermissionFlow(){if(Build.VERSION.SDK_INT<29){setMessage("需要 Android 10 或更高版本");return;}if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},REQUEST_RECORD_AUDIO);return;}requestProjectionConsent();}
    private void requestProjectionConsent(){MediaProjectionManager m=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);startActivityForResult(m.createScreenCaptureIntent(),REQUEST_MEDIA_PROJECTION);}
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==REQUEST_RECORD_AUDIO){if(g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)requestProjectionConsent();else setMessage("未获得录音权限");}}
    @Override protected void onActivityResult(int r,int c,Intent d){super.onActivityResult(r,c,d);
        if(r==REQUEST_MEDIA_PROJECTION){if(c==RESULT_OK&&d!=null){Intent s=new Intent(this,AudioCaptureService.class).setAction(AudioCaptureService.ACTION_START);s.putExtra(AudioCaptureService.EXTRA_RESULT_CODE,c);s.putExtra(AudioCaptureService.EXTRA_RESULT_DATA,d);if(Build.VERSION.SDK_INT>=26)startForegroundService(s);else startService(s);setMessage("已授权，正在启动本地流式识别与翻译…");}else setMessage("已取消系统捕获授权");}}
    @Override protected void onResume(){
        super.onResume();
        statusHandler.removeCallbacks(statusRefreshTask);
        statusHandler.post(statusRefreshTask);
        // Overlay permission is granted in Settings; Android returns here without restarting this Activity.
        if(pendingShowSubtitle && android.provider.Settings.canDrawOverlays(this)){
            pendingShowSubtitle=false;
            showFloatingSubtitleNow();
        }
    }
    @Override protected void onPause(){
        statusHandler.removeCallbacks(statusRefreshTask);
        super.onPause();
    }

    private void updateModuleStatus(){
        if(versionStatus==null || moduleStatus==null)return;
        try{
            android.content.pm.PackageInfo info;
            if(Build.VERSION.SDK_INT>=33) info=getPackageManager().getPackageInfo(getPackageName(),android.content.pm.PackageManager.PackageInfoFlags.of(0));
            else info=getPackageManager().getPackageInfo(getPackageName(),0);
            String version=info.versionName==null?"未知":info.versionName;
            versionStatus.setText("APP 版本："+version+"（versionCode "+(Build.VERSION.SDK_INT>=28?info.getLongVersionCode():info.versionCode)+"）");
        }catch(Exception e){versionStatus.setText("APP 版本：读取失败");}
        android.content.SharedPreferences p=getSharedPreferences("status",MODE_PRIVATE);
        long loaded=p.getLong("module_loaded_time",0);
        String process=p.getString("module_process","");
        if(loaded>0){
            moduleStatus.setText("LSPosed 模块：曾收到加载记录\n进程："+(process.isEmpty()?"未知":process)+"\n记录时间："+DateFormat.getDateTimeInstance().format(new Date(loaded))+"\n注意：这不代表当前进程仍处于加载状态。");
        }else{
            moduleStatus.setText("LSPosed 模块：尚未收到加载记录\n请确认 LSPosed 已启用模块并勾选 TikTok 作用域，然后重新启动 TikTok。");
        }
    }
    private void updateStatus(){if(status==null)return;var p=getSharedPreferences("status",MODE_PRIVATE);long t=p.getLong("time",0);long ft=p.getLong("floating_time",0);status.setText("运行事件："+p.getString("type","尚未收到")+"\n组件："+p.getString("owner","-")+"\n方法："+p.getString("method","-")+"\n时间："+(t==0?"-":DateFormat.getDateTimeInstance().format(new Date(t)))+"\n\n悬浮字幕服务："+p.getString("floating_service","尚无服务记录")+"\n诊断："+p.getString("floating_detail","-")+"\n更新时间："+(ft==0?"-":DateFormat.getDateTimeInstance().format(new Date(ft))));updateModuleStatus();var a=getSharedPreferences("audio",MODE_PRIVATE);audioStatus.setText("识别状态："+a.getString("status","尚未开始")+"\n"+a.getString("detail",""));var tr=getSharedPreferences("transcript",MODE_PRIVATE);transcript.setText("当前主播原文：\n"+tr.getString("text","等待主播讲话…")+"\n\n当前中文翻译：\n"+tr.getString("translated","等待翻译…"));}
}