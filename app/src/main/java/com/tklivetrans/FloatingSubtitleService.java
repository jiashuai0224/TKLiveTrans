package com.tklivetrans;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;

public final class FloatingSubtitleService extends Service {
    public static final String ACTION_SHOW="com.tklivetrans.FLOAT_SHOW";
    public static final String ACTION_HIDE="com.tklivetrans.FLOAT_HIDE";
    private WindowManager wm;
    private View root;
    private TextView originalView, translatedView;
    private WindowManager.LayoutParams params;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private float downX,downY;
    private int startX,startY;
    private boolean showOriginal=false;
    private long readyUntil=0;
    private int dp(float value){return (int)(value*getResources().getDisplayMetrics().density+0.5f);}
    private int originalColor=Color.WHITE, translatedColor=Color.WHITE;
    private float originalSize=16f, translatedSize=21f;
    private final Runnable updater=new Runnable(){@Override public void run(){
        if(root!=null){
            var p=getSharedPreferences("transcript",MODE_PRIVATE);
            String src=p.getString("last_text","");
            String zh=p.getString("last_translation","");
            var s=getSharedPreferences("subtitle_settings",MODE_PRIVATE);
            showOriginal=s.getBoolean("show_original",false);
            originalColor=s.getInt("original_color",Color.WHITE);
            translatedColor=s.getInt("translated_color",Color.WHITE);
            originalSize=s.getInt("original_size",16);
            translatedSize=s.getInt("translated_size",21);
            originalView.setText(src);
            translatedView.setText(zh);
            boolean hasSubtitle=(!src.isEmpty()&&showOriginal)||!zh.isEmpty();
            if(hasSubtitle){
                originalView.setVisibility(showOriginal&&!src.isEmpty()?View.VISIBLE:View.GONE);
                translatedView.setVisibility(zh.isEmpty()?View.GONE:View.VISIBLE);
            }else if(android.os.SystemClock.uptimeMillis()<readyUntil){
                originalView.setVisibility(View.GONE);
                translatedView.setText("字幕窗口已就绪");
                translatedView.setVisibility(View.VISIBLE);
            }else{
                originalView.setVisibility(View.GONE);
                translatedView.setVisibility(View.GONE);
            }
            applyStyle();
            root.requestLayout();
            if(root.getLayoutParams()!=null){
                try{wm.updateViewLayout(root,root.getLayoutParams());}catch(Exception ignored){}
            }
        }
        handler.postDelayed(this,350);
    }};
    private void recordState(String state,String detail){
        getSharedPreferences("status",MODE_PRIVATE).edit()
                .putString("floating_service",state)
                .putString("floating_detail",detail==null?"":detail)
                .putLong("floating_time",System.currentTimeMillis()).apply();
    }
    @Override public void onCreate(){
        super.onCreate();
        recordState("服务已创建","正在初始化悬浮字幕服务");
        wm=(WindowManager)getSystemService(WINDOW_SERVICE);
        createNotification();
    }
    @Override public int onStartCommand(Intent intent,int flags,int id){
        String action=intent==null?"<null>":String.valueOf(intent.getAction());
        recordState("收到启动命令","action="+action);
        if(intent!=null&&ACTION_HIDE.equals(intent.getAction())){
            removePanel();recordState("已隐藏","用户关闭了悬浮字幕");stopSelf();return START_NOT_STICKY;
        }
        if(!Settings.canDrawOverlays(this)){
            recordState("启动失败","Android 未授予显示在其他应用上层权限");
            stopSelf();return START_NOT_STICKY;
        }
        try{
            startForeground(4301,notification());
            recordState("前台服务已启动","正在创建悬浮窗口");
            showPanel();
        }catch(Exception e){
            recordState("启动异常",e.getClass().getSimpleName()+": "+String.valueOf(e.getMessage()));
            try{stopForeground(true);}catch(Exception ignored){}
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }
    private void createNotification(){if(Build.VERSION.SDK_INT>=26){NotificationManager nm=getSystemService(NotificationManager.class);nm.createNotificationChannel(new NotificationChannel("subtitle","TKLiveTrans 悬浮字幕",NotificationManager.IMPORTANCE_LOW));}}
    private Notification notification(){Notification.Builder b=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,"subtitle"):new Notification.Builder(this);return b.setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("TKLiveTrans").setContentText("透明悬浮字幕正在运行").setOngoing(true).build();}
    private void showPanel(){
        if(root!=null)return;
        readyUntil=android.os.SystemClock.uptimeMillis()+3500;
        LinearLayout container=new LinearLayout(this);container.setOrientation(LinearLayout.VERTICAL);container.setGravity(Gravity.CENTER);
        container.setPadding(dp(12),dp(7),dp(12),dp(7));
        // Keep a stable touch target even when both subtitle TextViews are GONE.
        container.setMinimumWidth(dp(220));
        container.setMinimumHeight(dp(44));
        GradientDrawable panelBg=new GradientDrawable();
        panelBg.setColor(0x99000000);panelBg.setCornerRadius(dp(10));
        container.setBackground(panelBg);
        LinearLayout captions=new LinearLayout(this);captions.setOrientation(LinearLayout.VERTICAL);captions.setGravity(Gravity.CENTER);
        originalView=new TextView(this);originalView.setTextColor(originalColor);originalView.setTextSize(originalSize);originalView.setGravity(Gravity.CENTER);originalView.setTypeface(Typeface.DEFAULT,Typeface.BOLD);originalView.setShadowLayer(4f,1f,2f,Color.BLACK);originalView.setMaxLines(3);
        translatedView=new TextView(this);translatedView.setText("字幕窗口已就绪");translatedView.setTextColor(translatedColor);translatedView.setTextSize(translatedSize);translatedView.setGravity(Gravity.CENTER);translatedView.setTypeface(Typeface.DEFAULT,Typeface.BOLD);translatedView.setShadowLayer(4f,1f,2f,Color.BLACK);translatedView.setMaxLines(3);
        captions.addView(originalView,new LinearLayout.LayoutParams(-1,-2));captions.addView(translatedView,new LinearLayout.LayoutParams(-1,-2));container.addView(captions,new LinearLayout.LayoutParams(-1,-2));
        // Attach drag handling to the outer panel, not the text container.
        // The text container can collapse to zero height when no subtitle is available.
        container.setOnTouchListener(this::dragTouch);
        int type=Build.VERSION.SDK_INT>=26?WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY:WindowManager.LayoutParams.TYPE_PHONE;
        params=new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT,type,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN|WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT);
        params.gravity=Gravity.TOP|Gravity.CENTER_HORIZONTAL;params.x=0;params.y=dp(110);
        try{
            wm.addView(container,params);
            root=container;
            recordState("悬浮窗口已创建","WindowManager.addView 成功；窗口已显示");
            handler.post(updater);
        }catch(Exception e){
            root=null;
            recordState("窗口创建失败",e.getClass().getSimpleName()+": "+String.valueOf(e.getMessage()));
            try{stopForeground(true);}catch(Exception ignored){}
            stopSelf();
        }
    }
    private boolean dragTouch(View v,MotionEvent e){
        switch(e.getAction()){
            case MotionEvent.ACTION_DOWN:downX=e.getRawX();downY=e.getRawY();startX=params.x;startY=params.y;return true;
            case MotionEvent.ACTION_MOVE:params.x=startX+(int)(e.getRawX()-downX);params.y=startY+(int)(e.getRawY()-downY);try{wm.updateViewLayout(root,params);}catch(Exception ignored){}return true;
            case MotionEvent.ACTION_UP:return true;
        }return true;
    }
    private void applyStyle(){originalView.setTextColor(originalColor);translatedView.setTextColor(translatedColor);originalView.setTextSize(originalSize);translatedView.setTextSize(translatedSize);}
    private void removePanel(){handler.removeCallbacks(updater);if(root!=null){try{wm.removeView(root);}catch(Exception ignored){}root=null;originalView=null;translatedView=null;}try{stopForeground(true);}catch(Exception ignored){}}
    @Override public void onDestroy(){
        removePanel();
        recordState("服务已停止","悬浮字幕服务已结束");
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent i){return null;}
}