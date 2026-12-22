package de.ricklefs.railtime;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class RailTimeLocationService extends Service implements LocationListener {
    public static final String ACTION_START = "de.ricklefs.railtime.action.START_GPS";
    public static final String ACTION_STOP = "de.ricklefs.railtime.action.STOP_GPS";
    public static final String EXTRA_INTERVAL_MS = "intervalMs";
    private static final long DEFAULT_INTERVAL_MS = 120000L;
    private static final String CHANNEL_ID = "red_railtime_bg_gps_v1";
    private static final int NOTIFICATION_ID = 44801;
    private static final String PREFS_NAME = "red_railtime_bg_gps_prefs";
    private static final String PREFS_QUEUE_KEY = "buffered_points_json";
    private static final int MAX_BUFFERED_POINTS = 2000;

    public interface LiveLocationCallback {
        void onLocationPoint(JSONObject point);
    }

    private static volatile boolean sRunning = false;
    private static volatile LiveLocationCallback sLiveCallback = null;
    private static final Object QUEUE_LOCK = new Object();
    private static final List<JSONObject> sBufferQueue = new ArrayList<>();

    private LocationManager locationManager;
    private PowerManager.WakeLock wakeLock;
    private long lastGpsFixMs = 0L;
    private long lastNotifUpdateMs = 0L;
    private long intervalMs = DEFAULT_INTERVAL_MS;
    private int fixCount = 0;

    public static boolean isRunning() {
        return sRunning;
    }

    public static void setLiveCallback(@Nullable LiveLocationCallback cb) {
        sLiveCallback = cb;
    }

    public static int getBufferedCount(Context ctx) {
        synchronized (QUEUE_LOCK) {
            if (!sBufferQueue.isEmpty()) return sBufferQueue.size();
            if (ctx == null) return 0;
            try {
                String raw = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREFS_QUEUE_KEY, "[]");
                return new JSONArray(raw).length();
            } catch (Exception e) {
                return 0;
            }
        }
    }

    public static JSONArray drainBufferedPoints(Context ctx) {
        JSONArray out = new JSONArray();
        synchronized (QUEUE_LOCK) {
            if (sBufferQueue.isEmpty() && ctx != null) {
                try {
                    String raw = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREFS_QUEUE_KEY, "[]");
                    JSONArray saved = new JSONArray(raw);
                    for (int i = 0; i < saved.length(); i++) {
                        JSONObject o = saved.optJSONObject(i);
                        if (o != null) out.put(o);
                    }
                } catch (Exception ignored) {}
            } else {
                for (JSONObject o : sBufferQueue) {
                    out.put(o);
                }
                sBufferQueue.clear();
            }
            if (ctx != null) {
                try {
                    ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(PREFS_QUEUE_KEY, "[]").apply();
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    private void enqueuePoint(JSONObject pt) {
        synchronized (QUEUE_LOCK) {
            sBufferQueue.add(pt);
            if (sBufferQueue.size() > MAX_BUFFERED_POINTS) {
                sBufferQueue.subList(0, sBufferQueue.size() - MAX_BUFFERED_POINTS).clear();
            }
            // Alle 5 Punkte oder beim ersten Punkt persistent sichern
            if (sBufferQueue.size() == 1 || (sBufferQueue.size() % 5 == 0)) {
                persistQueueLocked();
            }
        }
    }

    private void persistQueueLocked() {
        try {
            JSONArray arr = new JSONArray();
            for (JSONObject o : sBufferQueue) arr.put(o);
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            prefs.edit().putString(PREFS_QUEUE_KEY, arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        createNotificationChannel();
        // Vorhandenen Puffer beim Neustart laden
        synchronized (QUEUE_LOCK) {
            if (sBufferQueue.isEmpty()) {
                try {
                    String raw = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREFS_QUEUE_KEY, "[]");
                    JSONArray saved = new JSONArray(raw);
                    for (int i = 0; i < saved.length(); i++) {
                        JSONObject o = saved.optJSONObject(i);
                        if (o != null) sBufferQueue.add(o);
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopTrackingInternal();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && intent.hasExtra(EXTRA_INTERVAL_MS)) {
            long req = intent.getLongExtra(EXTRA_INTERVAL_MS, DEFAULT_INTERVAL_MS);
            intervalMs = Math.max(5000L, Math.min(600000L, req));
        }
        startForegroundSafe("Standby-GPS (" + formatIntervalShort(intervalMs) + ") aktiv");
        startTrackingInternal();
        return START_STICKY;
    }

    private String formatIntervalShort(long ms) {
        long sec = Math.max(5L, ms / 1000L);
        if (sec >= 60L && sec % 60L == 0L) return "alle " + (sec / 60L) + " Min.";
        return "alle " + sec + " Sek.";
    }

    private void startForegroundSafe(String text) {
        Notification notif = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIFICATION_ID, notif);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "RED RailTime GPS-Streckenkunde",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Dauerhafte Standorterfassung für Ril-100-Streckenkunde im Hintergrund und Standby.");
            channel.setShowBadge(false);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String contentText) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RED RailTime · GPS aktiv")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pi)
            .build();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "REDRailTime::BgGpsWakeLock");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                // Max. 16 Stunden Sicherheits-Timeout pro Schicht
                wakeLock.acquire(16L * 60L * 60L * 1000L);
            }
        } catch (Exception ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {}
    }

    private void startTrackingInternal() {
        if (locationManager == null) return;
        boolean hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!hasFine && !hasCoarse) {
            sRunning = false;
            return;
        }
        acquireWakeLock();
        try {
            locationManager.removeUpdates(this);
        } catch (Exception ignored) {}

        float minDist = intervalMs >= 60000L ? 0f : 12f;
        long netInterval = Math.max(intervalMs, 15000L);
        try {
            if (hasFine && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, intervalMs, minDist, this);
            }
        } catch (Exception ignored) {}

        try {
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, netInterval, minDist, this);
            }
        } catch (Exception ignored) {}

        // Sofort letzten bekannten Standort übernehmen, falls frisch
        try {
            Location last = null;
            if (hasFine) last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) last = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (last != null && (System.currentTimeMillis() - last.getTime()) < 60000L) {
                onLocationChanged(last);
            }
        } catch (Exception ignored) {}

        sRunning = true;
    }

    private void stopTrackingInternal() {
        sRunning = false;
        try {
            if (locationManager != null) {
                locationManager.removeUpdates(this);
            }
        } catch (Exception ignored) {}
        synchronized (QUEUE_LOCK) {
            persistQueueLocked();
        }
        releaseWakeLock();
        try {
            stopForeground(true);
        } catch (Exception ignored) {}
    }

    @Override
    public void onLocationChanged(@NonNull Location loc) {
        long now = System.currentTimeMillis();
        String provider = loc.getProvider() != null ? loc.getProvider() : "gps";
        // Wenn innerhalb der letzten 12 Sek. ein echter GPS-Fix kam, ungenaueren Network-Fix ignorieren
        if (LocationManager.NETWORK_PROVIDER.equals(provider) && (now - lastGpsFixMs) < 12000L) {
            return;
        }
        if (LocationManager.GPS_PROVIDER.equals(provider)) {
            lastGpsFixMs = now;
        }

        try {
            JSONObject pt = new JSONObject();
            pt.put("latitude", loc.getLatitude());
            pt.put("longitude", loc.getLongitude());
            pt.put("accuracy", loc.hasAccuracy() ? loc.getAccuracy() : 20.0);
            pt.put("speed", loc.hasSpeed() ? loc.getSpeed() : JSONObject.NULL);
            pt.put("time", loc.getTime() > 0 ? loc.getTime() : now);
            pt.put("provider", provider);

            fixCount++;
            LiveLocationCallback cb = sLiveCallback;
            if (cb != null) {
                cb.onLocationPoint(pt);
            } else {
                enqueuePoint(pt);
            }

            // Benachrichtigung max. alle 15 Sek. aktualisieren
            if (now - lastNotifUpdateMs >= 15000L) {
                lastNotifUpdateMs = now;
                String hhmm = new SimpleDateFormat("HH:mm", Locale.GERMANY).format(new Date(now));
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.notify(NOTIFICATION_ID, buildNotification("Standby-GPS (" + formatIntervalShort(intervalMs) + ") · " + hhmm + " Uhr · " + fixCount + " Fixes"));
                }
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {}

    @Override
    public void onProviderEnabled(@NonNull String provider) {}

    @Override
    public void onProviderDisabled(@NonNull String provider) {}

    @Override
    public void onDestroy() {
        stopTrackingInternal();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
