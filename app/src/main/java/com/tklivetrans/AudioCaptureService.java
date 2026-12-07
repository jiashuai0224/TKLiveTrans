package com.tklivetrans;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class AudioCaptureService extends Service {
    public static final String ACTION_START="com.tklivetrans.AUDIO_START", ACTION_STOP="com.tklivetrans.AUDIO_STOP";
    public static final String EXTRA_RESULT_CODE="result_code", EXTRA_RESULT_DATA="result_data";
    private static final String CHANNEL="asr", BOUNDARY="----TKLiveTransBoundary7MA4YWxkTrZu0gW";
    private volatile boolean running;
    private AudioRecord recorder;
    private MediaProjection projection;
    private Thread captureThread;
    private ThreadPoolExecutor uploader;\n    private ThreadPoolExecutor translator;

    @Override public void onCreate(){super.onCreate(); if(Build.VERSION.SDK_INT>=26){
        NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,"TKLiveTrans 在线识别",NotificationManager.IMPORTANCE_LOW));
    }}
    @Override public int onStartCommand(Intent i,int f,int id){
        if(i==null)return START_NOT_STICKY;
        if(ACTION_STOP.equals(i.getAction())){stopCapture("已停止");stopSelf();return START_NOT_STICKY;}
        if(ACTION_START.equals(i.getAction())){int code=i.getIntExtra(EXTRA_RESULT_CODE,0); Intent data=i.getParcelableExtra(EXTRA_RESULT_DATA);startCapture(code,data);}
        return START_NOT_STICKY;
    }
    private void startCapture(int code,Intent data){
        if(Build.VERSION.SDK_INT<29){status("不支持","需要 Android 10+",0);stopSelf();return;}
        try{
            String apiKey=ApiKeyStore.load(this);
            if(apiKey.isEmpty()){status("缺少 API Key","请先在主界面保存 Groq API Key",0);stopSelf();return;}
            startForeground(4300,notification("正在识别直播语音"),ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            projection=((MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE)).getMediaProjection(code,data);
            projection.registerCallback(new MediaProjection.Callback(){@Override public void onStop(){stopCapture("系统捕获已停止");stopSelf();}},new Handler(Looper.getMainLooper()));
            AudioPlaybackCaptureConfiguration cfg=new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(android.media.AudioAttributes.USAGE_GAME).build();
            AudioFormat fmt=new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
            int buf=Math.max(min>0?min*2:8192,8192);
            recorder=new AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(buf).setAudioPlaybackCaptureConfig(cfg).build();
            if(recorder.getState()!=AudioRecord.STATE_INITIALIZED)throw new IllegalStateException("AudioRecord 初始化失败");
            uploader=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(1),r->new Thread(r,"TKLiveTrans-ASR"));\n            translator=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(4),r->new Thread(r,"TKLiveTrans-Translate"));
            running=true;recorder.startRecording();status("采集中并识别","正在自动检测主播语言；约 4 秒音频一段，识别与翻译分开处理。",0);
            captureThread=new Thread(this::captureLoop,"TKLiveTrans-Capture");captureThread.start();
        }catch(Throwable e){status("启动失败",e.getClass().getSimpleName()+": "+e.getMessage(),0);stopCapture(null);stopSelf();}
    }
    private void captureLoop(){
        final int samples=16000*8;
        short[] chunk=new short[samples]; int offset=0;
        while(running && recorder!=null){
            int n=recorder.read(chunk,offset,samples-offset);
            if(n<0){status("音频读取失败","AudioRecord.read="+n,0);break;}
            if(n==0)continue;
            offset+=n;
            if(offset>=samples){
                final short[] ready=chunk.clone(); offset=0;
                try{uploader.execute(()->transcribe(ready));}
                catch(java.util.concurrent.RejectedExecutionException e){status("识别队列已满","网络较慢，丢弃一段旧音频以保持实时性。",0);}
            }
            if(offset>0 && offset%samples==0) offset=0;
        }
        if(running)stopCapture("音频读取结束");
    }
    private void transcribe(short[] pcm){
        try{
            String key=ApiKeyStore.load(this);
            byte[] wav=toWav(pcm);
            String result=postGroq(key,wav);
            JSONObject json=new JSONObject(result);
            String text=json.optString("text","").trim();
            if(!text.isEmpty()){
                String old=getSharedPreferences("transcript",0).getString("text","");
                String combined=(old.isEmpty()?"":old+"\n")+text;
                if(combined.length()>4000)combined=combined.substring(combined.length()-4000);
                getSharedPreferences("transcript",0).edit().putString("text",combined).putString("last_text",text).apply();
                try {
                    String translated=TranslationClient.translate(this,text);
                    String oldZh=getSharedPreferences("transcript",0).getString("translated","");
                    String combinedZh=(oldZh.isEmpty()?"":oldZh+"\n")+translated;
                    if(combinedZh.length()>4000)combinedZh=combinedZh.substring(combinedZh.length()-4000);
                    getSharedPreferences("transcript",0).edit().putString("translated",combinedZh).putString("last_translation",translated).apply();
                    status("识别并翻译成功","原文："+text+"\n中文："+translated,0);
                } catch(Exception translationError) {
                    status("识别成功，翻译失败",translationError.getClass().getSimpleName()+": "+translationError.getMessage(),0);
                }
            }else status("暂未识别到语音","主播可能停顿、音乐或环境噪声较多。",0);
        }catch(Exception e){status("在线识别失败",e.getClass().getSimpleName()+": "+e.getMessage(),0);}
    }
    private void translateAndPublish(String text){\n        try {\n            String translated=TranslationClient.translate(this,text);\n            String oldZh=getSharedPreferences("transcript",0).getString("translated","");\n            String combinedZh=(oldZh.isEmpty()?"":oldZh+"\\n")+translated;\n            if(combinedZh.length()>4000)combinedZh=combinedZh.substring(combinedZh.length()-4000);\n            getSharedPreferences("transcript",0).edit().putString("translated",combinedZh).putString("last_translation",translated).apply();\n            status("识别并翻译成功","原文："+text+"\\n中文："+translated,0);\n        } catch(Exception e){status("识别成功，翻译失败",e.getClass().getSimpleName()+": "+e.getMessage(),0);}\n    }\n    private byte[] toWav(short[] pcm)throws IOException{
        int data=pcm.length*2; ByteArrayOutputStream b=new ByteArrayOutputStream(44+data);
        DataOutputStream o=new DataOutputStream(b);
        o.writeBytes("RIFF");writeInt(o,36+data);o.writeBytes("WAVE");o.writeBytes("fmt ");writeInt(o,16);
        writeShort(o,1);writeShort(o,1);writeInt(o,16000);writeInt(o,32000);writeShort(o,2);writeShort(o,16);
        o.writeBytes("data");writeInt(o,data);
        for(short s:pcm){o.writeByte(s&255);o.writeByte((s>>8)&255);}
        return b.toByteArray();
    }
    private void writeInt(DataOutputStream o,int v)throws IOException{o.writeByte(v);o.writeByte(v>>8);o.writeByte(v>>16);o.writeByte(v>>24);}
    private void writeShort(DataOutputStream o,int v)throws IOException{o.writeByte(v);o.writeByte(v>>8);}
    private String postGroq(String key,byte[] wav)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection();
        c.setRequestMethod("POST");c.setConnectTimeout(15000);c.setReadTimeout(30000);c.setDoOutput(true);
        c.setRequestProperty("Authorization","Bearer "+key);c.setRequestProperty("Content-Type","multipart/form-data; boundary="+BOUNDARY);
        try(DataOutputStream o=new DataOutputStream(c.getOutputStream())){
            field(o,"model","whisper-large-v3"); field(o,"response_format","json");
            o.writeBytes("--"+BOUNDARY+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"live.wav\"\r\nContent-Type: audio/wav\r\n\r\n");
            o.write(wav);o.writeBytes("\r\n--"+BOUNDARY+"--\r\n");o.flush();
        }
        int code=c.getResponseCode();InputStream in=code>=200&&code<300?c.getInputStream():c.getErrorStream();
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[4096];int n;while((n=in.read(buf))!=-1)out.write(buf,0,n);
        String body=out.toString("UTF-8");c.disconnect();
        if(code<200||code>=300)throw new IOException("Groq HTTP "+code+": "+body);
        return body;
    }
    private void field(DataOutputStream o,String name,String value)throws IOException{
        o.writeBytes("--"+BOUNDARY+"\r\nContent-Disposition: form-data; name=\""+name+"\"\r\n\r\n"+value+"\r\n");
    }
    private synchronized void stopCapture(String message){
        running=false;
        try{if(recorder!=null){recorder.stop();recorder.release();}}catch(Throwable ignored){} recorder=null;
        if(uploader!=null){uploader.shutdownNow();uploader=null;}\n        if(translator!=null){translator.shutdownNow();translator=null;}
        try{if(projection!=null)projection.stop();}catch(Throwable ignored){} projection=null;
        if(message!=null)status(message,"",0);
        try{stopForeground(true);}catch(Throwable ignored){}
    }
    private void status(String s,String d,long rms){
        getSharedPreferences("audio",0).edit().putString("status",s).putString("detail",d).putLong("rms",rms).apply();
        android.util.Log.i("TKLiveTrans-ASR",s+" / "+d);
    }
    private Notification notification(String text){
        if(Build.VERSION.SDK_INT>=26)return new Notification.Builder(this,CHANNEL).setContentTitle("TKLiveTrans").setContentText(text).setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build();
        return new Notification.Builder(this).setContentTitle("TKLiveTrans").setContentText(text).setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build();
    }
    @Override public void onDestroy(){stopCapture(null);super.onDestroy();}
    @Override public IBinder onBind(Intent i){return null;}
}