# Test-only androidTest minification: javax.lang.model annotations are
# referenced only by error_prone annotations used by androidx.test; they are
# not needed at runtime in the test APK.
-dontwarn javax.lang.model.element.Modifier

# Keep the consumer's Application entry point so R8 leaves a valid installable
# APK (everything else, including inspector classes, stays stripped).
-keep class dev.chuckest.noop.consumer.NoopConsumerApp { *; }

# Keep Kotlin stdlib unobfuscated: the androidTest APK is minified separately
# and references the canonical kotlin.* names at runtime.
-keep class kotlin.** { *; }
-keepclassmembers class kotlin.** { *; }

# Keep the consumed no-op API + OkHttp surface: the consumer's androidTest APK
# exercises them (minified separately); like any dependency API surface, they
# are kept un-obfuscated for the runtime tests.
-keep class dev.chuckest.api.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
