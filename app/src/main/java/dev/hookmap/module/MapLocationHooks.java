package dev.hookmap.module;

import android.content.Context;
import android.util.Log;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.error.HookFailedError;

final class MapLocationHooks {
    private static final String TAG = SystemLocationSource.TAG;
    private final MapModule module;
    private final Map<Object, WeakReference<Object>> mapSources = new WeakHashMap<>();
    private final Map<Object, WeakReference<Object>> ownerSources = new WeakHashMap<>();

    MapLocationHooks(MapModule module) {
        this.module = module;
    }

    void install(Class<?> mapClass, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> sourceClass = loader.loadClass("com.amap.api.maps.LocationSource");
        Method setSource = mapClass.getMethod("setLocationSource", sourceClass);
        HookHandle replaceSource = module.hook(setSource).intercept(chain -> {
            Object map = chain.getThisObject();
            Object source = sourceFor(mapSources, map);
            if (source == null || chain.getArg(0) == source) {
                return chain.proceed();
            }
            return chain.proceed(new Object[]{source});
        });

        Set<Method> hooked = new HashSet<>();
        String[] owners = {"MapView", "TextureMapView", "WearMapView",
                "MapFragment", "SupportMapFragment", "TextureMapFragment", "TextureSupportMapFragment"};
        for (String name : owners) {
            try {
                Class<?> owner = loader.loadClass("com.amap.api.maps." + name);
                installOwner(owner, loader, sourceClass, setSource, hooked);
            } catch (ClassNotFoundException | NoClassDefFoundError ignored) {
                // Some SDK builds omit optional map controls or their support library.
            } catch (ReflectiveOperationException | RuntimeException | HookFailedError | LinkageError error) {
                module.log(Log.WARN, TAG, "无法接入 " + name + " 的定位生命周期", error);
            }
        }
        if (hooked.isEmpty()) {
            replaceSource.unhook();
            throw new NoSuchMethodException("没有可用的地图控件 getMap() 入口");
        }
    }

    private void installOwner(Class<?> owner, ClassLoader loader, Class<?> sourceClass,
                              Method setSource, Set<Method> hooked) throws ReflectiveOperationException {
        Method getMap = owner.getMethod("getMap");
        if (hooked.contains(getMap)) {
            return;
        }
        boolean isView = View.class.isAssignableFrom(owner);
        Method getActivity = isView ? null : owner.getMethod("getActivity");
        // Hook only SDK lifecycle overrides, never the framework Fragment base method.
        Method cleanup = findCleanup(owner, isView);
        HookHandle destroy = null;
        try {
            if (cleanup != null && !hooked.contains(cleanup)) {
                destroy = module.hook(cleanup).intercept(chain -> {
                    Object receiver = chain.getThisObject();
                    Object source = sourceFor(ownerSources, receiver);
                    synchronized (this) {
                        ownerSources.remove(receiver);
                        mapSources.values().removeIf(ref -> ref.get() == source);
                    }
                    if (source != null) {
                        deactivate(source);
                    }
                    return chain.proceed();
                });
            }
            module.hook(getMap).intercept(chain -> {
                Object map = chain.proceed();
                if (map != null && sourceFor(mapSources, map) == null) {
                    Object receiver = chain.getThisObject();
                    try {
                        Context context = isView ? ((View) receiver).getContext()
                                : (Context) getActivity.invoke(receiver);
                        if (context != null) {
                            Context app = context.getApplicationContext();
                            Object source = Proxy.newProxyInstance(loader, new Class<?>[]{sourceClass},
                                    new SystemLocationSource(app == null ? context : app, loader));
                            setSource.invoke(map, source);
                            synchronized (this) {
                                mapSources.put(map, new WeakReference<>(source));
                                ownerSources.put(receiver, new WeakReference<>(source));
                            }
                            module.log(Log.INFO, TAG, "已为 " + owner.getSimpleName() + " 接入系统定位源");
                        }
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                        module.log(Log.WARN, TAG, "安装地图系统定位源失败", error);
                    }
                }
                return map;
            });
        } catch (RuntimeException | HookFailedError | LinkageError error) {
            if (destroy != null) {
                destroy.unhook();
            }
            throw error;
        }
        hooked.add(getMap);
        if (destroy != null) {
            hooked.add(cleanup);
        }
    }

    private static Method findCleanup(Class<?> owner, boolean isView) {
        String[] names = isView ? new String[]{"onDestroy"} : new String[]{"onDestroyView", "onDestroy"};
        for (String name : names) {
            try {
                Method method = owner.getMethod(name);
                if (method.getDeclaringClass().getName().startsWith("com.amap.api.maps.")) {
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // Try the next lifecycle method.
            }
        }
        return null;
    }

    private static void deactivate(Object source) {
        ((SystemLocationSource) Proxy.getInvocationHandler(source)).deactivate();
    }

    private synchronized Object sourceFor(Map<Object, WeakReference<Object>> sources, Object key) {
        WeakReference<Object> reference = sources.get(key);
        return reference == null ? null : reference.get();
    }
}
