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
            originalView.setVisibility(showOriginal&&!src.isEmpty()?View.VISIBLE:View.GONE);
            translatedView.setVisibility(zh.isEmpty()?View.GONE:View.VISIBLE);
            applyStyle();
        }
        handler.postDelayed(this,350);
    }};
    @Override public void onCreate(){super.onCreate();wm=(WindowManager)getSystemService(WINDOW_SERVICE);createNotification();}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(intent!=null&&ACTION_HIDE.equals(intent.getAction())){removePanel();stopSelf();return START_NOT_STICKY;}
        if(!Settings.canDrawOverlays(this)){stopSelf();return START_NOT_STICKY;}
        startForeground(4301,notification());showPanel();return START_STICKY;
    }
    private void createNotification(){if(Build.VERSION.SDK_INT>=26){NotificationManager nm=getSystemService(NotificationManager.class);nm.createNotificationChannel(new NotificationChannel("subtitle","TKLiveTrans 悬浮字幕",NotificationManager.IMPORTANCE_LOW));}}
    private Notification notification(){Notification.Builder b=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,"subtitle"):new Notification.Builder(this);return b.setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("TKLiveTrans").setContentText("透明悬浮字幕正在运行").setOngoing(true).build();}
    private void showPanel(){
        if(root!=null)return;
        LinearLayout container=new LinearLayout(this);container.setOrientation(LinearLayout.VERTICAL);container.setGravity(Gravity.CENTER);
        container.setPadding(8,4,8,4);
        LinearLayout captions=new LinearLayout(this);captions.setOrientation(LinearLayout.VERTICAL);captions.setGravity(Gravity.CENTER);
        originalView=new TextView(this);originalView.setTextColor(originalColor);originalView.setTextSize(originalSize);originalView.setGravity(Gravity.CENTER);originalView.setTypeface(Typeface.DEFAULT,Typeface.BOLD);originalView.setShadowLayer(4f,1f,2f,Color.BLACK);originalView.setMaxLines(3);
        translatedView=new TextView(this);translatedView.setTextColor(translatedColor);translatedView.setTextSize(translatedSize);translatedView.setGravity(Gravity.CENTER);translatedView.setTypeface(Typeface.DEFAULT,Typeface.BOLD);translatedView.setShadowLayer(4f,1f,2f,Color.BLACK);translatedView.setMaxLines(3);
        captions.addView(originalView,new LinearLayout.LayoutParams(-1,-2));captions.addView(translatedView,new LinearLayout.LayoutParams(-1,-2));container.addView(captions,new LinearLayout.LayoutParams(-1,-2));
        captions.setOnTouchListener(this::dragTouch);
        int type=Build.VERSION.SDK_INT>=26?WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY:WindowManager.LayoutParams.TYPE_PHONE;
        params=new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT,type,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN|WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT);
        params.gravity=Gravity.TOP|Gravity.LEFT;params.x=30;params.y=500;
        try{wm.addView(container,params);root=container;handler.post(updater);}catch(Exception e){root=null;stopSelf();}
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
    @Override public void onDestroy(){removePanel();super.onDestroy();}
    @Override public IBinder onBind(Intent i){return null;}
}