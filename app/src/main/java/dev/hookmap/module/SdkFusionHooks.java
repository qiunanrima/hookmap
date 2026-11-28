package dev.hookmap.module;

import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.error.HookFailedError;

final class SdkFusionHooks {
    private static final String TAG = "HookMapFusion";
    private static final String SDK = "com.amap.location.sdkh.";
    private final Method contextGetter;
    private final Method looperGetter;
    private final Method convert;
    private final Method dispatch;
    private Object callback;
    private Subscription active;
    private boolean nativeActive;

    SdkFusionHooks(MapModule module, ClassLoader loader, Class<?> service) throws ReflectiveOperationException {
        Class<?> environment = loader.loadClass(SDK + "base.LocationContext");
        Class<?> request = loader.loadClass(SDK + "jni.NativeLocationRequst");
        Class<?> receiver = loader.loadClass(service.getName() + "$NativeLocationCallback");
        Class<?> point = loader.loadClass(SDK + "base.type.location.AmapLocation");
        contextGetter = environment.getMethod("getContext");
        looperGetter = environment.getMethod("getWorkLooper");
        convert = loader.loadClass(SDK + "base.type.TypeConverter").getMethod("transLocation",
                Location.class, String.class, int.class, int.class, boolean.class, boolean.class, long.class);
        dispatch = receiver.getDeclaredMethod("onBaseLocationChanged", point);
        dispatch.setAccessible(true);
        List<HookHandle> hooks = new ArrayList<>();
        try {
            hooks.add(module.hook(receiver.getDeclaredConstructor(service)).intercept(chain -> {
                Object result = chain.proceed();
                synchronized (this) {
                    callback = chain.getThisObject();
                }
                return result;
            }));
            hooks.add(module.hook(service.getDeclaredMethod("stop")).intercept(chain -> {
                stop();
                return chain.proceed();
            }));
            hooks.add(module.hook(request.getDeclaredMethod("stopFusedLocationUpdates")).intercept(chain -> {
                if (stop()) {
                    return null;
                }
                return chain.proceed();
            }));
            hooks.add(module.hook(request.getDeclaredMethod("startFusedLocationUpdates",
                    int.class, long.class, float.class, boolean.class, boolean.class)).intercept(chain -> {
                if (start((long) chain.getArg(1), (float) chain.getArg(2))) {
                    return null;
                }
                return chain.proceed();
            }));
        } catch (ReflectiveOperationException | RuntimeException | HookFailedError | LinkageError error) {
            for (HookHandle hook : hooks) {
                hook.unhook();
            }
            throw error;
        }
        Log.i(TAG, "融合定位请求入口已注册");
    }

    private synchronized boolean start(long interval, float distance) throws ReflectiveOperationException {
        if (nativeActive) {
            return false;
        }
        stop();
        Context context = (Context) contextGetter.invoke(null);
        if (context == null || callback == null) {
            Log.w(TAG, "SDK 定位上下文尚未就绪");
            nativeActive = true;
            return false;
        }
        Looper looper = (Looper) looperGetter.invoke(null);
        Subscription sub = new Subscription(context, callback);
        AndroidLocationUpdates.Status status = sub.updates.start(AndroidLocationUpdates.Mode.AUTO,
                Math.max(0L, interval), Math.max(0f, distance), sub,
                looper == null ? Looper.getMainLooper() : looper);
        if (status != AndroidLocationUpdates.Status.SUBSCRIBED) {
            Log.w(TAG, "系统订阅失败 " + status);
            nativeActive = true;
            return false;
        }
        active = sub;
        Log.i(TAG, "已使用系统订阅接管融合请求");
        return true;
    }

    private synchronized boolean stop() {
        nativeActive = false;
        if (active == null) {
            return false;
        }
        Subscription old = active;
        active = null;
        old.updates.stop(old);
        return true;
    }

    private final class Subscription implements LocationListener {
        final AndroidLocationUpdates updates;
        final Object receiver;
        final AndroidLocationUpdates.FixSelection selection = new AndroidLocationUpdates.FixSelection();
        String lastProvider;

        Subscription(Context context, Object receiver) {
            updates = new AndroidLocationUpdates(context);
            this.receiver = receiver;
        }

        @Override public void onLocationChanged(Location location) {
            synchronized (SdkFusionHooks.this) {
                if (active != this || !selection.shouldDeliver(location, false)) {
                    return;
                }
                try {
                    boolean gps = LocationManager.GPS_PROVIDER.equals(location.getProvider());
                    // SDKH's system provider adapters use these GPS and network input descriptors.
                    Object point = convert.invoke(null, new Location(location), location.getProvider(),
                            gps ? 0 : 1, gps ? -999 : -7, false, false, 0L);
                    if (point == null) {
                        Log.w(TAG, "SDK 未接受系统位置");
                        return;
                    }
                    dispatch.invoke(receiver, point);
                    selection.delivered(location, false);
                    if (!java.util.Objects.equals(lastProvider, location.getProvider())) {
                        Log.i(TAG, "已向 SDK 基础位置回调提交系统位置 provider=" + location.getProvider());
                        lastProvider = location.getProvider();
                    }
                } catch (ReflectiveOperationException | RuntimeException error) {
                    Log.w(TAG, "系统位置交付失败", error);
                }
            }
        }

        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    }
}
