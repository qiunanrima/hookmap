package dev.hookmap.module;

import android.content.Context;
import android.location.Location;
import android.location.GnssStatus;
import android.location.LocationManager;
import android.location.LocationListener;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import dev.hookmap.module.LocationClientMethods.Entry;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;
import io.github.libxposed.api.error.HookFailedError;

final class StandaloneLocationHooks {
    private static final String TAG = SystemLocationSource.TAG;
    private static final long SINGLE_FIX_TIMEOUT_MS = 30_000L;

    private final Map<Object, Client> clients = Collections.synchronizedMap(new WeakHashMap<>());
    private final Method callback;
    private final Method interval;
    private final Method once;
    private final Method onceLatest;
    private final Method cacheEnabled;
    private final Method cacheLifetime;
    private final Method setLocationType;
    private final Method setSatellites;
    private final Method qualityReport;
    private final Method setReportSatellites;
    private final Method setReportGpsStatus;
    private final Method setGpsAccuracyStatus;
    private final Method markTestLocation;
    private final int gpsTypeCode;
    private final int networkTypeCode;
    private final int cachedTypeCode;
    private final Method offset;
    private final Constructor<?> converterConstructor;
    private final Constructor<?> pointConstructor;
    private final Object gpsType;
    private final Method from;
    private final Method coord;
    private final Method convert;
    private final Method inAmapArea;
    private final Method latitude;
    private final Method longitude;
    private final Method locationMode;
    private final Constructor<?> resultConstructor;
    private final Method setCoordType;
    private final Method setOffset;
    private final Method setErrorCode;
    private final Method setErrorDetail;
    private final int permissionError;
    private final int locationError;

