package com.tklivetrans;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

public final class TranslationClient {
    public static final String MICROSOFT="Microsoft Translator";
    public static final String MYMEMORY="MyMemory";
    private TranslationClient() {}

    public static String translate(Context context, String text) throws Exception {
        SharedPreferences p=context.getSharedPreferences("translation",0);
        String provider=p.getString("provider",MICROSOFT);
        String target=p.getString("target","zh-Hans");
        if (MYMEMORY.equals(provider)) return myMemory(text,"zh".equals(target)?"zh":target);
        return microsoft(text,p.getString("microsoft_key","").trim(),p.getString("microsoft_region","").trim(),target);
    }

    public static String test(Context context, String text) throws Exception {
        return translate(context,text);
    }

    private static String microsoft(String text,String key,String region,String target) throws Exception {
        if(key.isEmpty()) throw new IOException("请先填写 Microsoft Translator API Key");
        String to=("zh".equals(target) || target.isEmpty())?"zh-Hans":target;
        String address="https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to="+URLEncoder.encode(to,"UTF-8");
        JSONArray body=new JSONArray().put(new JSONObject().put("Text",text));
        HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection();
        c.setRequestMethod("POST"); c.setConnectTimeout(12000); c.setReadTimeout(25000); c.setDoOutput(true);
        c.setRequestProperty("Ocp-Apim-Subscription-Key",key);
        if(!region.isEmpty()) c.setRequestProperty("Ocp-Apim-Subscription-Region",region);
        c.setRequestProperty("Content-Type","application/json; charset=UTF-8");
        try(OutputStream o=c.getOutputStream()){o.write(body.toString().getBytes(StandardCharsets.UTF_8));}
        int code=c.getResponseCode();
        InputStream in=code>=200&&code<300?c.getInputStream():c.getErrorStream();
        String response=read(in); c.disconnect();
        if(code<200||code>=300) throw new IOException("Microsoft Translator HTTP "+code+"："+response);
        JSONArray result=new JSONArray(response);
        if(result.length()==0) throw new IOException("Microsoft Translator 未返回译文");
        JSONArray translations=result.getJSONObject(0).optJSONArray("translations");
        if(translations==null||translations.length()==0) throw new IOException("Microsoft Translator 返回内容中没有译文");
        String translated=translations.getJSONObject(0).optString("text","").trim();
        if(translated.isEmpty()) throw new IOException("Microsoft Translator 返回空译文");
        return translated;
    }

    private static String myMemory(String text,String target) throws Exception {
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
        if(translated.isEmpty() || translated.toUpperCase().contains("MYMEMORY WARNING"))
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