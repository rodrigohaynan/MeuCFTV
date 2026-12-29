# Sem embaralhar nomes: os erros continuam legíveis.
-dontobfuscate
-keepattributes *Annotation*,InnerClasses,EnclosingMethod,Signature,SourceFile,LineNumberTable

-keep class com.rodrigohaynan.meucftv.** { *; }
# WebRTC (acesso remoto): o código nativo chama estas classes pelo nome.
-keep class org.webrtc.** { *; }
# Player RTSP.
-keep class com.alexvas.** { *; }
-dontwarn org.webrtc.**
-dontwarn com.alexvas.**
