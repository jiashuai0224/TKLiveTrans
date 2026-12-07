package com.tklivetrans;

import android.app.*;
import android.content.*;
import android.graphics.PixelFormat;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.util.Locale;

public final class FloatingSubtitleService extends Service {
    public static final String ACTION_SHOW="com.tklivetrans.FLOAT_SHOW";
    public static final String ACTION_HIDE="com.tklivetrans.FLOAT_HIDE";
    private WindowManager wm;
    private View panel;
    private TextView caption;
    private WindowManager.LayoutParams params;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private float downX,downY,startX,startY;
    private boolean showOriginal=false;
    private float textSize=18f;
    private final Runnable updater=new Runnable(){@Override public void run(){
        if(caption!=null){
            var p=getSharedPreferences("transcript",MODE_PRIVATE);
            String zh=p.getString("last_translation","");
            String en=p.getString("last_text","");
            String value=showOriginal && !en.isEmpty()?en+"\n"+zh:zh;
            if(value==null||value.trim().isEmpty()) value="等待主播讲话…";
            caption.setText(value);
        }
        handler.postDelayed(this,500);
    }};
    @Override public void onCreate(){super.onCreate();wm=(WindowManager)getSystemService(WINDOW_SERVICE);createNotification();}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(intent!=null&&ACTION_HIDE.equals(intent.getAction())){removePanel();stopSelf();return START_NOT_STICKY;}
        if(!Settings.canDrawOverlays(this)){stopSelf();return START_NOT_STICKY;}
        startForeground(4301,notification());
        showPanel();return START_STICKY;
    }
    private void createNotification(){if(Build.VERSION.SDK_INT>=26){NotificationManager nm=getSystemService(NotificationManager.class);nm.createNotificationChannel(new NotificationChannel("subtitle","TKLiveTrans 悬浮字幕",NotificationManager.IMPORTANCE_LOW));}}
    private Notification notification(){Notification.Builder b=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,"subtitle"):new Notification.Builder(this);return b.setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("TKLiveTrans").setContentText("悬浮字幕正在运行").setOngoing(true).build();}
    private void showPanel(){
        if(panel!=null)return;
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);box.setPadding(16,10,16,10);box.setBackgroundColor(0xCC111111);
        TextView tools=new TextView(this);tools.setText("TKLiveTrans  ·  拖动此处移动   原文/中文   A−  A+  ×");tools.setTextColor(0xFFBBBBBB);tools.setTextSize(11);box.addView(tools);
        caption=new TextView(this);caption.setTextColor(0xFFFFFFFF);caption.setTextSize(textSize);caption.setGravity(Gravity.CENTER);caption.setText("等待主播讲话…");caption.setMaxLines(5);box.addView(caption);
        tools.setOnTouchListener((v,e)->{switch(e.getAction()){case MotionEvent.ACTION_DOWN:downX=e.getRawX();downY=e.getRawY();startX=params.x;startY=params.y;return true;case MotionEvent.ACTION_MOVE:params.x=startX+(int)(e.getRawX()-downX);params.y=startY+(int)(e.getRawY()-downY);try{wm.updateViewLayout(panel,params);}catch(Exception ignored){}return true;case MotionEvent.ACTION_UP:float dx=e.getRawX()-downX;if(Math.abs(dx)<12){float x=e.getX();if(x>tools.getWidth()*.88f){removePanel();stopSelf();}else if(x>tools.getWidth()*.72f){textSize=Math.min(30,textSize+2);caption.setTextSize(textSize);}else if(x>tools.getWidth()*.56f){textSize=Math.max(12,textSize-2);caption.setTextSize(textSize);}else{showOriginal=!showOriginal;}}return true;}return true;});
        int type=Build.VERSION.SDK_INT>=26?WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY:WindowManager.LayoutParams.TYPE_PHONE;
        params=new WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,WindowManager.LayoutParams.WRAP_CONTENT,type,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,PixelFormat.TRANSLUCENT);
        params.gravity=Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL;params.y=120;
        try{wm.addView(box,params);panel=box;handler.post(updater);}catch(Exception e){panel=null;stopSelf();}
    }
    private void removePanel(){handler.removeCallbacks(updater);if(panel!=null){try{wm.removeView(panel);}catch(Exception ignored){}panel=null;caption=null;}try{stopForeground(true);}catch(Exception ignored){}}
    @Override public void onDestroy(){removePanel();super.onDestroy();}
    @Override public android.os.IBinder onBind(Intent i){return null;}
}