    StandaloneLocationHooks(MapModule module, LocationClientMethods methods)
            throws ReflectiveOperationException {
        Class<?> listener = methods.get(Entry.LISTEN).getParameterTypes()[0];
        Class<?> option = methods.get(Entry.OPTIONS).getParameterTypes()[0];
        Class<?> result = methods.get(Entry.LAST).getReturnType();
        callback = findCallback(listener, result);
        interval = option.getMethod("getInterval");
        once = option.getMethod("isOnceLocation");
        onceLatest = option.getMethod("isOnceLocationLatest");
        cacheEnabled = option.getMethod("isLocationCacheEnable");
        cacheLifetime = option.getMethod("getLastLocationLifeCycle");
        setLocationType = result.getMethod("setLocationType", int.class);
        setSatellites = optionalIntSetter(result, "setSatellites");
        Method report;
        try {
            report = result.getMethod("getLocationQualityReport");
        } catch (NoSuchMethodException ignored) {
            report = null;
        }
        qualityReport = report;
        setReportSatellites = report == null ? null : optionalIntSetter(report.getReturnType(), "setGPSSatellites");
        setReportGpsStatus = report == null ? null : optionalIntSetter(report.getReturnType(), "setGpsStatus");
        setGpsAccuracyStatus = optionalIntSetter(result, "setGpsAccuracyStatus");
        markTestLocation = result.getMethod("setMock", boolean.class);
        gpsTypeCode = result.getField("LOCATION_TYPE_GPS").getInt(null);
        networkTypeCode = result.getField("LOCATION_TYPE_NETWORK").getInt(null);
        cachedTypeCode = result.getField("LOCATION_TYPE_LAST_LOCATION_CACHE").getInt(null);
        offset = option.getMethod("isOffset");
        ClassLoader loader = methods.owner.getClassLoader();
        Class<?> converter = loader.loadClass("com.amap.api.location.CoordinateConverter");
        Class<?> type = loader.loadClass("com.amap.api.location.CoordinateConverter$CoordType");
        Class<?> point = loader.loadClass("com.amap.api.location.DPoint");
        converterConstructor = converter.getConstructor(Context.class);
        pointConstructor = point.getConstructor(double.class, double.class);
        gpsType = type.getField("GPS").get(null);
        from = converter.getMethod("from", type);
        coord = converter.getMethod("coord", point);
        convert = converter.getMethod("convert");
        inAmapArea = converter.getMethod("isAMapDataAvailable", double.class, double.class);
        latitude = point.getMethod("getLatitude");
        longitude = point.getMethod("getLongitude");
        locationMode = option.getMethod("getLocationMode");
        resultConstructor = result.getConstructor(Location.class);
        setCoordType = result.getMethod("setCoordType", String.class);
        setOffset = result.getMethod("setOffset", boolean.class);
        setErrorCode = result.getMethod("setErrorCode", int.class);
        setErrorDetail = result.getMethod("setLocationDetail", String.class);
        permissionError = result.getField("ERROR_CODE_FAILURE_LOCATION_PERMISSION").getInt(null);
        locationError = result.getField("ERROR_CODE_FAILURE_LOCATION").getInt(null);

        List<HookHandle> hooks = new ArrayList<>();
        try {
            for (Constructor<?> constructor : methods.owner.getConstructors()) {
                Class<?>[] parameters = constructor.getParameterTypes();
                int contextIndex = Arrays.asList(parameters).indexOf(Context.class);
                if (contextIndex < 0) {
                    continue;
                }
                int looperIndex = Arrays.asList(parameters).indexOf(Looper.class);
                add(module, hooks, constructor, chain -> {
                    Object value = chain.proceed();
                    Context context = (Context) chain.getArg(contextIndex);
                    Looper looper = looperIndex < 0 ? null : (Looper) chain.getArg(looperIndex);
                    if (context != null) {
                        clients.put(chain.getThisObject(), new Client(context, looper));
                    }
                    return value;
                });
            }
            if (hooks.isEmpty()) {
                throw new NoSuchMethodException("AMapLocationClient constructor with Context");
            }
            add(module, hooks, methods.get(Entry.LISTEN), chain -> {
                Object value = chain.proceed();
                Client client = clients.get(chain.getThisObject());
                if (client != null && chain.getArg(0) != null) {
                    client.addListener(chain.getArg(0));
                }
                return value;
            });
            add(module, hooks, methods.get(Entry.UNLISTEN), chain -> {
                Client client = clients.get(chain.getThisObject());
                if (client != null) {
                    client.removeListener(chain.getArg(0));
                }
                return chain.proceed();
            });
            add(module, hooks, methods.get(Entry.OPTIONS), chain -> {
                Object value = chain.proceed();
                Client client = clients.get(chain.getThisObject());
                if (client != null && chain.getArg(0) != null) {
                    client.setOptions(readOptions(chain.getArg(0)));
                }
                return value;
            });
            add(module, hooks, methods.get(Entry.START), chain -> {
                Client client = clients.get(chain.getThisObject());
                if (client == null) {
                    Log.w(TAG, "命中独立定位启动入口，但未捕获客户端构造参数，保留 SDK 原调用");
                    return chain.proceed();
                }
                Log.i(TAG, "已接管独立定位启动入口");
                client.start();
                return null;
            });
            add(module, hooks, methods.get(Entry.STOP), chain -> {
                Client client = clients.get(chain.getThisObject());
                if (client == null) {
                    return chain.proceed();
                }
                client.stop();
                return null;
            });
            add(module, hooks, methods.get(Entry.DESTROY), chain -> {
                Client client = clients.get(chain.getThisObject());
                if (client != null) {
                    client.destroy();
                }
                return chain.proceed();
            });
            add(module, hooks, methods.get(Entry.STARTED), chain -> {
                Client client = clients.get(chain.getThisObject());
                return client == null ? chain.proceed() : client.isStarted();
            });
            add(module, hooks, methods.get(Entry.LAST), chain -> {
                Client client = clients.get(chain.getThisObject());
                return client == null ? chain.proceed() : client.lastLocation();
            });
            module.log(Log.INFO, TAG, "已接入 AMapLocationClient 系统定位");
        } catch (ReflectiveOperationException | HookFailedError | RuntimeException | LinkageError error) {
            for (HookHandle hook : hooks) {
                hook.unhook();
            }
            throw error;
        }
    }

    private static void add(MapModule module, List<HookHandle> hooks, Executable method, Hooker hooker) {
        hooks.add(module.hook(method).intercept(hooker));
    }

    private static Method findCallback(Class<?> listener, Class<?> result) throws NoSuchMethodException {
        try {
            return listener.getMethod("onLocationChanged", result);
        } catch (NoSuchMethodException missingName) {
            Method callback = null;
            for (Method method : listener.getMethods()) {
                if (Modifier.isAbstract(method.getModifiers()) && method.getReturnType() == void.class
                        && Arrays.equals(method.getParameterTypes(), new Class<?>[]{result})) {
                    if (callback != null) {
                        throw missingName;
                    }
                    callback = method;
                }
            }
            if (callback == null) {
                throw missingName;
            }
            return callback;
        }
    }

