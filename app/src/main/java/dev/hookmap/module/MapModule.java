package dev.hookmap.module;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.error.HookFailedError;

public final class MapModule extends XposedModule {
    private static final String TAG = "HookMap";

    private boolean fusionInstalled;
    private boolean clientInstalled;
    private boolean mapInstalled;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage()) {
            return;
        }
        Log.i(TAG, "模块进入宿主 " + param.getPackageName() + " pid=" + android.os.Process.myPid());
        installAvailable(param.getClassLoader(), param.getApplicationInfo());
        if (fusionInstalled || clientInstalled) {
            return;
        }
        try {
            Method onCreate = android.app.Instrumentation.class.getMethod("callApplicationOnCreate",
                    android.app.Application.class);
            hook(onCreate).intercept(chain -> {
                android.app.Application app = (android.app.Application) chain.getArg(0);
                if (param.getPackageName().equals(app.getPackageName())) {
                    installAvailable(app.getClassLoader(), null);
                }
                return chain.proceed();
            });
            Method activityCreate = android.app.Instrumentation.class.getMethod("callActivityOnCreate",
                    android.app.Activity.class, android.os.Bundle.class);
            hook(activityCreate).intercept(chain -> {
                android.app.Activity activity = (android.app.Activity) chain.getArg(0);
                if (!clientInstalled && !fusionInstalled && param.getPackageName().equals(activity.getPackageName())) {
                    installAvailable(activity.getClass().getClassLoader(), null);
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException | HookFailedError error) {
            Log.w(TAG, "无法在应用初始化后检查 SDK", error);
        }
    }

    private synchronized void installAvailable(ClassLoader loader, android.content.pm.ApplicationInfo scan) {
        if (!fusionInstalled) {
            try {
                Class<?> service = loader.loadClass("com.amap.location.sdkh.AmapLocationService");
                new SdkFusionHooks(this, loader, service);
                fusionInstalled = true;
            } catch (ClassNotFoundException ignored) {
                // Only SDKH hosts expose this service.
            } catch (ReflectiveOperationException | RuntimeException | HookFailedError | LinkageError error) {
                Log.w(TAG, "融合定位入口注册失败", error);
            }
        }
        if (!clientInstalled) {
            try {
                LocationClientMethods methods;
                try {
                    methods = LocationClientMethods.byPublicNames(loader);
                } catch (ClassNotFoundException | NoSuchMethodException ignored) {
                    methods = scan == null ? null : LocationClientMethods.byDexKit(scan, loader);
                }
                if (methods != null) {
                    new StandaloneLocationHooks(this, methods);
                    clientInstalled = true;
                    Log.i(TAG, "独立定位 Hook 安装完成 " + methods.owner.getName());
                }
            } catch (ReflectiveOperationException | java.io.IOException
                     | RuntimeException | HookFailedError | LinkageError error) {
                Log.w(TAG, "无法接入独立定位 SDK", error);
            }
        }
        if (!mapInstalled) {
            try {
                Class<?> map = loader.loadClass("com.amap.api.maps.AMap");
                new MapLocationHooks(this).install(map, loader);
                mapInstalled = true;
                watchSetter(map, "setMapType", int.class);
                watchSetter(map, "setTrafficEnabled", boolean.class);
            } catch (ClassNotFoundException ignored) {
                // Standalone location does not require the map SDK.
            } catch (ReflectiveOperationException | RuntimeException | HookFailedError | LinkageError error) {
                Log.w(TAG, "无法接入地图 SDK", error);
            }
        }
    }
    private void watchSetter(Class<?> mapClass, String name, Class<?> argumentType) {
        try {
            Method method = mapClass.getDeclaredMethod(name, argumentType);
            hook(method).intercept(chain -> {
                Object result = chain.proceed();
                log(Log.INFO, TAG, "AMap." + name + "(" + chain.getArg(0) + ")");
                return result;
            });
            log(Log.INFO, TAG, "已注册 AMap." + name);
        } catch (NoSuchMethodException | HookFailedError error) {
            log(Log.WARN, TAG, "无法注册 AMap." + name, error);
        }
    }
}

