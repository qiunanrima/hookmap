package dev.hookmap.module;

import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;

final class SystemLocationSource implements InvocationHandler {
    static final String TAG = "HookMapLocation";

    private final AndroidLocationUpdates updates;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Method deliver;
    private final Object converter;
    private final Constructor<?> pointConstructor;
    private final Method setPoint;
    private final Method convert;
    private final Field latitude;
    private final Field longitude;
    private LocationListener subscription;

    SystemLocationSource(Context context, ClassLoader loader) throws ReflectiveOperationException {
        updates = new AndroidLocationUpdates(context);
        Class<?> callback = loader.loadClass("com.amap.api.maps.LocationSource$OnLocationChangedListener");
        deliver = callback.getMethod("onLocationChanged", Location.class);

        Class<?> converterClass = loader.loadClass("com.amap.api.maps.CoordinateConverter");
        Class<?> coordType = loader.loadClass("com.amap.api.maps.CoordinateConverter$CoordType");
        Class<?> point = loader.loadClass("com.amap.api.maps.model.LatLng");
        converter = converterClass.getConstructor(Context.class).newInstance(context);
        converterClass.getMethod("from", coordType).invoke(converter, coordType.getField("GPS").get(null));
        pointConstructor = point.getConstructor(double.class, double.class);
        setPoint = converterClass.getMethod("coord", point);
        convert = converterClass.getMethod("convert");
        latitude = point.getField("latitude");
        longitude = point.getField("longitude");
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
            case "activate":
                onMain(() -> activate(args[0]));
                return null;
            case "deactivate":
                deactivate();
                return null;
            case "equals":
                return proxy == args[0];
            case "hashCode":
                return System.identityHashCode(proxy);
            case "toString":
                return "HookMap SystemLocationSource";
            default:
                throw new UnsupportedOperationException(method.getName());
        }
    }

    private void activate(Object callback) {
        stopUpdates();
        if (callback == null) {
            return;
        }

        LocationListener listener = new LocationListener() {
            private final AndroidLocationUpdates.FixSelection selection = new AndroidLocationUpdates.FixSelection();
            private String lastProvider;
            private long lastLogMs;
            private int delivered;

            @Override
            public void onLocationChanged(Location location) {
                if (subscription != this || !selection.shouldDeliver(location, false)) {
                    return;
                }
                try {
                    Object point = pointConstructor.newInstance(location.getLatitude(), location.getLongitude());
                    setPoint.invoke(converter, point);
                    Object converted = convert.invoke(converter);
                    if (converted != null) {
                        Location mapLocation = new Location(location);
                        mapLocation.setLatitude(latitude.getDouble(converted));
                        mapLocation.setLongitude(longitude.getDouble(converted));
                        deliver.invoke(callback, mapLocation);
                        selection.delivered(location, false);
                        delivered++;
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (!java.util.Objects.equals(lastProvider, location.getProvider()) || now - lastLogMs >= 10_000) {
                            lastProvider = location.getProvider();
                            lastLogMs = now;
                            Log.i(TAG, "地图蓝点回调 provider=" + lastProvider + " delivered=" + delivered
                                    + " ageMs=" + (now - location.getElapsedRealtimeNanos() / 1_000_000L));
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                    // The SDK exception message may contain the input coordinates.
                    Log.w(TAG, "坐标转换或高德定位回调失败");
                }
            }

            @Override public void onProviderEnabled(String provider) { }
            @Override public void onProviderDisabled(String provider) { }
            @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        };

        subscription = listener;
        AndroidLocationUpdates.Status status = updates.start(
                AndroidLocationUpdates.Mode.AUTO, 2_000L, 0f, listener, main.getLooper());
        if (status != AndroidLocationUpdates.Status.SUBSCRIBED) {
            subscription = null;
            Log.w(TAG, "无法启动系统定位源 (" + status + ")");
        }
    }

    void deactivate() {
        onMain(this::stopUpdates);
    }

    private void stopUpdates() {
        LocationListener previous = subscription;
        subscription = null;
        updates.stop(previous);
    }

    private void onMain(Runnable action) {
        if (Looper.myLooper() == main.getLooper()) {
            action.run();
        } else {
            main.post(action);
        }
    }
}
