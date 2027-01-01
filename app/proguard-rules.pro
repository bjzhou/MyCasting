# Fix IllegalAccessError on Android 9 (API 28) ART verifier when R8 repackages
# subclasses of package-private Kotlin stdlib classes (e.g., kotlin.collections.*)
# into the root package without widening superclass visibility.
-allowaccessmodification
-keeppackagenames kotlin.**
