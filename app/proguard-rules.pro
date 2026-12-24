# BouncyCastle lightweight API is used reflectively in places; keep it.
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-keep class com.google.zxing.** { *; }
