package com.tklivetrans;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

public final class TranslationClient {
    public static final String LIBRE="LibreTranslate";
    public static final String MYMEMORY="MyMemory";
    private TranslationClient() {}

    public static String translate(Context context, String text) throws Exception {
        SharedPreferences p=context.getSharedPreferences("translation",0);
        String provider=p.getString("provider",LIBRE);
        String target=p.getString("target","zh");
        if (MYMEMORY.equals(provider)) return myMemory(text,target);
        String base=p.getString("endpoint","https://libretranslate.com").trim();
        if (base.isEmpty()) throw new IOException("请填写 LibreTranslate 服务地址");
        String url=base.replaceAll("/+$","") ;
        if (!url.endsWith("/translate")) url += "/translate";
        JSONObject body=new JSONObject();
        body.put("q",text); body.put("source","auto"); body.put("target",target); body.put("format","text");
        String key=p.getString("api_key","");
        if(!key.isEmpty()) body.put("api_key",key);
        JSONObject result=postJson(url,body);
        String translated=result.optString("translatedText","").trim();
        if(translated.isEmpty()) throw new IOException("LibreTranslate 未返回译文："+result);
        return translated;
    }

    public static String test(Context context, String text) throws Exception {
        return translate(context,text);
    }

    private static JSONObject postJson(String address, JSONObject body) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection();
        c.setRequestMethod("POST"); c.setConnectTimeout(12000); c.setReadTimeout(25000); c.setDoOutput(true);
        c.setRequestProperty("Content-Type","application/json; charset=UTF-8");
        try(OutputStream o=c.getOutputStream()){o.write(body.toString().getBytes(StandardCharsets.UTF_8));}
        int code=c.getResponseCode();
        InputStream in=code>=200&&code<300?c.getInputStream():c.getErrorStream();
        String response=read(in); c.disconnect();
        if(code<200||code>=300) throw new IOException("HTTP "+code+"："+response);
        return new JSONObject(response);
    }

    private static String myMemory(String text,String target) throws Exception {
        // MyMemory is a community translation service. Its public endpoint has usage limits.
        String pair="autodetect|"+("zh".equals(target)?"zh-CN":target);
        String address="https://api.mymemory.translated.net/get?q="+URLEncoder.encode(text,"UTF-8")+
                "&langpair="+URLEncoder.encode(pair,"UTF-8");
        HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection();
        c.setConnectTimeout(12000); c.setReadTimeout(20000);
        int code=c.getResponseCode();
        InputStream in=code>=200&&code<300?c.getInputStream():c.getErrorStream();
        String response=read(in); c.disconnect();
        if(code<200||code>=300) throw new IOException("MyMemory HTTP "+code+"："+response);
        JSONObject json=new JSONObject(response);
        String translated=json.optJSONObject("responseData")==null?"":json.getJSONObject("responseData").optString("translatedText","").trim();
        if(translated.isEmpty() || "QUERY LENGTH LIMIT EXCEEDED".equalsIgnoreCase(translated))
            throw new IOException("MyMemory 未返回有效译文："+json.optString("responseDetails"));
        return translated;
    }

    private static String read(InputStream in) throws IOException {
        if(in==null)return "";
        try(InputStream input=in; ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] b=new byte[4096]; int n; while((n=input.read(b))!=-1)out.write(b,0,n);
            return out.toString("UTF-8");
        }
    }
}
