# Keep enum metadata used by Dir.valueOf(...) in AgentService
-keepclassmembers enum com.forkedlab.skysurf.core.Dir {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep line numbers for cleaner stack traces in demo/release crash logs
-keepattributes SourceFile,LineNumberTable
