# 保留 WorkManager Worker 的无参/反射构造（后台保底轮询）
-keep class * extends androidx.work.ListenableWorker {
    public <init>(...);
}
# 保留清单内四大组件与小部件入口，避免反射实例化被裁剪
-keep class com.notifies.app.** extends android.app.Service { <init>(...); }
-keep class com.notifies.app.** extends android.content.BroadcastReceiver { <init>(...); }
-keep class com.notifies.app.** extends android.appwidget.AppWidgetProvider { <init>(...); }
-keep class com.notifies.app.** extends android.content.ContentProvider { <init>(...); }

# OkHttp / Okio 可选平台实现
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
