# Keep ARM64 NEON JNI bridge & LiteRT-LM / MediaPipe UniversalEmbedder classes intact
-keep class com.example.floatingvolume.data.engine.LlmAsmEngineImpl { *; }
-keep class com.example.floatingvolume.data.engine.LlmAsmEngineImpl$* { *; }
-keep class com.example.floatingvolume.data.engine.LiteRtEngineImpl { *; }
-keep class com.example.floatingvolume.data.engine.EmbeddingGemmaEngineImpl { *; }
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.mediapipe.** { *; }
