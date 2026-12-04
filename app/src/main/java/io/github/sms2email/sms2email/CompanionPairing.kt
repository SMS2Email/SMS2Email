package io.github.sms2email.sms2email

import android.app.Activity
import android.app.PendingIntent
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi

// Android 17 withholds OTP SMS from most apps for three hours. Connected device companion apps
// are exempt, so the user can associate this app with a Bluetooth device.
// https://developer.android.com/about/versions/17/behavior-changes-all

private const val PREFS = "companion"
private const val KEY_WAS_PAIRED = "was_paired"
private const val LOST_NOTIFICATION_ID = 0x40000001

@ChecksSdkIntAtLeast(api = 37)
fun companionPairingRelevant(context: Context): Boolean =
    Build.VERSION.SDK_INT >= 37 &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

fun associatedCompanionDevices(context: Context): List<String>? {
  if (!companionPairingRelevant(context)) return null
  return runCatching {
        companionManager(context)?.myAssociations?.map { info ->
          info.displayName?.toString() ?: info.deviceMacAddress?.toString() ?: "#${info.id}"
        }
      }
      .getOrNull()
}

fun startCompanionPairing(
    activity: Activity,
    launch: (IntentSender) -> Unit,
    onAssociated: () -> Unit,
    onFailure: (String) -> Unit,
) {
  if (!companionPairingRelevant(activity)) return
  val manager =
      companionManager(activity) ?: return onFailure("Companion device service is unavailable.")
  val appContext = activity.applicationContext
  val request =
      AssociationRequest.Builder()
          .addDeviceFilter(BluetoothDeviceFilter.Builder().build())
          .setSingleDevice(false)
          .build()
  runCatching {
        manager.associate(
            request,
            activity.mainExecutor,
            object : CompanionDeviceManager.Callback() {
              override fun onAssociationPending(intentSender: IntentSender) {
                if (!activity.isFinishing && !activity.isDestroyed) {
                  runCatching { launch(intentSender) }
                }
              }

              override fun onAssociationCreated(associationInfo: AssociationInfo) {
                setWasPaired(appContext, true)
                onAssociated()
              }

              override fun onFailure(error: CharSequence?) {
                val message = error?.toString().orEmpty()
                if (message == "user_rejected" ||
                    message.equals("canceled", ignoreCase = true) ||
                    message.equals("cancelled", ignoreCase = true)) {
                  return
                }
                onFailure(message.ifBlank { "Could not create the association." })
              }
            },
        )
      }
      .onFailure { onFailure(it.message ?: "Could not start companion pairing.") }
}

fun removeCompanionPairing(context: Context) {
  if (!companionPairingRelevant(context)) return
  setWasPaired(context, false)
  val manager = companionManager(context) ?: return
  runCatching { manager.myAssociations.forEach { manager.disassociate(it.id) } }
}

/** Posts a notification once when a previously created association has disappeared. */
fun notifyIfCompanionLost(context: Context) {
  val devices = associatedCompanionDevices(context) ?: return
  val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  val wasPaired = prefs.getBoolean(KEY_WAS_PAIRED, false)
  if (devices.isNotEmpty()) {
    if (!wasPaired) setWasPaired(context, true)
    return
  }
  if (!wasPaired) return
  setWasPaired(context, false)
  val openApp =
      PendingIntent.getActivity(
          context,
          0,
          Intent(context, MainActivity::class.java),
          PendingIntent.FLAG_IMMUTABLE,
      )
  notify(
      context,
      LOST_NOTIFICATION_ID,
      "Companion pairing removed",
      "SMS verification codes may be delayed for 3 hours. Open SMS2Email to pair again.",
      android.R.drawable.ic_dialog_alert,
      openApp,
  )
}

private fun setWasPaired(context: Context, value: Boolean) =
    context
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_WAS_PAIRED, value)
        .apply()

@RequiresApi(37)
private fun companionManager(context: Context): CompanionDeviceManager? =
    context.getSystemService(CompanionDeviceManager::class.java)
