# JNI entry points are resolved by their exact Java class and method names.
-keep class com.adib.rfiles.RustCore { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
