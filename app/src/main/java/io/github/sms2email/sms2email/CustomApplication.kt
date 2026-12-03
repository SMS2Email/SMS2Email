package io.github.sms2email.sms2email

import android.app.Application
import android.content.Intent
import kotlin.system.exitProcess

class CustomApplication : Application() {
  override fun onCreate() {
    super.onCreate()
    val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      try {
        startActivity(
            Intent(this, CrashActivity::class.java).apply {
              putExtra("crash_message", throwable.toString())
              putExtra("stack_trace", throwable.stackTraceToString())
              addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
      } catch (_: Exception) {
        defaultHandler?.uncaughtException(thread, throwable)
      }
      exitProcess(1)
    }
  }
}
