package dev.hookmap.module;

import android.util.Log;

import java.lang.reflect.Method;

final class SdkFusionHooks {
    private static final String TAG = "HookMapFusion";

    SdkFusionHooks(MapModule module, ClassLoader loader, Class<?> service) throws ReflectiveOperationException {
        Class<?> modes = loader.loadClass("com.amap.location.api.define.LocationMode");
        int gpsOnly = modes.getField("LOCATION_MODE_GPS_ONLY").getInt(null);
        int noRequest = modes.getField("LOCATION_MODE_REQUEST_NONE").getInt(null);
        Method start = service.getDeclaredMethod("startFusedLocationUpdates", int.class, long.class,
                float.class, boolean.class, boolean.class,
                loader.loadClass("com.amap.location.sdkh.base.common.listener.AmapLocationListener"));
        module.hook(start).intercept(chain -> {
            int requested = (int) chain.getArg(0);
            if (requested == noRequest || requested == gpsOnly) {
                return chain.proceed();
            }
            Log.i(TAG, "请求 SDK 使用 GPS_ONLY，原模式=" + requested);
            return chain.proceed(new Object[]{gpsOnly, chain.getArg(1), chain.getArg(2),
                    chain.getArg(3), chain.getArg(4), chain.getArg(5)});
        });
    }
}
