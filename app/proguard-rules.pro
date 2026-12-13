# Keep JNI callback invoked by libidroidpanel.so
-keep class dev.idroid.panel.DisplayLink {
    public static void onFrameSize();
}
