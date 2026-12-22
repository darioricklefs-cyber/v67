package de.ricklefs.railtime;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import org.json.JSONArray;
import org.json.JSONObject;

@CapacitorPlugin(
    name = "RailTimeBackgroundGps",
    permissions = {
        @Permission(
            alias = "location",
            strings = {
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            }
        ),
        @Permission(
            alias = "notifications",
            strings = {
                Manifest.permission.POST_NOTIFICATIONS
            }
        )
    }
)
public class RailTimeBackgroundGpsPlugin extends Plugin {
    private boolean appInForeground = true;

    @Override
    public void load() {
        super.load();
        RailTimeLocationService.setLiveCallback(pt -> {
            if (appInForeground && hasListeners("locationUpdate")) {
                try {
                    JSObject js = JSObject.fromJSONObject(pt);
                    notifyListeners("locationUpdate", js, false);
                    return;
                } catch (Exception ignored) {}
            }
            // Falls WebView im Standby / Hintergrund ist: Punkt sicher im Service-Puffer ablegen
            storePointFallback(pt);
        });
    }

    private void storePointFallback(JSONObject pt) {
        try {
            Context ctx = getContext();
            if (ctx == null) return;
            android.content.SharedPreferences prefs = ctx.getSharedPreferences("red_railtime_bg_gps_prefs", Context.MODE_PRIVATE);
            String raw = prefs.getString("buffered_points_json", "[]");
            JSONArray arr = new JSONArray(raw);
            arr.put(pt);
            if (arr.length() > 2000) {
                JSONArray trimmed = new JSONArray();
                for (int i = arr.length() - 2000; i < arr.length(); i++) {
                    trimmed.put(arr.get(i));
                }
                arr = trimmed;
            }
            prefs.edit().putString("buffered_points_json", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        appInForeground = true;
    }

    @Override
    protected void handleOnPause() {
        appInForeground = false;
        super.handleOnPause();
    }

    @Override
    protected void handleOnDestroy() {
        RailTimeLocationService.setLiveCallback(null);
        super.handleOnDestroy();
    }

    @PluginMethod
    public void startTracking(PluginCall call) {
        if (getPermissionState("location") != PermissionState.GRANTED) {
            requestPermissionForAlias("location", call, "onLocationPermissionResult");
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && getPermissionState("notifications") != PermissionState.GRANTED) {
            requestPermissionForAlias("notifications", call, "onNotificationPermissionResult");
            return;
        }
        launchService(call);
    }

    @PermissionCallback
    private void onLocationPermissionResult(PluginCall call) {
        if (getPermissionState("location") != PermissionState.GRANTED) {
            call.reject("Standort-Berechtigung wurde nicht erteilt.");
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && getPermissionState("notifications") != PermissionState.GRANTED) {
            requestPermissionForAlias("notifications", call, "onNotificationPermissionResult");
            return;
        }
        launchService(call);
    }

    @PermissionCallback
    private void onNotificationPermissionResult(PluginCall call) {
        // Auch wenn Benachrichtigungen abgelehnt wurden, Service trotzdem starten
        launchService(call);
    }

    private void launchService(PluginCall call) {
        try {
            Context ctx = getContext();
            long intervalMs = 120000L;
            Integer reqMs = call.getInt("intervalMs");
            if (reqMs != null && reqMs >= 5000) {
                intervalMs = Math.min(600000L, reqMs.longValue());
            }
            Intent intent = new Intent(ctx, RailTimeLocationService.class);
            intent.setAction(RailTimeLocationService.ACTION_START);
            intent.putExtra(RailTimeLocationService.EXTRA_INTERVAL_MS, intervalMs);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
            JSObject res = buildStatusObject(ctx);
            res.put("started", true);
            call.resolve(res);
        } catch (Exception e) {
            call.reject("Hintergrund-GPS konnte nicht gestartet werden: " + e.getMessage());
        }
    }

    @PluginMethod
    public void stopTracking(PluginCall call) {
        try {
            Context ctx = getContext();
            Intent intent = new Intent(ctx, RailTimeLocationService.class);
            intent.setAction(RailTimeLocationService.ACTION_STOP);
            ctx.startService(intent);
            ctx.stopService(new Intent(ctx, RailTimeLocationService.class));
            JSObject res = new JSObject();
            res.put("stopped", true);
            call.resolve(res);
        } catch (Exception e) {
            call.reject("Stoppen fehlgeschlagen: " + e.getMessage());
        }
    }

    @PluginMethod
    public void drainBufferedLocations(PluginCall call) {
        try {
            JSONArray rawArr = RailTimeLocationService.drainBufferedPoints(getContext());
            JSArray jsArr = new JSArray();
            for (int i = 0; i < rawArr.length(); i++) {
                JSONObject o = rawArr.optJSONObject(i);
                if (o != null) jsArr.put(JSObject.fromJSONObject(o));
            }
            JSObject res = new JSObject();
            res.put("points", jsArr);
            res.put("count", jsArr.length());
            call.resolve(res);
        } catch (Exception e) {
            JSObject res = new JSObject();
            res.put("points", new JSArray());
            res.put("count", 0);
            call.resolve(res);
        }
    }

    @PluginMethod
    public void getStatus(PluginCall call) {
        call.resolve(buildStatusObject(getContext()));
    }

    @PluginMethod
    public void requestIgnoreBatteryOptimization(PluginCall call) {
        try {
            Context ctx = getContext();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(ctx.getPackageName())) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + ctx.getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                }
            }
            call.resolve(buildStatusObject(ctx));
        } catch (Exception e) {
            openAppSettings(call);
        }
    }

    @PluginMethod
    public void openAppSettings(PluginCall call) {
        try {
            Context ctx = getContext();
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + ctx.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Einstellungen konnten nicht geöffnet werden.");
        }
    }

    private JSObject buildStatusObject(Context ctx) {
        JSObject res = new JSObject();
        boolean fine = ctx != null && ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean bg = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ctx != null) {
            bg = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        boolean batIgnored = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && ctx != null) {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            batIgnored = (pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName()));
        }
        res.put("running", RailTimeLocationService.isRunning());
        res.put("hasFineLocation", fine);
        res.put("hasBackgroundLocation", bg);
        res.put("batteryOptIgnored", batIgnored);
        res.put("bufferedCount", RailTimeLocationService.getBufferedCount(ctx));
        return res;
    }
}
