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

# Media3: правила поставляются consumer-правилами самого AAR, поэтому
# собственные широкие `-keep` здесь не нужны — они отключали сжатие
# библиотеки целиком и раздували APK. Классы из манифеста
# (MediaSessionService) R8 сохраняет автоматически.
#
# ZXing используется только напрямую (QRCodeWriter, MultiFormatReader,
# PlanarYUVLuminanceSource): без reflection, поэтому R8 может его сжимать.
#
# android.security.keystore.** — классы платформы, в APK их нет;
# Keystore-исключения (`KeyPermanentlyInvalidatedException` и др.)
# разбираются по типу из коробки и не требуют keep-правил.
