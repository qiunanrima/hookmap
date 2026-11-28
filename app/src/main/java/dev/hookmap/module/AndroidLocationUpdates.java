package dev.hookmap.module;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

final class AndroidLocationUpdates {
    enum Mode { AUTO, GPS, NETWORK }
    enum Status { SUBSCRIBED, NO_PERMISSION, NO_PROVIDER }

    static final class FixSelection {
        private static final long GPS_FRESH_NS = 5_000_000_000L;
        private long lastTime = -1;
        private boolean lastGps;
        private float lastAccuracy;

        boolean shouldDeliver(Location fix, boolean cached) {
            long time = fix.getElapsedRealtimeNanos();
            boolean gps = !cached && LocationManager.GPS_PROVIDER.equals(fix.getProvider());
            float accuracy = fix.hasAccuracy() ? fix.getAccuracy() : Float.POSITIVE_INFINITY;
            if (time < lastTime || (time == lastTime && (!gps || lastGps))) {
                return false;
            }
            if (lastGps && !gps && time - lastTime < GPS_FRESH_NS && accuracy >= lastAccuracy) {
                return false;
            }
            return true;
        }

        void delivered(Location fix, boolean cached) {
            lastTime = fix.getElapsedRealtimeNanos();
            lastGps = !cached && LocationManager.GPS_PROVIDER.equals(fix.getProvider());
            lastAccuracy = fix.hasAccuracy() ? fix.getAccuracy() : Float.POSITIVE_INFINITY;
        }
    }

    private final Context context;
    private final LocationManager manager;

    AndroidLocationUpdates(Context context) {
        this.context = context;
        manager = context.getSystemService(LocationManager.class);
    }

    Status start(Mode mode, long interval, float distance, LocationListener listener, Looper looper) {
        boolean fine = granted(Manifest.permission.ACCESS_FINE_LOCATION);
        if (!fine && (mode == Mode.GPS || !granted(Manifest.permission.ACCESS_COARSE_LOCATION))) {
            return Status.NO_PERMISSION;
        }
        if (manager == null) {
            return Status.NO_PROVIDER;
        }
        boolean gps = mode != Mode.NETWORK && fine
                && request(LocationManager.GPS_PROVIDER, interval, distance, listener, looper);
        boolean network = mode != Mode.GPS
                && request(LocationManager.NETWORK_PROVIDER, interval, distance, listener, looper);
        if (gps || network) {
            return Status.SUBSCRIBED;
        }
        if (mode == Mode.AUTO && Build.VERSION.SDK_INT >= 31
                && request(LocationManager.FUSED_PROVIDER, interval, distance, listener, looper)) {
            return Status.SUBSCRIBED;
        }
        return Status.NO_PROVIDER;
    }

    private boolean granted(String permission) {
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    // AMapLocationQualityReport GPS_STATUS_* values reflect availability, independently of a fix.
    int gpsProviderStatus() {
        try {
            if (manager == null || !manager.getAllProviders().contains(LocationManager.GPS_PROVIDER)) {
                return 1; // NOGPSPROVIDER
            }
            int mode = Settings.Secure.getInt(context.getContentResolver(), Settings.Secure.LOCATION_MODE, -1);
            if (mode == Settings.Secure.LOCATION_MODE_BATTERY_SAVING) {
                return 3; // MODE_SAVING
            }
            if (mode == Settings.Secure.LOCATION_MODE_OFF || !manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                return 2; // OFF
            }
            return granted(Manifest.permission.ACCESS_FINE_LOCATION) ? 0 : 4; // OK or NOGPSPERMISSION
        } catch (SecurityException ignored) {
            return 4;
        }
    }

    Location recent(Mode mode, long maxAgeMs) {
        if (maxAgeMs <= 0 || manager == null) {
            return null;
        }
        final long now = SystemClock.elapsedRealtimeNanos();
        Location newest = null;
        for (String provider : manager.getAllProviders()) {
            boolean gps = LocationManager.GPS_PROVIDER.equals(provider);
            boolean network = LocationManager.NETWORK_PROVIDER.equals(provider);
            boolean fused = Build.VERSION.SDK_INT >= 31 && LocationManager.FUSED_PROVIDER.equals(provider);
            if (!(gps && mode != Mode.NETWORK || network && mode != Mode.GPS || fused && mode == Mode.AUTO)) {
                continue;
            }
            try {
                if (!manager.isProviderEnabled(provider)) {
                    continue;
                }
                Location fix = manager.getLastKnownLocation(provider);
                if (fix == null || fix.isFromMockProvider() || !fix.hasAccuracy()) {
                    continue;
                }
                long age = now - fix.getElapsedRealtimeNanos();
                if (age >= 0 && age <= maxAgeMs * 1_000_000L
                        && (newest == null || fix.getElapsedRealtimeNanos() > newest.getElapsedRealtimeNanos())) {
                    newest = fix;
                }
            } catch (SecurityException | IllegalArgumentException ignored) {
                // Another permitted provider can still supply a recent fix.
            }
        }
        return newest;
    }

    private boolean request(String provider, long interval, float distance,
                            LocationListener listener, Looper looper) {
        try {
            if (!manager.getAllProviders().contains(provider) || !manager.isProviderEnabled(provider)) {
                return false;
            }
            manager.requestLocationUpdates(provider, interval, distance, listener, looper);
            Log.i(SystemLocationSource.TAG, "已订阅系统定位提供者 " + provider);
            return true;
        } catch (SecurityException | IllegalArgumentException error) {
            return false;
        }
    }

    void stop(LocationListener listener) {
        if (listener != null) {
            try {
                manager.removeUpdates(listener);
            } catch (SecurityException error) {
                Log.w(SystemLocationSource.TAG, "撤销定位订阅时宿主权限已变化");
            }
        }
    }
}
