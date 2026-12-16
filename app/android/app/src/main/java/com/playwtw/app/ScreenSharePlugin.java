package com.playwtw.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

/** بث شاشة الأندرويد: نفس واجهة الآيفون (start / ping)، والبث يمشي في ScreenShareService. */
@CapacitorPlugin(name = "ScreenShare")
public class ScreenSharePlugin extends Plugin {

    @PluginMethod
    public void ping(PluginCall call) {
        JSObject r = new JSObject();
        r.put("ok", true);
        r.put("platform", "android");
        r.put("sdk", Build.VERSION.SDK_INT);
        call.resolve(r);
    }

    @PluginMethod
    public void start(PluginCall call) {
        String url = call.getString("url");
        String token = call.getString("token");
        if (url == null || token == null) { call.reject("missing url or token"); return; }
        MediaProjectionManager mpm = (MediaProjectionManager) getContext().getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) { call.reject("no media projection"); return; }
        // نحفظ الرابط والرمز لين المستخدم يوافق على نافذة النظام
        call.getData().put("_url", url);
        call.getData().put("_token", token);
        startActivityForResult(call, mpm.createScreenCaptureIntent(), "projectionResult");
    }

    @ActivityCallback
    private void projectionResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            call.reject("denied");
            return;
        }
        Intent svc = new Intent(getContext(), ScreenShareService.class);
        svc.putExtra("resultCode", result.getResultCode());
        svc.putExtra("data", result.getData());
        svc.putExtra("url", call.getString("_url"));
        svc.putExtra("token", call.getString("_token"));
        getContext().startForegroundService(svc);
        JSObject r = new JSObject();
        r.put("ok", true);
        call.resolve(r);
    }
}
