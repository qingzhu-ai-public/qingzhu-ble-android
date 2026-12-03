# 青竹内核 consumer rules（模块依赖模式下生效；打包模式由门面 consumer-rules 统一维护）

# 公共 API
-keep public class com.qingzhu.ble.sdk.core.api.** { public *; }
-keep public interface com.qingzhu.ble.sdk.core.api.** { *; }
-keep public class com.qingzhu.ble.sdk.core.common.ErrorCode { public *; }
-keepclassmembers enum com.qingzhu.ble.sdk.core.** { *; }

# 协议插件实现类
-keep class * implements com.qingzhu.ble.sdk.core.protocol.ProtocolPlugin {
    public <init>();
}

# JNI
-keepclasseswithmembernames class * {
    native <methods>;
}
