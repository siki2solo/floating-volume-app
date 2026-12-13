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

# Keep Tier-0 Undo snapshot, Slime evolution/mood enums, and Model Profile specs
-keep class com.example.floatingvolume.Tier0CommandRouter$ActionUndoSnapshot { *; }
-keep class com.example.floatingvolume.Tier0CommandRouter$ParsedCommand { *; }
-keep class com.example.floatingvolume.Tier0CommandRouter$ExecutionResult { *; }
-keep class com.example.floatingvolume.LocalModelManager$ModelPreset { *; }
-keep class com.example.floatingvolume.LocalModelManager$InstalledModel { *; }
-keep class com.example.floatingvolume.ModelProfileRegistry { *; }
-keep class com.example.floatingvolume.ModelProfileRegistry$* { *; }
-keep class com.example.floatingvolume.EngineRoute { *; }
-keep class com.example.floatingvolume.ThinkingBudgetMode { *; }
-keep class com.example.floatingvolume.VisionTokenBudget { *; }
-keep class com.example.floatingvolume.SlimeEvolutionManager$SlimeForm { *; }
-keep class com.example.floatingvolume.SlimeOrbCanvasView$SlimeMood { *; }

# Keep LiteRT-LM & MediaPipe UniversalEmbedder reflection/native bindings
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.mediapipe.** { *; }
