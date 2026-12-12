# TrainChat R8 — 2.3.3

# kotlinx.serialization: сериализаторы генерируются плагином, но
# reflective-фолбэк (ignoreUnknownKeys, полиморфные поля) требует метаданных.
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.trainchat.**$$serializer { *; }
-keepclassmembers class dev.trainchat.** {
    *** Companion;
}
-keepclasseswithmembers class dev.trainchat.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Media3: правила поставляются consumer-правилами; оставляем только
# ServiceLoader-точки, которые R8 иногда вырезает.
-keep class androidx.media3.exoplayer.** { *; }
-keep class androidx.media3.session.** { *; }

# ZXing: генерация QR в рантайме через reflection-free API, но имена
# классов нужны для парсинга форматов.
-keep class com.google.zxing.** { *; }

# Keystore/крипто: не переименовываем исключения, которые мы разбираем по типу.
-keep class android.security.keystore.** { *; }
