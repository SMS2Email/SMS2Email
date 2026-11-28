package io.github.sms2email.sms2email

import android.app.Activity
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi

// Android 17 withholds OTP SMS from most apps for three hours (WebOTP and SMS Retriever format
// for every app, standard SMS for apps targeting 37+). Connected device companion apps are
// exempt, so the user can associate this app with a Bluetooth device.
// https://developer.android.com/about/versions/17/behavior-changes-all

private const val PREFS = "companion"
private const val KEY_WAS_PAIRED = "was_paired"
private const val LOST_NOTIFICATION_ID = 0x40000001

@ChecksSdkIntAtLeast(api = 37)
fun companionPairingRelevant(context: Context): Boolean =
    Build.VERSION.SDK_INT >= 37 &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

@RequiresApi(37)
fun associatedCompanionDevices(context: Context): List<String> =
    runCatching {
          companionManager(context).myAssociations.map { info ->
            info.displayName?.toString() ?: info.deviceMacAddress?.toString() ?: "#${info.id}"
          }
        }
        .getOrDefault(emptyList())

@RequiresApi(37)
fun startCompanionPairing(
    activity: Activity,
    launch: (IntentSender) -> Unit,
    onFailure: (String) -> Unit,
) {
  val request =
      AssociationRequest.Builder()
          .addDeviceFilter(BluetoothDeviceFilter.Builder().build())
          .setSingleDevice(false)
          .build()
  runCatching {
        companionManager(activity)
            .associate(
                request,
                activity.mainExecutor,
                object : CompanionDeviceManager.Callback() {
                  override fun onAssociationPending(intentSender: IntentSender) =
                      launch(intentSender)

                  override fun onAssociationCreated(associationInfo: AssociationInfo) =
                      setWasPaired(activity, true)

                  override fun onFailure(error: CharSequence?) =
                      onFailure(error?.toString() ?: "Could not create the association.")
                },
            )
      }
      .onFailure { onFailure(it.message ?: "Could not start companion pairing.") }
}

@RequiresApi(37)
fun removeCompanionPairing(context: Context) {
  setWasPaired(context, false)
  val manager = companionManager(context)
  runCatching { manager.myAssociations.forEach { manager.disassociate(it.id) } }
}

/** Posts a notification once when a previously created association has disappeared. */
fun notifyIfCompanionLost(context: Context) {
  if (!companionPairingRelevant(context)) return
  val paired = associatedCompanionDevices(context).isNotEmpty()
  val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  if (paired || !prefs.getBoolean(KEY_WAS_PAIRED, false)) {
    if (paired) setWasPaired(context, true)
    return
  }
  setWasPaired(context, false)
  notify(
      context,
      LOST_NOTIFICATION_ID,
      "Companion pairing removed",
      "SMS verification codes may be delayed for 3 hours. Open SMS2Email to pair again.",
      android.R.drawable.ic_dialog_alert,
  )
}

private fun setWasPaired(context: Context, value: Boolean) =
    context
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_WAS_PAIRED, value)
        .apply()

@RequiresApi(37)
private fun companionManager(context: Context): CompanionDeviceManager =
    context.getSystemService(CompanionDeviceManager::class.java)