    private Options readOptions(Object option) throws ReflectiveOperationException {
        String mode = ((Enum<?>) locationMode.invoke(option)).name();
        AndroidLocationUpdates.Mode providerMode = AndroidLocationUpdates.Mode.AUTO;
        if ("Device_Sensors".equals(mode)) {
            providerMode = AndroidLocationUpdates.Mode.GPS;
        } else if ("Battery_Saving".equals(mode)) {
            providerMode = AndroidLocationUpdates.Mode.NETWORK;
        }
        boolean latest = (boolean) onceLatest.invoke(option);
        return new Options(providerMode, Math.max(1_000L, (long) interval.invoke(option)),
                (boolean) once.invoke(option) || latest,
                (boolean) offset.invoke(option), !latest && (boolean) cacheEnabled.invoke(option)
                        ? Math.min(10_000L, (long) cacheLifetime.invoke(option)) : 0L);
    }

    private static final class Options {
        final AndroidLocationUpdates.Mode mode;
        final long interval;
        final boolean single;
        final boolean offset;
        final long maxCacheAge;

        Options(AndroidLocationUpdates.Mode mode, long interval, boolean single, boolean offset, long maxCacheAge) {
            this.mode = mode;
            this.interval = interval;
            this.single = single;
            this.offset = offset;
            this.maxCacheAge = maxCacheAge;
        }
    }

