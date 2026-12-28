# R8 rules for release builds (see buildTypes.release in build.gradle), on top of the rules that the libraries
# (Room, WorkManager, Firebase, Gson, OkHttp, Glide) bring along themselves.
#
# R8 is on because Google Play requires it: from February 2027, apps with 10 MB or more of DEX code must
# be at least 25% shrunk, optimized and obfuscated, or they lose visibility on Google Play (Play Console,
# Android vitals, "DEX code optimization"). Shrinking the libraries, which are most of the app, is enough
# for that. ntfy is open source, so there is nothing to hide, and the rules below are generous on purpose:
# a rule too many costs a few kilobytes, a rule too few is a crash that only happens in release builds.

# Keep all of ntfy's own code as it is, with its names. A lot of it is found by name at runtime: the JSON
# classes that Gson reads and writes (backup files, server responses, the actions column in the database,
# the device state file), the settings fragments named in res/xml/main_preferences.xml, and the workers
# whose class names WorkManager stores in its database, also for work that an older version has scheduled.
-keep class io.heckel.ntfy.** { *; }

# Fragments are created by class name (app:fragment in preference XML, and when Android restores a screen),
# and WorkManager creates workers from the class name it has stored. This also covers the libraries' own.
-keep class * extends androidx.fragment.app.Fragment {
    public <init>();
}
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Markwon (Markdown) uses these to show GIF and SVG images, if they are there; the GIF library also calls
# into native code
-keep class pl.droidsonroids.gif.** { *; }
-keep class com.caverock.androidsvg.** { *; }

# Exceptions keep their names, also the libraries': they are shown as is in the connection error dialog
# and in the logs that users send in, when an exception has no message
-keepnames class * extends java.lang.Throwable

# Keep line numbers in stack traces. For library code that R8 has renamed, the file name becomes
# "r8-map-id-<id>", which names the mapping file of the build; with that file, a stack trace from the
# logs that users send in can be translated back:
#   retrace mapping.txt stacktrace.txt   (retrace is in the Android SDK, under cmdline-tools/latest/bin)
-keepattributes SourceFile,LineNumberTable
