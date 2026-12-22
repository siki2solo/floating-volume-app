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

# Keep Tier-0 Undo snapshot, Slime evolution/mood enums, v5.5-v6.1 backup/agent/RAG/MCP data classes, and Model Profile specs
-keep class com.example.floatingvolume.FerriteApplication { *; }
-keep class com.example.floatingvolume.SettingsBackupManager { *; }
-keep class com.example.floatingvolume.SettingsBackupManager$* { *; }
-keep class com.example.floatingvolume.SettingsBackupManager$BackupValidationResult$* { *; }
-keep class com.example.floatingvolume.Tier0CommandRouter$ActionUndoSnapshot { *; }
-keep class com.example.floatingvolume.Tier0CommandRouter$ParsedCommand { *; }
-keep class com.example.floatingvolume.Tier0CommandRouter$ExecutionResult { *; }
-keep class com.example.floatingvolume.AgentToolCall { *; }
-keep class com.example.floatingvolume.AgentToolResult { *; }
-keep class com.example.floatingvolume.AgentToolParser { *; }
-keep class com.example.floatingvolume.AgentToolParser$* { *; }
-keep class com.example.floatingvolume.AgentToolEngine { *; }
-keep class com.example.floatingvolume.AgentToolEngine$* { *; }
-keep class com.example.floatingvolume.SkillPackRepository$SkillPack { *; }
-keep class com.example.floatingvolume.CoreFactRecord { *; }
-keep class com.example.floatingvolume.ClipboardVaultEntry { *; }
-keep class com.example.floatingvolume.ChatToolTraceItem { *; }
-keep class com.example.floatingvolume.AsmChatSession { *; }
-keep class com.example.floatingvolume.AsmChatMessageRecord { *; }
-keep class com.example.floatingvolume.AsmRagDocument { *; }
-keep class com.example.floatingvolume.AsmRagChunk { *; }
-keep class com.example.floatingvolume.LocalMcpBridgeClient { *; }
-keep class com.example.floatingvolume.LocalMcpBridgeClient$* { *; }
-keep class com.example.floatingvolume.LocalModelManager$ModelPreset { *; }
-keep class com.example.floatingvolume.LocalModelManager$InstalledModel { *; }
-keep class com.example.floatingvolume.ModelProfileRegistry { *; }
-keep class com.example.floatingvolume.ModelProfileRegistry$* { *; }
-keep class com.example.floatingvolume.EngineRoute { *; }
-keep class com.example.floatingvolume.ThinkingBudgetMode { *; }
-keep class com.example.floatingvolume.VisionTokenBudget { *; }
-keep class com.example.floatingvolume.SlimeEvolutionManager$SlimeForm { *; }
-keep class com.example.floatingvolume.SlimeOrbCanvasView$SlimeMood { *; }
-keep class com.example.floatingvolume.FloatingVolumeWidgetProvider { *; }
-keep class com.example.floatingvolume.FloatingSleepTimerWidgetProvider { *; }
-keep class com.example.floatingvolume.AutomationActionReceiver { *; }
-keep class com.example.floatingvolume.VolumeHistoryStore { *; }
-keep class com.example.floatingvolume.VolumeHistoryStore$* { *; }
-keep class com.example.floatingvolume.HeadphoneSafetyGuard { *; }
-keep class com.example.floatingvolume.HeadphoneSafetyGuard$* { *; }
-keep class com.example.floatingvolume.PlacementPreviewSheet { *; }
-keep class com.example.floatingvolume.PlacementPreviewSheet$* { *; }
-keep class com.example.floatingvolume.AppStorageManagerController { *; }
-keep class com.example.floatingvolume.AppStorageManagerController$* { *; }
-keep class com.example.floatingvolume.AndroidToolboxController { *; }
-keep class com.example.floatingvolume.AndroidToolboxController$* { *; }
-keep class com.example.floatingvolume.DataExportHubController { *; }
-keep class com.example.floatingvolume.DataExportHubController$* { *; }
-keep class com.example.floatingvolume.SystemToolsController { *; }
-keep class com.example.floatingvolume.SystemToolsController$* { *; }
-keep class com.example.floatingvolume.PackageInstallStatusReceiver { *; }
-keep class com.example.floatingvolume.PackageInstallStatusReceiver$* { *; }
-keep class com.example.floatingvolume.PureArchiveEngine { *; }
-keep class com.example.floatingvolume.PureArchiveEngine$* { *; }
-keep class com.example.floatingvolume.ZArchiverController { *; }
-keep class com.example.floatingvolume.ZArchiverController$* { *; }
-keep class com.example.floatingvolume.TextLogEditorSheet { *; }
-keep class com.example.floatingvolume.TextLogEditorSheet$* { *; }
-keep class com.example.floatingvolume.StorageSpaceAnalyzer { *; }
-keep class com.example.floatingvolume.StorageSpaceAnalyzer$* { *; }
-keep class com.example.floatingvolume.AdbKeyStore { *; }
-keep class com.example.floatingvolume.AdbKeyStore$* { *; }
-keep class com.example.floatingvolume.Spake2Ed25519 { *; }
-keep class com.example.floatingvolume.Spake2Ed25519$* { *; }
-keep class com.example.floatingvolume.LocalAdbEngine { *; }
-keep class com.example.floatingvolume.LocalAdbEngine$* { *; }
-keep class com.example.floatingvolume.AdbPairingService { *; }
-keep class com.example.floatingvolume.AdbPairingService$* { *; }
-keepclasseswithmembers class com.example.floatingvolume.FerriteShellDaemon {
    public static void main(java.lang.String[]);
}
-keep class com.example.floatingvolume.FerriteShellDaemon { *; }
-keep class com.example.floatingvolume.FerriteShellDaemon$* { *; }
-keep class com.example.floatingvolume.DaemonTransportClient { *; }
-keep class com.example.floatingvolume.DaemonTransportClient$* { *; }
-keep class com.example.floatingvolume.CacheCleanerController { *; }
-keep class com.example.floatingvolume.CacheCleanerController$* { *; }
-keep class com.example.floatingvolume.BrokerAuthRegistry { *; }
-keep class com.example.floatingvolume.BrokerAuthRegistry$* { *; }
-keep class com.example.floatingvolume.FerriteBrokerProvider { *; }
-keep class com.example.floatingvolume.FerriteBrokerProvider$* { *; }
-keep class com.example.floatingvolume.TermuxHttpBridge { *; }
-keep class com.example.floatingvolume.TermuxHttpBridge$* { *; }
-keep class com.example.floatingvolume.AgentTurboBackend { *; }
-keep class com.example.floatingvolume.AgentTurboBackend$* { *; }
-keep class com.example.floatingvolume.AppLockManager { *; }
-keep class com.example.floatingvolume.AppLockManager$* { *; }
-keep class com.example.floatingvolume.PatternLockView { *; }
-keep class com.example.floatingvolume.PatternLockView$* { *; }
-keep class com.example.floatingvolume.LockPromptViews { *; }
-keep class com.example.floatingvolume.LockPromptViews$* { *; }
-keep class com.example.floatingvolume.LockSettingsSheet { *; }
-keep class com.example.floatingvolume.LockSettingsSheet$* { *; }
-keep class com.example.floatingvolume.AudioGuard { *; }
-keep class com.example.floatingvolume.AudioGuard$* { *; }
-keep class com.example.floatingvolume.LockAuthActivity { *; }
-keep class com.example.floatingvolume.LockAuthActivity$* { *; }
-keep class com.example.floatingvolume.DeviceAppLockOverlay { *; }
-keep class com.example.floatingvolume.DeviceAppLockOverlay$* { *; }

# Keep LiteRT-LM, MediaPipe UniversalEmbedder, and ML Kit Text Recognition reflection/native bindings
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.mediapipe.** { *; }
-keep class com.google.mlkit.** { *; }

# Targeted -dontwarn rules for optional/unused transitive library references only
-dontwarn com.google.ai.edge.litertlm.**
-dontwarn com.google.mediapipe.**
-dontwarn com.google.mlkit.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn java.lang.invoke.StringConcatFactory
