# Preserva JNI e callbacks nativos da libVLC no build Release (R8)
-keep class org.videolan.libvlc.** { *; }
-dontwarn org.videolan.libvlc.**

# Preserva componentes Android registrados dinamicamente / via Manifest
-keep class com.autocine.player.receiver.BootReceiver { *; }
-keep class com.autocine.player.service.VideoPlaybackService { *; }

# Otimizações agressivas de bytecode para hardware 32-bit
-optimizationpasses 3
-repackageclasses 'o'
-allowaccessmodification
