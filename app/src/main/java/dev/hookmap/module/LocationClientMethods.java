package dev.hookmap.module;

import android.content.pm.ApplicationInfo;
import android.location.Location;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.MethodData;

final class LocationClientMethods {
    private static final String PREFIX = "com.amap.api.location.";

    enum Entry {
        LISTEN("setLocationListener", "sLocL", 1, "void"),
        UNLISTEN("unRegisterLocationListener", "unRL", 1, "void"),
        OPTIONS("setLocationOption", "sLocnO", 1, "void"),
        START("startLocation", "stl", 0, "void"),
        STOP("stopLocation", "stl", 0, "void"),
        DESTROY("onDestroy", "onDy", 0, "void"),
        STARTED("isStarted", "isS", 0, "boolean"),
        LAST("getLastKnownLocation", "gLastL", 0, null);

        final String name;
        final String tag;
        final int parameters;
        final String returns;

        Entry(String name, String tag, int parameters, String returns) {
            this.name = name;
            this.tag = tag;
            this.parameters = parameters;
            this.returns = returns;
        }
    }

    final Class<?> owner;
    private final EnumMap<Entry, Method> methods = new EnumMap<>(Entry.class);

    private LocationClientMethods(Class<?> owner) {
        this.owner = owner;
    }

    Method get(Entry entry) {
        return methods.get(entry);
    }

    static LocationClientMethods byPublicNames(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> owner = loader.loadClass(PREFIX + "AMapLocationClient");
        Class<?> listener = loader.loadClass(PREFIX + "AMapLocationListener");
        Class<?> options = loader.loadClass(PREFIX + "AMapLocationClientOption");
        LocationClientMethods result = new LocationClientMethods(owner);
        for (Entry entry : Entry.values()) {
            Method method;
            switch (entry) {
                case LISTEN:
                case UNLISTEN:
                    method = owner.getMethod(entry.name, listener);
                    break;
                case OPTIONS:
                    method = owner.getMethod(entry.name, options);
                    break;
                default:
                    method = owner.getMethod(entry.name);
            }
            result.methods.put(entry, method);
        }
        return result;
    }

    static LocationClientMethods byDexKit(ApplicationInfo app, ClassLoader loader)
            throws ReflectiveOperationException, IOException {
        System.loadLibrary("dexkit");
        List<String> paths = new ArrayList<>();
        if (app.sourceDir != null) {
            paths.add(app.sourceDir);
        }
        if (app.splitSourceDirs != null) {
            paths.addAll(Arrays.asList(app.splitSourceDirs));
        }

        LocationClientMethods result = null;
        for (String path : paths) {
            try (ZipFile apk = new ZipFile(path)) {
                if (apk.getEntry("classes.dex") == null) {
                    continue;
                }
            }
            try (DexKitBridge bridge = DexKitBridge.create(path)) {
                bridge.setThreadNum(2);
                for (ClassData data : bridge.findClass(FindClass.create().matcher(
                        ClassMatcher.create().usingStrings(
                                Arrays.asList("AMClt", "sLocnO", "gLastL", "unRL"), StringMatchType.Equals)))) {
                    if (result != null) {
                        throw new NoSuchMethodException("DexKit 匹配到多个独立定位客户端");
                    }
                    result = resolve(bridge, data, loader);
                }
            }
        }
        return result;
    }

    private static LocationClientMethods resolve(DexKitBridge bridge, ClassData candidate, ClassLoader loader)
            throws ReflectiveOperationException {
        LocationClientMethods result = new LocationClientMethods(candidate.getInstance(loader));
        Set<Method> distinct = new HashSet<>();
        for (Entry entry : Entry.values()) {
            MethodMatcher matcher = MethodMatcher.create()
                    .modifiers(Modifier.PUBLIC)
                    .paramCount(entry.parameters)
                    .usingStrings(Arrays.asList("AMClt", entry.tag), StringMatchType.Equals);
            if (entry.returns != null) {
                matcher.returnType(entry.returns);
            }
            Method target = null;
            for (MethodData data : bridge.findMethod(FindMethod.create()
                    .searchInClass(Collections.singletonList(candidate)).matcher(matcher))) {
                if (entry == Entry.START || entry == Entry.STOP) {
                    // Both methods have the same error tag. Only start emits the SDK client log tag.
                    boolean startTag = data.getUsingStrings().contains("AMapLocationClient");
                    if (startTag != (entry == Entry.START)) {
                        continue;
                    }
                }
                Method method = data.getMethodInstance(loader);
                if (target != null || method.getDeclaringClass() != result.owner
                        || Modifier.isStatic(method.getModifiers()) || !distinct.add(method)) {
                    throw new NoSuchMethodException("DexKit 匹配结果不唯一或签名不符 " + entry.name);
                }
                target = method;
            }
            if (target == null) {
                throw new NoSuchMethodException("DexKit 无法匹配 " + entry.name);
            }
            result.methods.put(entry, target);
        }
        Class<?> listener = result.get(Entry.LISTEN).getParameterTypes()[0];
        Class<?> response = result.get(Entry.LAST).getReturnType();
        if (!listener.isInterface() || result.get(Entry.UNLISTEN).getParameterTypes()[0] != listener
                || !Location.class.isAssignableFrom(response)) {
            throw new NoSuchMethodException("DexKit 定位监听器或返回类型不符");
        }
        return result;
    }
}
