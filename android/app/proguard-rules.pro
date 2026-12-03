# BouncyCastle (OpenPGP and S/MIME). OpenPGP uses the lightweight Bc* classes directly; S/MIME
# uses BC's JCA provider as an object (never registered by name), and that provider loads its
# algorithm classes ($Mappings, *Spi) by name: keep them, or release builds have no algorithms.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.pqc.jcajce.provider.** { *; }
# Optional parts BC refers to that Android doesn't have (LDAP cert stores, javax.naming).
-dontwarn javax.naming.**
-dontwarn org.bouncycastle.jce.provider.X509LDAPCertStoreSpi
-dontwarn org.bouncycastle.x509.util.LDAPStoreHelper
