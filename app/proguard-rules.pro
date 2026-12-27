-allowaccessmodification
-repackageclasses ''

-keep class com.shareaudio.offline.AudioEngine {
    native <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
