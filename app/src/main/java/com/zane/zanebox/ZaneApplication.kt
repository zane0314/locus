package com.zane.zanebox

import android.app.Application
import android.os.Trace

class ZaneApplication : Application() {
    override fun onCreate() {
        Trace.beginSection("Locus.AppOnCreate")
        try {
            super.onCreate()
            val process=if(android.os.Build.VERSION.SDK_INT>=28)getProcessName() else (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).runningAppProcesses?.firstOrNull { it.pid==android.os.Process.myPid() }?.processName
            mainProcess=process==packageName
            com.zane.zanebox.subscription.SubscriptionScheduler.connectionCheck={ context -> com.zane.zanebox.runtime.ServiceClient.isConnected(context) }
            com.zane.zanebox.subscription.SubscriptionScheduler.onUpdated={ context,id,applied -> com.zane.zanebox.runtime.ServiceClient.updateSubscription(context,id,applied) }
            if(mainProcess) {
                (getSystemService(NOTIFICATION_SERVICE) as? android.app.NotificationManager)?.let {
                    com.zane.zanebox.runtime.ZaneRuntime.ensureNotificationChannel(it)
                }
            }
        } finally {
            Trace.endSection()
        }
    }
    companion object { @Volatile var mainProcess=false;private set }
}