    private static Method optionalIntSetter(Class<?> type, String name) {
        try {
            return type.getMethod(name, int.class);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private final class Client {
        private final Context context;
        private final AndroidLocationUpdates updates;
        private final Handler handler;
        // The SDK holds the listeners registered through its public setter.
        private final List<WeakReference<Object>> listeners = new ArrayList<>();
        private Options options = new Options(AndroidLocationUpdates.Mode.AUTO, 2_000L, false, true, 10_000L);
        private Request active;
        private Location last;
        private boolean lastOffset;
        private boolean destroyed;

        Client(Context host, Looper looper) {
            Context app = host.getApplicationContext();
            context = app == null ? host : app;
            updates = new AndroidLocationUpdates(context);
            handler = new Handler(looper == null ? Looper.getMainLooper() : looper);
        }

        synchronized void addListener(Object listener) {
            if (!destroyed) {
                removeListener(listener);
                listeners.add(new WeakReference<>(listener));
            }
        }

        synchronized void removeListener(Object listener) {
            listeners.removeIf(ref -> ref.get() == null || ref.get() == listener);
        }

        synchronized void setOptions(Options next) {
            options = next;
            if (active != null) {
                stop();
                start();
            }
        }

        synchronized void start() {
            if (destroyed || active != null) {
                return;
            }
            Request request = new Request(options);
            active = request;
            if (!handler.post(request::subscribe)) {
                stop();
            }
        }

        synchronized void stop() {
            Request request = active;
            active = null;
            if (request != null) {
                handler.removeCallbacks(request.timeout);
                updates.stop(request);
                request.stopSatelliteStatus();
            }
        }

        synchronized void destroy() {
            destroyed = true;
            stop();
            last = null;
            listeners.clear();
        }

        synchronized boolean isStarted() {
            return active != null;
        }

        synchronized Object lastLocation() throws ReflectiveOperationException {
            return last == null ? null : createResult(last, lastOffset, true);
        }

        private Object createResult(Location raw, boolean applyOffset, boolean cached) throws ReflectiveOperationException {
            Location copy = new Location(raw);
            boolean shifted = applyOffset
                    && (boolean) inAmapArea.invoke(null, raw.getLatitude(), raw.getLongitude());
            if (shifted) {
                Object converter = converterConstructor.newInstance(context);
                from.invoke(converter, gpsType);
                coord.invoke(converter, pointConstructor.newInstance(raw.getLatitude(), raw.getLongitude()));
                Object converted = convert.invoke(converter);
                copy.setLatitude((double) latitude.invoke(converted));
                copy.setLongitude((double) longitude.invoke(converted));
            }
            Object result = resultConstructor.newInstance(copy);
            Object report = qualityReport == null ? null : qualityReport.invoke(result);
            if (report != null && setReportGpsStatus != null) {
                setReportGpsStatus.invoke(report, updates.gpsProviderStatus());
            }
            if (raw.isFromMockProvider()) {
                markTestLocation.invoke(result, true);
            }
            if (cached) {
                setLocationType.invoke(result, cachedTypeCode);
            } else if ("gps".equals(raw.getProvider())) {
                setLocationType.invoke(result, gpsTypeCode);
                Bundle extras = raw.getExtras();
                int extraCount = extras == null ? -1 : extras.getInt("satellites", -1);
                int count = extraCount;
                boolean reportUpdated = false;
                if (count < 0 && active != null && !raw.isFromMockProvider()) {
                    count = active.satelliteCountFor(raw);
                }
                if (count >= 0) {
                    if (setSatellites != null) {
                        setSatellites.invoke(result, count);
                    }
                    if (report != null && setReportSatellites != null) {
                        setReportSatellites.invoke(report, count);
                        reportUpdated = true;
                    }
                    if (setGpsAccuracyStatus != null) {
                        int status = count == 0 ? -1 : (count >= 4 ? 1 : 0);
                        setGpsAccuracyStatus.invoke(result, status);
                    }
                }
                if (active != null && active.gpsReceived == 1) {
                    long ageMs = (SystemClock.elapsedRealtimeNanos() - raw.getElapsedRealtimeNanos()) / 1_000_000L;
                    Log.i(TAG, "GNSS request=" + active.traceId + " first GPS converted ageMs=" + ageMs
                            + " accuracyM=" + (raw.hasAccuracy() ? raw.getAccuracy() : "unknown")
                            + " mock=" + raw.isFromMockProvider() + " extraSatellites=" + extraCount
                            + " selectedSatellites=" + count + " qualityReportUpdated=" + reportUpdated);
                }
            } else if ("network".equals(raw.getProvider())) {
                setLocationType.invoke(result, networkTypeCode);
            }
            setCoordType.invoke(result, shifted ? "GCJ02" : "WGS84");
            setOffset.invoke(result, shifted);
            return result;
        }

        private final class Request extends GnssStatus.Callback implements LocationListener {
            private static final long STATUS_MAX_AGE_NS = 3_000_000_000L;
            private LocationManager statusManager;
            private int usedSatellites = -1;
            private long statusTime;
            private final String traceId = Integer.toHexString(System.identityHashCode(this));
            private long lastStatusLog;
            private int gpsReceived;
            private int gpsFiltered;
            private int gpsDelivered;
            final Runnable timeout = () -> fail(locationError, "等待系统定位超时");
            private final Options config;
            private final AndroidLocationUpdates.FixSelection selection = new AndroidLocationUpdates.FixSelection();
            private String lastDeliveredProvider;
            private boolean lastDeliveryCached;

            Request(Options config) {
                this.config = config;
            }

            void subscribe() {
                AndroidLocationUpdates.Status status;
                synchronized (Client.this) {
                    if (active != this) {
                        return;
                    }
                    status = updates.start(config.mode, config.interval, 0f, this, handler.getLooper());
                    if (status == AndroidLocationUpdates.Status.SUBSCRIBED
                            && config.mode != AndroidLocationUpdates.Mode.NETWORK) {
                        LocationManager manager = context.getSystemService(LocationManager.class);
                        try {
                            if (manager != null && manager.registerGnssStatusCallback(this, handler)) {
                                statusManager = manager;
                            }
                        } catch (SecurityException ignored) {
                            // A coarse-only client can still receive network positions.
                        }
                    }
                    if (status == AndroidLocationUpdates.Status.SUBSCRIBED && config.single) {
                        handler.postDelayed(timeout, SINGLE_FIX_TIMEOUT_MS);
                    }
                    Log.i(TAG, "GNSS request=" + traceId + " mode=" + config.mode + " single=" + config.single
                            + " subscription=" + status + " statusCallback=" + (statusManager != null));
                }
                if (status != AndroidLocationUpdates.Status.SUBSCRIBED) {
                    boolean denied = status == AndroidLocationUpdates.Status.NO_PERMISSION;
                    fail(denied ? permissionError : locationError,
                            denied ? "宿主未获得系统定位权限" : "没有可用的系统定位提供者");
                } else {
                    Location recent = updates.recent(config.mode, config.maxCacheAge);
                    if (recent != null) {
                        deliverLocation(recent, true);
                    }
                }
            }

            @Override
            public void onSatelliteStatusChanged(GnssStatus status) {
                int used = 0;
                for (int i = 0; i < status.getSatelliteCount(); i++) {
                    if (status.usedInFix(i)) {
                        used++;
                    }
                }
                boolean fixAvailabilityChanged = (used > 0) != (usedSatellites > 0);
                usedSatellites = used;
                statusTime = SystemClock.elapsedRealtimeNanos();
                if (lastStatusLog == 0 || fixAvailabilityChanged || statusTime - lastStatusLog >= 15_000_000_000L) {
                    lastStatusLog = statusTime;
                    Log.i(TAG, "GNSS request=" + traceId + " visible=" + status.getSatelliteCount() + " used=" + used
                            + " gpsReceived=" + gpsReceived + " filtered=" + gpsFiltered + " delivered=" + gpsDelivered);
                }
            }

            @Override
            public void onStopped() {
                usedSatellites = -1;
            }

            int satelliteCountFor(Location fix) {
                long now = SystemClock.elapsedRealtimeNanos();
                long fixAge = now - fix.getElapsedRealtimeNanos();
                return now - statusTime <= STATUS_MAX_AGE_NS && fixAge >= 0 && fixAge <= STATUS_MAX_AGE_NS
                        ? usedSatellites : -1;
            }

            void stopSatelliteStatus() {
                if (statusManager != null) {
                    try {
                        statusManager.unregisterGnssStatusCallback(this);
                    } catch (SecurityException ignored) {
                        // The host may have revoked fine location while tracking.
                    }
                    statusManager = null;
                }
            }

            @Override
            public void onLocationChanged(Location location) {
                deliverLocation(location, false);
            }

            private void deliverLocation(Location location, boolean cached) {
                boolean gps = !cached && LocationManager.GPS_PROVIDER.equals(location.getProvider());
                try {
                    Object result;
                    synchronized (Client.this) {
                        if (active != this) {
                            return;
                        }
                        if (gps) {
                            gpsReceived++;
                        }
                        if (!selection.shouldDeliver(location, cached)) {
                            if (gps && ++gpsFiltered == 1) {
                                Log.i(TAG, "GNSS request=" + traceId + " first filtered GPS");
                            }
                            return;
                        }
                        result = createResult(location, config.offset, cached);
                        last = new Location(location);
                        lastOffset = config.offset;
                    }
                    boolean reachedListener = dispatch(result, config.single);
                    if (reachedListener) {
                        selection.delivered(location, cached);
                        if (gps && ++gpsDelivered == 1) {
                            Log.i(TAG, "GNSS request=" + traceId + " first GPS delivered");
                        }
                    } else if (gps) {
                        Log.w(TAG, "GNSS request=" + traceId + " GPS callback did not reach a listener");
                    }
                    if (reachedListener && (cached != lastDeliveryCached
                            || !java.util.Objects.equals(location.getProvider(), lastDeliveredProvider))) {
                        lastDeliveredProvider = location.getProvider();
                        lastDeliveryCached = cached;
                        Log.i(TAG, "宿主独立定位监听器已接收系统位置，provider=" + location.getProvider()
                                + " cached=" + cached);
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                    if (config.single) {
                        fail(locationError, "无法转换系统定位结果");
                    } else {
                        Log.w(TAG, "本次系统位置转换失败，继续等待下一次回调");
                    }
                }
            }

            private void fail(int code, String detail) {
                Log.w(TAG, detail);
                try {
                    Object result = resultConstructor.newInstance(new Location("system"));
                    setErrorCode.invoke(result, code);
                    setErrorDetail.invoke(result, detail);
                    dispatch(result, true);
                } catch (ReflectiveOperationException | RuntimeException error) {
                    synchronized (Client.this) {
                        if (active == this) {
                            stop();
                        }
                    }
                }
            }

            private boolean dispatch(Object result, boolean finish) {
                boolean reachedListener = false;
                List<WeakReference<Object>> snapshot;
                synchronized (Client.this) {
                    snapshot = new ArrayList<>(listeners);
                }
                try {
                    for (WeakReference<Object> reference : snapshot) {
                        Object listener;
                        synchronized (Client.this) {
                            if (active != this) {
                                return reachedListener;
                            }
                            listener = listeners.contains(reference) ? reference.get() : null;
                        }
                        if (listener != null) {
                            try {
                                callback.invoke(listener, result);
                                reachedListener = true;
                            } catch (ReflectiveOperationException error) {
                                Log.w(TAG, "宿主独立定位监听器回调失败");
                            }
                        }
                    }
                } finally {
                    synchronized (Client.this) {
                        if (finish && active == this) {
                            stop();
                        }
                    }
                }
                return reachedListener;
            }

            @Override public void onProviderEnabled(String provider) { }
            @Override public void onProviderDisabled(String provider) { }
            @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        }
    }
}
