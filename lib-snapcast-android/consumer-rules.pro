# Keep JNI entry points on SnapcastNative
-keep class tech.capullo.lib_snapcast_android.SnapcastNative {
    native <methods>;
}

# Keep callback interfaces and implementations invoked from native code via GetMethodID
-keep interface tech.capullo.lib_snapcast_android.StreamControlCallback {
    void onStart(java.lang.String);
    void onCommand(java.lang.String, java.lang.String);
}
-keep class * implements tech.capullo.lib_snapcast_android.StreamControlCallback {
    void onStart(java.lang.String);
    void onCommand(java.lang.String, java.lang.String);
}

-keep interface tech.capullo.lib_snapcast_android.SnapcastNative$NativeClientCallback {
    void onStateChanged(int, java.lang.String);
    void onSyncStats(long, long, long, long, long, long, int, int, boolean);
    void onTimeSynced(double);
}
-keep class * implements tech.capullo.lib_snapcast_android.SnapcastNative$NativeClientCallback {
    void onStateChanged(int, java.lang.String);
    void onSyncStats(long, long, long, long, long, long, int, int, boolean);
    void onTimeSynced(double);
}

-keep interface tech.capullo.lib_snapcast_android.SnapcastPcmTapListener {
    void onPcm(byte[], int, int, int, int);
}
-keep class * implements tech.capullo.lib_snapcast_android.SnapcastPcmTapListener {
    void onPcm(byte[], int, int, int, int);
}
