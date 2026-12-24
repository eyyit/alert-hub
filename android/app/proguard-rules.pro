# Alert Hub R8 / ProGuard keep rules.
-keepattributes SourceFile,LineNumberTable
-keep class com.impostorlabs.alerthub.push.HomeAlertsMessagingService { *; }
-keep class com.impostorlabs.alerthub.push.NotificationActionReceiver { *; }
-keep class com.impostorlabs.alerthub.push.ServerWatchdogWorker { *; }
