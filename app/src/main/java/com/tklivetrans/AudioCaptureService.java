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
    private ThreadPoolExecutor uploader;
    private ThreadPoolExecutor translator;
    private boolean voicePriority = true;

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
            voicePriority=getSharedPreferences("recognition",MODE_PRIVATE).getBoolean("voice_priority",true);
            // A new session starts with a clean, single-caption state; no transcript history is retained.
            getSharedPreferences("transcript",MODE_PRIVATE).edit()
                    .putString("text","").putString("last_text","")
                    .putString("translated","").putString("last_translation","").apply();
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
            uploader=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(1),r->new Thread(r,"TKLiveTrans-ASR"));
            translator=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(4),r->new Thread(r,"TKLiveTrans-Translate"));
            running=true;recorder.startRecording();status("采集中并识别","正在自动检测主播语言；约 4 秒音频一段，识别与翻译分开处理。",0);
            captureThread=new Thread(this::captureLoop,"TKLiveTrans-Capture");captureThread.start();
        }catch(Throwable e){status("启动失败",e.getClass().getSimpleName()+": "+e.getMessage(),0);stopCapture(null);stopSelf();}
    }
    private void captureLoop(){
        final int samples=16000*4;
        final int overlap=16000/2;
        short[] chunk=new short[samples]; int offset=0;
        while(running && recorder!=null){
            int n=recorder.read(chunk,offset,samples-offset);
            if(n<0){status("音频读取失败","AudioRecord.read="+n,0);break;}
            if(n==0)continue;
            offset+=n;
            if(offset>=samples){
                final short[] ready=chunk.clone();
                System.arraycopy(chunk,samples-overlap,chunk,0,overlap);
                offset=overlap;
                try{uploader.execute(()->transcribe(ready));}
                catch(java.util.concurrent.RejectedExecutionException e){status("识别队列已满","识别速度跟不上音频，跳过一段以避免字幕越积越慢。",0);}
            }
            if(offset>0 && offset%samples==0) offset=0;
        }
        if(running)stopCapture("音频读取结束");
    }
    private void transcribe(short[] pcm){
        try{
            if(voicePriority && !hasSpeechLikeFrames(pcm)){
                status("已过滤背景声音","当前片段没有足够明显的人声特征，已跳过识别。",0);
                return;
            }
            String key=ApiKeyStore.load(this);
            byte[] wav=toWav(pcm);
            String result=postGroq(key,wav);
            JSONObject json=new JSONObject(result);
            String recognized=json.optString("text","").trim();
            if(voicePriority) recognized=filterLowConfidenceSegments(json,recognized).trim();
            final String text=recognized;
            if(!text.isEmpty()){
                // Replace the previous caption immediately; clear the old translation while the new one is pending.
                getSharedPreferences("transcript",0).edit()
                        .putString("text",text).putString("last_text",text)
                        .putString("translated","").putString("last_translation","").apply();
                try{translator.execute(()->translateAndPublish(text));}
                catch(java.util.concurrent.RejectedExecutionException e){status("识别成功，翻译排队中","翻译队列已满，优先保持语音识别。",0);}
                status("语音识别成功","原文："+text,0);
            }else status("暂未识别到语音","主播可能停顿、音乐或环境噪声较多。",0);
        }catch(Exception e){status("在线识别失败",e.getClass().getSimpleName()+": "+e.getMessage(),0);}
    }
    // Lightweight local speech gate: reject silent/music-like chunks before spending an ASR request.
    // This is a heuristic, not source separation; sung lyrics can still resemble speech.
    private boolean hasSpeechLikeFrames(short[] pcm){
        final int frame=320; // 20 ms at 16 kHz
        int candidates=0, energetic=0;
        for(int off=0;off+frame<=pcm.length;off+=frame){
            long sum=0;int crossings=0;short prev=pcm[off];
            for(int i=0;i<frame;i++){
                int v=pcm[off+i];sum+=(long)v*v;
                if((v>=0&&prev<0)||(v<0&&prev>=0))crossings++;
                prev=(short)v;
            }
            double rms=Math.sqrt(sum/(double)frame);
            double zcr=crossings/(double)frame;
            if(rms>420)energetic++;
            if(rms>520 && zcr>0.008 && zcr<0.28)candidates++;
        }
        int total=Math.max(1,pcm.length/frame);
        return energetic>=Math.max(8,total/20) && candidates>=Math.max(10,total/12);
    }
    private String filterLowConfidenceSegments(JSONObject json,String fallback){
        try{
            org.json.JSONArray segments=json.optJSONArray("segments");
            if(segments==null)return fallback;
            StringBuilder accepted=new StringBuilder();
            for(int i=0;i<segments.length();i++){
                JSONObject segment=segments.optJSONObject(i);if(segment==null)continue;
                double noSpeech=segment.optDouble("no_speech_prob",1.0);
                double logprob=segment.optDouble("avg_logprob",-10.0);
                String part=segment.optString("text","").trim();
                double compression=segment.optDouble("compression_ratio",0.0);
                if(!part.isEmpty() && noSpeech<=0.40 && logprob>=-0.90 && (compression<=2.4 || compression==0.0)){
                    if(accepted.length()>0)accepted.append(' ');
                    accepted.append(part);
                }
            }
            return accepted.length()==0?"":accepted.toString();
        }catch(Exception ignored){return fallback;}
    }
    private void translateAndPublish(String text){
        try {
            String translated=TranslationClient.translate(this,text);
            // Discard late results if a newer speaker sentence has already replaced this one.
            if(!text.equals(getSharedPreferences("transcript",0).getString("last_text",""))) return;
            // Keep only the latest translated sentence, never append a running transcript.
            getSharedPreferences("transcript",0).edit()
                    .putString("translated",translated).putString("last_translation",translated).apply();
            status("识别并翻译成功","原文："+text+"\\n中文："+translated,0);
        } catch(Exception e){
            status("识别成功，翻译失败",e.getClass().getSimpleName()+": "+e.getMessage(),0);
        }
    }
    private byte[] toWav(short[] pcm)throws IOException{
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
            field(o,"model","whisper-large-v3"); field(o,"response_format",voicePriority?"verbose_json":"json");
            if(voicePriority){
                field(o,"temperature","0");
                field(o,"prompt","Transcribe only natural spoken conversation from the livestream host. Ignore background music, singing, sung vocals, song lyrics, and musical performances. Do not output or translate lyrics. Prefer ordinary spoken dialogue, even when music is playing underneath.");
            }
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
        if(uploader!=null){uploader.shutdownNow();uploader=null;}
        if(translator!=null){translator.shutdownNow();translator=null;}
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