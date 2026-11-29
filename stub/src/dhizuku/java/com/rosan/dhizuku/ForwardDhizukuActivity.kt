package com.rosan.dhizuku

import android.app.Activity
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle

class ForwardDhizukuActivity : Activity() {

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            val forward = Intent().apply {
                component = ComponentName(SHEVERY_PACKAGE, SHEVERY_REQUEST_ACTIVITY)
                action = intent.action ?: "com.rosan.dhizuku.action.REQUEST_DHIZUKU_PERMISSION"
                intent.extras?.let { putExtras(it) }
            }

            var callingPackage: String? = null
            var uid = -1
            try {
                val m = Activity::class.java.getMethod("getLaunchedFromUid")
                val res = m.invoke(this)
                if (res is Int) uid = res
            } catch (_: Throwable) {
            }
            if (callingPackage == null) {
                try {
                    val m = Activity::class.java.getMethod("getLaunchedFromPackage")
                    val res = m.invoke(this)
                    if (res is String) callingPackage = res
                } catch (_: Throwable) {
                }
            }
            val clientPackage = callingPackage ?: this.callingPackage ?: return finish()
            val packageUid = uid.takeIf { it >= 0 } ?: runCatching {
                packageManager.getPackageUid(clientPackage, 0)
            }.getOrNull() ?: return finish()

            forward.putExtra("packageName", clientPackage)
            forward.putExtra("uid", packageUid)
            if (callingActivity != null) {
                forward.addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
            } else {
                forward.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val options = if (Build.VERSION.SDK_INT >= 34) {
                ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            } else null
            startActivity(forward, options)
            overridePendingTransition(0, 0)
        } catch (t: Throwable) {
            t.printStackTrace()
        }

        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        const val SHEVERY_PACKAGE = "com.hamondev.shevery"
        const val SHEVERY_REQUEST_ACTIVITY = "moe.shizuku.manager.authorization.RequestPermissionActivity"
    }
}
