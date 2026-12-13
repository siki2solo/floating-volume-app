# Keep ARM64 NEON JNI bridge methods intact
-keep class com.example.floatingvolume.data.engine.LlmAsmEngineImpl { *; }
-keep class com.example.floatingvolume.data.engine.LlmAsmEngineImpl$* { *; }
