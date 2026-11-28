# Aggressive R8 obfuscation and class repackaging
-repackageclasses 'o'
-allowaccessmodification
-overloadaggressively
-renamesourcefileattribute P

# Keep minimal metadata required by Retrofit, Moshi, and Compose
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations

# Entry points declared in AndroidManifest.xml
-keep public class com.example.RcApplication {
    public <init>();
}
-keep public class com.example.MainActivity {
    public <init>();
}
-keep public class com.example.service.BackgroundWorkspaceService {
    public <init>();
}
-keep public class com.example.ui.components.OtpCopyTrampolineActivity {
    public <init>();
}
-keep public class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}
-keep public class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}

# WebView JavascriptInterface methods
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Retrofit API interfaces
-keep,allowobfuscation,allowshrinking interface com.example.data.remote.RcHubApiService
-keepclassmembers interface com.example.data.remote.RcHubApiService {
    <methods>;
}
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}

# Moshi generated JSON adapters & models
-keep @com.squareup.moshi.JsonClass class *
-keepclassmembers class *JsonAdapter {
    public <init>(com.squareup.moshi.Moshi);
}
-keepclassmembers @com.squareup.moshi.JsonClass class * {
    <init>(...);
}

# Kotlin Coroutines / OkHttp optional platform classes
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn retrofit2.**
-dontwarn kotlinx.coroutines.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**
