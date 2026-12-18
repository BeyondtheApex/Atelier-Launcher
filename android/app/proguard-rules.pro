-keep class dev.flutterlauncher.home.GitNative { *; }
# TypeDescription initializes its logger with Class.getPackage().getName().
-keepnames class org.yaml.snakeyaml.TypeDescription
-keeppackagenames org.yaml.snakeyaml.**
-keep class dev.flutterlauncher.home.HostError { <init>(java.lang.String, java.lang.String); }

# Ktor probes for an IntelliJ JVM debugger through optional JMX classes.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
-dontwarn javax.management.MBeanException
-dontwarn javax.management.ReflectionException

# Preserve SSHD's service factories and provider loading in release builds.
-keep class org.apache.sshd.** { *; }
# SSHD bundles optional desktop JVM integrations unused by the Android server.
-dontwarn java.rmi.**
-dontwarn javax.security.auth.callback.NameCallback
-dontwarn javax.security.auth.login.**
-dontwarn net.i2p.crypto.eddsa.**
-dontwarn org.apache.tomcat.jni.**
-dontwarn org.ietf.jgss.**
