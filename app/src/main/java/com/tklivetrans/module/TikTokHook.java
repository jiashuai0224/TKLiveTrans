package com.tklivetrans.module;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.util.HashSet;
import java.util.Set;

/**
 * First-stage prototype: detects the TikTok live player Activity and known live Fragment lifecycle events.
 * It deliberately does not hook audio yet; audio capture must be validated on-device first.
 */
public final class TikTokHook implements IXposedHookLoadPackage {
    private static final String TAG = "[TKLiveTrans] ";
    private static final String TIKTOK = "com.zhiliaoapp.musically";
    private static final String ACTION = "com.tklivetrans.EVENT";
    private static final String LIVE_ACTIVITY = "com.ss.android.ugc.aweme.live.LivePlayActivity";
    private static final String LIVE_FRAGMENT = "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment";
    private static final String ROOM_FRAGMENT = "com.bytedance.android.livesdk.LiveRoomFragment";
    private static final Set<String> INSTALLED = new HashSet<>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TIKTOK.equals(lpparam.packageName)) return;
        XposedBridge.log(TAG + "loaded in TikTok " + lpparam.processName);
        emit("MODULE_LOADED", lpparam.processName, "handleLoadPackage");

        hookActivityLifecycle();
        hookLiveFragment(lpparam.classLoader, LIVE_FRAGMENT,
                new String[]{"onResume", "onPause", "onReveal", "onConceal", "startRoom", "endRoom", "enterRoom", "onRoomEnter", "onRoomStart", "onRoomChanged"});
        hookLiveFragment(lpparam.classLoader, ROOM_FRAGMENT,
                new String[]{"onResume", "onPause", "setup", "startRoom", "endRoom", "enterRoom", "onRoomEnter", "onRoomStart", "onRoomChanged"});
    }

    private void hookActivityLifecycle() {
        try {
            XposedHelpers.findAndHookMethod(Instrumentation.class, "callActivityOnResume", Activity.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            Activity a = (Activity) param.args[0];
                            if (a != null && LIVE_ACTIVITY.equals(a.getClass().getName())) {
                                emit("LIVE_ACTIVITY_RESUMED", a.getClass().getName(), "callActivityOnResume");
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(Instrumentation.class, "callActivityOnPause", Activity.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            Activity a = (Activity) param.args[0];
                            if (a != null && LIVE_ACTIVITY.equals(a.getClass().getName())) {
                                emit("LIVE_ACTIVITY_PAUSED", a.getClass().getName(), "callActivityOnPause");
                            }
                        }
                    });
            XposedBridge.log(TAG + "Activity lifecycle hooks installed");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Activity hook failed: " + t);
        }
    }

    private void hookLiveFragment(ClassLoader loader, String className, String[] methodNames) {
        try {
            Class<?> clazz = XposedHelpers.findClass(className, loader);
            for (String methodName : methodNames) {
                String key = className + "#" + methodName;
                if (!INSTALLED.add(key)) continue;
                try {
                    Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(clazz, methodName, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            String event = mapEvent(methodName);
                            emit(event, className, methodName);
                        }
                    });
                    if (hooks == null || hooks.isEmpty()) {
                        XposedBridge.log(TAG + "no declared method: " + key);
                    } else {
                        XposedBridge.log(TAG + "hooked " + key + " x" + hooks.size());
                    }
                } catch (Throwable methodError) {
                    XposedBridge.log(TAG + "method hook failed " + key + ": " + methodError);
                }
            }
        } catch (Throwable classError) {
            XposedBridge.log(TAG + "class not found: " + className + " / " + classError);
        }
    }

    private String mapEvent(String method) {
        if ("onConceal".equals(method) || "endRoom".equals(method) || "onPause".equals(method)) return "LIVE_FRAGMENT_HIDDEN";
        if ("onReveal".equals(method) || "startRoom".equals(method) || "enterRoom".equals(method)
                || "onRoomEnter".equals(method) || "onRoomStart".equals(method)
                || "onRoomChanged".equals(method) || "onResume".equals(method)) return "LIVE_FRAGMENT_VISIBLE";
        return "LIVE_FRAGMENT_EVENT";
    }

    private void emit(String type, String owner, String method) {
        try {
            // Resolve the host application's Context through Android's framework API.
            // This avoids a compile-time dependency on AndroidAppHelper, which is absent
            // from the Xposed API artifact currently used by this project.
            Class<?> activityThread = XposedHelpers.findClass("android.app.ActivityThread", null);
            Context context = (Context) XposedHelpers.callStaticMethod(activityThread, "currentApplication");
            if (context == null) return;
            Intent intent = new Intent(ACTION);
            intent.setPackage("com.tklivetrans");
            intent.putExtra("type", type);
            intent.putExtra("owner", owner);
            intent.putExtra("method", method);
            intent.putExtra("time", System.currentTimeMillis());
            context.sendBroadcast(intent);
            XposedBridge.log(TAG + type + " " + owner + "#" + method);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "event delivery failed: " + t);
        }
    }
}
