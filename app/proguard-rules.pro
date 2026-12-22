# Names and paths of recordings are in many exceptions, also in those that Media3 logs. The log of
# the device ends up in bug reports, so the release build writes nothing to it.
# Without the fixed result, calls would stay where Kotlin passes their result on.
-assumenosideeffects class android.util.Log {
    public static int v(...) return 0;
    public static int d(...) return 0;
    public static int i(...) return 0;
    public static int w(...) return 0;
    public static int e(...) return 0;
    public static int wtf(...) return 0;
    public static int println(...) return 0;
}
