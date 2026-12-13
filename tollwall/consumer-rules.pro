# TollWall SDK consumer rules.
# The hosted paywall page calls window.TollwallAndroid.postMessage(json) by name.
-keepclassmembers class com.tollwall.sdk.** {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
