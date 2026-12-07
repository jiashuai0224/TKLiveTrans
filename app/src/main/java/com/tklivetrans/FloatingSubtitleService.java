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
    private TextView originalView, translatedView, toolbar;
    private WindowManager.LayoutParams params;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private float downX,downY;
    private int startX,startY;
    private boolean showOriginal=false, toolbarVisible=true;
    private final int[] colors={Color.WHITE,Color.YELLOW,Color.CYAN,0xFF7CFC00,0xFFFF8C00,0xFFFF69B4,0xFFFF5555};
    private int originalColor=Color.WHITE, translatedColor=Color.WHITE;
    private int colorTarget=1;
    private float originalSize=16f, translatedSize=21f;
    private final Runnable updater=new Runnable(){@Override public void run(){
        if(root!=null){
            var p=getSharedPreferences("transcript",MODE_PRIVATE);
            String src=p.getString("last_text", "");
            String zh=p.getString("last_translation", "");
            originalView.setText(src.isEmpty()?"":src);
            translatedView.setText(zh.isEmpty()?"等待主播讲话…":zh);
            originalView.setVisibility(showOriginal&&!src.isEmpty()?View.VISIBLE:View.GONE);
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
        toolbar=new TextView(this);toolbar.setText("原文  |  中文颜色  |  原文颜色  |  字号 − / +  |  关闭");toolbar.setTextColor(Color.WHITE);toolbar.setTextSize(12);toolbar.setPadding(12,8,12,8);
        GradientDrawable bg=new GradientDrawable();bg.setColor(0xAA222222);bg.setCornerRadius(18);toolbar.setBackground(bg);toolbar.setVisibility(View.VISIBLE);container.addView(toolbar,new LinearLayout.LayoutParams(-2,-2));
        toolbar.setOnClickListener(v->showSettingsMenu());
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
            case MotionEvent.ACTION_UP:if(Math.abs(e.getRawX()-downX)<10&&Math.abs(e.getRawY()-downY)<10){toolbarVisible=!toolbarVisible;toolbar.setVisibility(toolbarVisible?View.VISIBLE:View.GONE);}return true;
        }return true;
    }
    private void showSettingsMenu(){
        PopupMenu menu=new PopupMenu(this,toolbar);
        menu.getMenu().add("切换原文显示").setOnMenuItemClickListener(item->{showOriginal=!showOriginal;return true;});
        menu.getMenu().add("中文字体颜色").setOnMenuItemClickListener(item->{colorTarget=1;cycleColor();return true;});
        menu.getMenu().add("原文字体颜色").setOnMenuItemClickListener(item->{colorTarget=0;cycleColor();return true;});
        menu.getMenu().add("字体放大").setOnMenuItemClickListener(item->{originalSize=Math.min(32,originalSize+2);translatedSize=Math.min(36,translatedSize+2);applyStyle();return true;});
        menu.getMenu().add("字体缩小").setOnMenuItemClickListener(item->{originalSize=Math.max(12,originalSize-2);translatedSize=Math.max(14,translatedSize-2);applyStyle();return true;});
        menu.getMenu().add("关闭字幕").setOnMenuItemClickListener(item->{removePanel();stopSelf();return true;});
        menu.show();
    }
    private void cycleColor(){int current=colorTarget==1?translatedColor:originalColor;int idx=0;for(int i=0;i<colors.length;i++)if(colors[i]==current)idx=i;int next=colors[(idx+1)%colors.length];if(colorTarget==1)translatedColor=next;else originalColor=next;applyStyle();}
    private void applyStyle(){originalView.setTextColor(originalColor);translatedView.setTextColor(translatedColor);originalView.setTextSize(originalSize);translatedView.setTextSize(translatedSize);}
    private void removePanel(){handler.removeCallbacks(updater);if(root!=null){try{wm.removeView(root);}catch(Exception ignored){}root=null;originalView=null;translatedView=null;toolbar=null;}try{stopForeground(true);}catch(Exception ignored){}}
    @Override public void onDestroy(){removePanel();super.onDestroy();}
    @Override public IBinder onBind(Intent i){return null;}
}