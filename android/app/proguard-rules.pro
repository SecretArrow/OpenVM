# OpenVM ProGuard / R8 rules.
#
# Release builds currently ship with minification disabled
# (isMinifyEnabled = false, see app/build.gradle.kts), so these rules are not
# exercised today. They keep the WebView JavaScript bridge intact if shrinking
# is enabled later.

# Keep @JavascriptInterface members: the web UI calls into the native relay
# (window.OpenVMHost.postFromWeb) by reflection over the JS bridge.
-keepattributes JavascriptInterface
-keepclassmembers class dev.openvm.app.ui.WebBridgeRelay {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep annotation metadata used by the bridge codec and config model.
-keepattributes *Annotation*
