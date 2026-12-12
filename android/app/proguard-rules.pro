# OkHttp / Okio — sebahagian besar sudah ada consumer rules,
# tetapi kelas TLS pilihan ini sering memicu amaran R8.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn kotlinx.**
