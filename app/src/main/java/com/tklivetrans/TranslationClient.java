package com.tklivetrans;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;

public final class TranslationClient {
    public static final String GOOGLE="Google 翻译（免 Key）";
    public static final String MYMEMORY="MyMemory";
    private TranslationClient() {}
    public static String translate(Context context,String text) throws Exception {
        SharedPreferences p=context.getSharedPreferences("translation",0);
        String provider=p.getString("provider",GOOGLE);
        String target=p.getString("target","zh-CN");
        return MYMEMORY.equals(provider)?myMemory(text,target):google(text,target);
    }
    public static String test(Context context,String text) throws Exception { return translate(context,text); }
    private static String google(String text,String target) throws Exception {
        String to=target==null||target.isEmpty()||"zh-Hans".equals(target)?"zh-CN":target;
        String address="https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl="+URLEncoder.encode(to,"UTF-8")+"&dt=t&q="+URLEncoder.encode(text,"UTF-8");
        HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection();
        c.setRequestMethod("GET");c.setConnectTimeout(12000);c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
        c.setRequestProperty("Accept","application/json,text/plain,*/*");
        int code=c.getResponseCode();InputStream in=code>=200&&code<300?c.getInputStream():c.getErrorStream();
        String response=read(in);c.disconnect();
        if(code<200||code>=300)throw new IOException("Google 翻译 HTTP "+code+"："+response);
        JSONArray segments=new JSONArray(response).optJSONArray(0);
        if(segments==null)throw new IOException("Google 翻译返回格式异常");
        StringBuilder result=new StringBuilder();
        for(int i=0;i<segments.length();i++){JSONArray s=segments.optJSONArray(i);if(s!=null&&s.length()>0&&!s.isNull(0)){String part=s.optString(0,"");if(!part.isEmpty())result.append(part);}}
        String translated=result.toString().trim();if(translated.isEmpty())throw new IOException("Google 翻译没有返回译文");return translated;
    }
    private static String myMemory(String text,String target) throws Exception {
        String to=("zh".equals(target)||"zh-Hans".equals(target))?"zh-CN":target;
        String pair="autodetect|"+to;
        String address="https://api.mymemory.translated.net/get?q="+URLEncoder.encode(text,"UTF-8")+"&langpair="+URLEncoder.encode(pair,"UTF-8");
        HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection();c.setConnectTimeout(12000);c.setReadTimeout(20000);
        int code=c.getResponseCode();InputStream in=code>=200&&code<300?c.getInputStream():c.getErrorStream();
        String response=read(in);c.disconnect();if(code<200||code>=300)throw new IOException("MyMemory HTTP "+code+"："+response);
        JSONObject json=new JSONObject(response);String translated=json.optJSONObject("responseData")==null?"":json.getJSONObject("responseData").optString("translatedText","").trim();
        if(translated.isEmpty()||translated.toUpperCase().contains("MYMEMORY WARNING"))throw new IOException("MyMemory 未返回有效译文："+json.optString("responseDetails"));return translated;
    }
    private static String read(InputStream in)throws IOException{
        if(in==null)return "";try(InputStream input=in;ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[4096];int n;while((n=input.read(b))!=-1)out.write(b,0,n);return out.toString("UTF-8");}
    }
}