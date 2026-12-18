# Preserva JNI e callbacks nativos da libVLC no build Release (R8)
-keep class org.videolan.libvlc.** { *; }
-dontwarn org.videolan.libvlc.**

# Preserva componentes Android registrados via Manifest
-keep class com.autocine.player.receiver.BootReceiver { *; }
-keep class com.autocine.player.service.VideoPlaybackService { *; }
-keep class com.autocine.player.MainActivity { *; }

# Evita falha no R8 por referências opcionais em bibliotecas AndroidX/Kotlin/libVLC
-dontwarn androidx.**
-dontwarn kotlin.**
-dontwarn kotlinx.**
-dontwarn javax.**
-dontwarn java.**
-dontwarn sun.**
-dontwarn org.slf4j.**
