# Tiger Device Spoofer ProGuard Rules

# Keep Rust JNI bridge methods
-keep class com.tiger.mask.native.RustBridge { *; }

# Keep MethodChannel handler
-keep class com.tiger.mask.bridge.TigerMethodChannel { *; }

# Keep ConfigProvider
-keep class com.tiger.mask.config.ModuleConfigProvider { *; }

# Keep OneKeyProvider
-keep class com.tiger.mask.onekey.OneKeyProvider { *; }

# Keep BootGuard components
-keep class com.tiger.mask.boot.** { *; }
