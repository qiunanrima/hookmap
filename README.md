# HookMap

用于学习高德 Android 3D 地图 SDK 的 LSPosed 模块。模块通过 libxposed API 102 的 `onPackageReady` 获取宿主 ClassLoader，观察 `AMap.setMapType(int)` 和 `AMap.setTrafficEnabled(boolean)`。拦截器继续执行原调用，成功返回后记录传入的图层类型或路况开关。

## 系统定位

在高德地图 17.02.0.2010 中，模块接管 SDKH 的融合定位请求，通过 Android `LocationManager` 订阅真实位置。系统位置经宿主的 `TypeConverter` 送入原有基础位置回调，沿用宿主的坐标处理。宿主停止融合请求时释放系统订阅。定位上下文尚未初始化或系统订阅失败时，该次会话继续使用宿主实现。可用 `adb logcat -s HookMapFusion HookMapLocation` 核对订阅与回调。

模块在宿主通过 `MapView`、`TextureMapView` 或高德地图 Fragment 等控件调用 `getMap()` 时安装系统定位源。该地图后续设置定位源时，模块继续使用系统定位源。定位图层仍由宿主通过 `AMap.setMyLocationEnabled(...)` 控制。关闭定位图层或销毁地图控件时移除系统监听。

定位由 Android `LocationManager` 提供。自动模式直接向系统 GPS 和网络定位源订阅；两者均无法注册时，Android 12 及以上再尝试系统融合提供者。模块将系统位置转换成高德地图坐标后交给定位蓝点。`HookMapLocation` 会记录接管、订阅和首个结果的来源，日志中省略经纬度。

宿主 App 需声明 `ACCESS_COARSE_LOCATION`，需要精确定位时也声明 `ACCESS_FINE_LOCATION`。先通过宿主的正常授权流程授予权限、打开设备的系统定位，再开启地图定位图层。如果已开启图层后才授权，关闭再开启图层以重新订阅。

### 独立定位客户端

宿主直接创建 `AMapLocationClient` 时，模块也会接管 `startLocation()` 和 `stopLocation()`，通过原来的 `AMapLocationListener` 返回 `AMapLocation`。支持定位模式、更新间隔和单次定位。实时回调和最后位置遵循宿主提交的坐标偏转选项。仅设备模式使用系统 GPS，低功耗模式使用系统网络定位，高精度模式沿用上面的融合定位策略。`getLastKnownLocation()` 返回当前客户端上一次成功获得的系统位置。

`isOnceLocationLatest()` 按单次定位处理，收到首个有效位置后停止，等待上限为 30 秒。系统回调提供坐标、精度等位置数据。地址解析、跨进程缓存、高德后台保活和 H5 辅助定位属于独立能力，当前替换覆盖 Android 客户端的常规定位回调。

### DexKit 回退

独立定位优先按公开类名和方法签名安装 Hook。查找失败时，DexKit 2.3.0 扫描宿主已安装的 APK 和 split APK，依据高德定位 SDK 11.3.101 的日志字符串和方法签名定位客户端。只有整组入口能够唯一匹配时才安装。若宿主的优化移除了特征字符串，或者修改了模块依赖的选项和结果接口，回退可能无法安装。地图蓝点仍使用公开 API 查找。

## 构建

使用 JDK 17 或更高版本和 Android SDK Platform 37。通过 Android Studio 生成 `local.properties`，或设置 `ANDROID_HOME` 指向本机 Android SDK。

```powershell
.\gradlew.bat :app:assembleDebug
```

模块 APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。在 LSPosed 管理器里选择集成了高德地图 SDK 的测试 App 作为模块作用域。

## 设备验证

1. 在运行支持 libxposed API 102 的 LSPosed 设备上安装宿主测试 App 和模块 APK，在管理器中启用 HookMap 并勾选宿主。
2. 强制停止并重新打开宿主。在宿主中获取 `MapView.getMap()` 返回的 `AMap`，调用 `aMap.setMapType(AMap.MAP_TYPE_SATELLITE)` 和 `aMap.setTrafficEnabled(true)`。
3. 查看 LSPosed 日志中的 `HookMap` 标签。正常情况下会看到两条注册日志，调用成功后可看到 `AMap.setMapType(...)` 与 `AMap.setTrafficEnabled(true)`。
4. 若出现类加载告警，确认测试 App 已集成高德 3D 地图 SDK，且公开 API 类可从宿主应用的 ClassLoader 加载。调用日志只会在对应 API 被调用且成功返回后出现。
5. 授权后调用 `aMap.setMyLocationEnabled(true)`，查看 `HookMapLocation` 的定位源安装和订阅日志，并验证地图蓝点随系统位置更新。把图层关闭后再打开，确认可以重新订阅。
6. 在宿主注册 `AMapLocationListener` 后调用 `startLocation()`，核对回调的 `getErrorCode()`、`getProvider()` 和 `getCoordType()`。分别验证单次和连续定位，并确认 `stopLocation()` 后停止回调。

[高德 Android 地图 SDK](https://lbs.amap.com/api/android-sdk/summary/) · [地图图层接口示例](https://lbs.amap.com/api/android-sdk/guide/create-map/set-maptype) · [libxposed API](https://github.com/libxposed/api)


