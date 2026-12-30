# Preserve readable source filenames & line numbers for R8 mapping.txt stack trace deobfuscation
-keepattributes SourceFile,LineNumberTable

# Keep all JNI native methods & C++ GetMethodID callback interfaces intact
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.example.floatingvolume.data.engine.LlmAsmEngineImpl { *; }
-keep class com.example.floatingvolume.data.engine.LlmAsmEngineImpl$* { *; }
-keep interface com.example.floatingvolume.data.engine.LlmAsmEngineImpl$NativeTokenCallback {
    void onToken(java.lang.String);
}
-keep class * implements com.example.floatingvolume.data.engine.LlmAsmEngineImpl$NativeTokenCallback {
    void onToken(java.lang.String);
}
-keep class com.example.floatingvolume.data.engine.LiteRtEngineImpl { *; }
-keep class com.example.floatingvolume.data.engine.LiteRtEngineImpl$* { *; }
-keep class com.example.floatingvolume.data.engine.EmbeddingGemmaEngineImpl { *; }
-keep class com.example.floatingvolume.data.engine.EmbeddingGemmaEngineImpl$* { *; }

# Keep UID 2000 app_process entry point for FerriteShellDaemon (launched via reflection/app_process)
-keepclasseswithmembers class com.example.floatingvolume.FerriteShellDaemon {
    public static void main(java.lang.String[]);
}

# Keep runtime reflection / enum names used across backup serialization & full-flavor SDK bridges
-keep class com.example.floatingvolume.EngineRoute { *; }
-keep class com.example.floatingvolume.ThinkingBudgetMode { *; }
-keep class com.example.floatingvolume.VisionTokenBudget { *; }
-keep class com.example.floatingvolume.SlimeEvolutionManager$SlimeForm { *; }
-keep class com.example.floatingvolume.SlimeOrbCanvasView$SlimeMood { *; }
-keep class com.example.floatingvolume.SettingsBackupManager$BackupValidationResult$* { *; }

# Keep Ferrite Game Hub & Sketch Activity class names targeted (manifest-registered, no wildcard member keep)
-keep class com.example.floatingvolume.gamehub.GameHubActivity
-keep class com.example.floatingvolume.gamehub.chess.ChessStudioActivity
-keep class com.example.floatingvolume.gamehub.games.ArcadeGameHostActivity
-keep class com.example.floatingvolume.gamehub.ReactionDuelView
-keep class com.example.floatingvolume.sketch.SketchMiniActivity
-keep class com.example.floatingvolume.PresetPickerWidgetProvider
-keep class com.example.floatingvolume.GamingPresetTileService
-keep class com.example.floatingvolume.QuickSketchTileService
-keep class com.example.floatingvolume.SmartScreenshotTileService
-keep class com.example.floatingvolume.StorageHubController
-keep class com.example.floatingvolume.ModelStudioSheet
-keep class com.example.floatingvolume.ModelCompareSheet
-keep class com.example.floatingvolume.LibraryItemViews
-keep class com.example.floatingvolume.NeuralVoiceFacade
-keep class com.example.floatingvolume.HeaderSearchSheet

# Keep LiteRT-LM, MediaPipe UniversalEmbedder, and ML Kit Text Recognition reflection/native bindings (full flavor)
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.mediapipe.** { *; }
-keep class com.google.mlkit.** { *; }

# Keep in-app Voice ASR native/JNI/JNA bindings (full flavor)
-keep class com.example.floatingvolume.WhisperCppJni { *; }
-keep class org.vosk.** { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }

# Targeted -dontwarn rules for optional/unused transitive library references only
-dontwarn com.google.ai.edge.litertlm.**
-dontwarn com.google.mediapipe.**
-dontwarn com.google.mlkit.**
-dontwarn com.sun.jna.**
-dontwarn org.vosk.**
-dontwarn com.k2fsa.sherpa.onnx.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn java.lang.invoke.StringConcatFactory
