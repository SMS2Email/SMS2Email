package io.github.sms2email.sms2email

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.core.content.ContextCompat
import io.github.sms2email.sms2email.preferences.MatrixPreference
import io.github.sms2email.sms2email.preferences.MatrixRoomOption
import io.github.sms2email.sms2email.preferences.getConfig
import io.github.sms2email.sms2email.preferences.updateMatrix
import io.github.sms2email.sms2email.send.MatrixSdkSession
import io.github.sms2email.sms2email.send.forgetMatrixSession
import io.github.sms2email.sms2email.send.getMatrixSession
import io.github.sms2email.sms2email.send.loadJoinedRooms
import io.github.sms2email.sms2email.send.markMatrixVerified
import io.github.sms2email.sms2email.send.newMatrixLoginClient
import io.github.sms2email.sms2email.send.verifiedMatrixIds
import io.github.sms2email.sms2email.ui.MatrixVerificationDialog
import io.github.sms2email.sms2email.ui.MatrixVerificationPrompt
import io.github.sms2email.sms2email.ui.SettingsScreen
import io.github.sms2email.sms2email.ui.theme.SMS2EmailTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.SessionVerificationController
import org.matrix.rustcomponents.sdk.SessionVerificationControllerDelegate
import org.matrix.rustcomponents.sdk.SessionVerificationData
import org.matrix.rustcomponents.sdk.SessionVerificationRequestDetails
import org.matrix.rustcomponents.sdk.SsoHandler

class MainActivity : ComponentActivity() {
  private val smsGranted = MutableStateFlow(false)
  private val phoneGranted = MutableStateFlow(false)
  private val notificationGranted = MutableStateFlow(false)
  private val companionDevices = MutableStateFlow<List<String>?>(null)
  private val companionChooserLauncher =
      registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        refreshCompanion()
      }
  private val matrixRooms = MutableStateFlow<Map<String, List<MatrixRoomOption>>>(emptyMap())
  private val matrixLoading = MutableStateFlow<Set<String>>(emptySet())
  private val verification = MutableStateFlow<MatrixVerificationPrompt?>(null)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val attachedControllers = mutableSetOf<SessionVerificationController>()
  private var activeController: SessionVerificationController? = null
  private var sasStartJob: Job? = null
  private var loginJob: Job? = null
  private var pendingLogin: Triple<MatrixPreference, Client, SsoHandler>? = null
  private var handledCallback: String? = null

  private val smsLauncher = permissionLauncher(smsGranted, "SMS")
  private val phoneLauncher = permissionLauncher(phoneGranted, "Phone")
  private val notificationLauncher = permissionLauncher(notificationGranted, "Notification")

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    smsGranted.value = hasPermission(Manifest.permission.RECEIVE_SMS)
    phoneGranted.value = hasPermission(Manifest.permission.READ_PHONE_STATE)
    notificationGranted.value =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            hasPermission(Manifest.permission.POST_NOTIFICATIONS)

    setContent {
      SMS2EmailTheme {
        val sms by smsGranted.collectAsState()
        val phone by phoneGranted.collectAsState()
        val notifications by notificationGranted.collectAsState()
        val companions by companionDevices.collectAsState()
        val rooms by matrixRooms.collectAsState()
        val loading by matrixLoading.collectAsState()
        val verified by verifiedMatrixIds.collectAsState()
        val prompt by verification.collectAsState()
        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
          if (isSystemInDarkTheme()) {
            Image(
                painter = painterResource(id = R.drawable.background_dark),
                contentDescription = "Background",
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                contentScale = ContentScale.FillWidth,
                alpha = 0.3f,
            )
          }
          Surface(
              modifier = Modifier.fillMaxSize(),
              color = Color.Transparent,
              contentColor = MaterialTheme.colorScheme.onBackground,
          ) {
            SettingsScreen(
                context = this@MainActivity,
                isSmsPermissionGranted = sms,
                onRequestSmsPermission = { smsLauncher.launch(Manifest.permission.RECEIVE_SMS) },
                isPhonePermissionGranted = phone,
                onRequestPhonePermission = {
                  phoneLauncher.launch(Manifest.permission.READ_PHONE_STATE)
                },
                isNotificationPermissionGranted = notifications,
                onRequestNotificationPermission = {
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                  }
                },
                matrixRooms = rooms,
                loadingMatrix = loading,
                verifiedMatrix = verified,
                onConnectMatrix = ::connectMatrix,
                onVerifyMatrix = ::verifyMatrix,
                onSelectMatrixRoom = { id, roomId ->
                  scope.launch { updateMatrix(this@MainActivity, id) { it.copy(roomId = roomId) } }
                },
                companionDevices = companions,
                onPairCompanion = ::pairCompanion,
                onRemoveCompanion = {
                  removeCompanionPairing(this@MainActivity)
                  refreshCompanion()
                },
                modifier = Modifier.fillMaxSize(),
            )
          }
          prompt?.let { active ->
            MatrixVerificationDialog(
                prompt = active,
                onAccept = {
                  val incoming =
                      active as? MatrixVerificationPrompt.Incoming
                          ?: return@MatrixVerificationDialog
                  runVerification {
                    it.acknowledgeVerificationRequest(incoming.userId, incoming.flowId)
                    it.acceptVerificationRequest()
                    verification.value =
                        MatrixVerificationPrompt.Waiting(
                            "Waiting for the other device to start emoji comparison…")
                  }
                },
                onConfirm = {
                  runVerification {
                    it.approveVerification()
                    verification.value =
                        MatrixVerificationPrompt.Waiting("Finishing device verification…")
                  }
                },
                onMismatch = {
                  runVerification {
                    it.declineVerification()
                    verification.value =
                        MatrixVerificationPrompt.Failed("The security codes did not match.")
                  }
                },
                onCancel = {
                  cancelPendingSasStart()
                  scope.launch {
                    runCatching {
                      activeController?.let { controller ->
                        if (active is MatrixVerificationPrompt.Incoming) {
                          controller.acknowledgeVerificationRequest(active.userId, active.flowId)
                        }
                        controller.cancelVerification()
                      }
                    }
                    verification.value = null
                  }
                },
                onDone = { verification.value = null },
            )
          }
        }
      }
    }
    handleMatrixRedirect(intent)
    loadPersistedMatrixRooms()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleMatrixRedirect(intent)
  }

  override fun onDestroy() {
    clearPendingLogin()
    attachedControllers.forEach { it.setDelegate(null) }
    attachedControllers.clear()
    scope.cancel()
    super.onDestroy()
  }

  private fun permissionLauncher(state: MutableStateFlow<Boolean>, label: String) =
      registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(this, "$label permission denied", Toast.LENGTH_SHORT).show()
        state.value = granted
      }

  private fun hasPermission(permission: String) =
      ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

  private fun clearPendingLogin() {
    pendingLogin?.let { (_, client, handler) ->
      handler.close()
      client.close()
    }
    pendingLogin = null
  }

  private fun connectMatrix(matrix: MatrixPreference) {
    loginJob?.cancel()
    clearPendingLogin()
    handledCallback = null
    loginJob =
        scope.launch {
          var client: Client? = null
          var handler: SsoHandler? = null
          try {
            client = newMatrixLoginClient(this@MainActivity, matrix.homeserver)
            handler =
                withContext(Dispatchers.IO) { client.startSsoLogin(MATRIX_SSO_REDIRECT, null) }
            pendingLogin = Triple(matrix, client, handler)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(handler.url())))
            client = null
            handler = null
          } catch (error: Throwable) {
            clearPendingLogin()
            toast(error.message ?: "Unable to start Matrix login")
          } finally {
            handler?.close()
            client?.close()
          }
        }
  }

  private fun handleMatrixRedirect(intent: Intent?) {
    val callbackUrl =
        intent
            ?.data
            ?.takeIf { it.scheme == "sms2email" && it.host == "matrix" && it.path == "/sso" }
            ?.toString() ?: return
    if (callbackUrl == handledCallback) return
    val pending = pendingLogin
    if (pending == null) {
      toast("Matrix login expired. Please sign in again.")
      return
    }
    handledCallback = callbackUrl
    pendingLogin = null
    loginJob = scope.launch { finishMatrixLogin(pending, callbackUrl) }
  }

  private suspend fun finishMatrixLogin(
      pending: Triple<MatrixPreference, Client, SsoHandler>,
      callbackUrl: String,
  ) {
    val (matrix, client, handler) = pending
    matrixLoading.update { it + matrix.id }
    try {
      val session =
          withContext(Dispatchers.IO) {
            handler.finish(callbackUrl)
            client.session()
          }
      forgetMatrixSession(matrix.id)
      var saved: MatrixPreference? = null
      updateMatrix(this, matrix.id) {
        it.copy(
                homeserver = session.homeserverUrl,
                user = session.userId,
                accessToken = session.accessToken,
                refreshToken = session.refreshToken.orEmpty(),
                roomId = "",
                deviceId = session.deviceId,
            )
            .also { updated -> saved = updated }
      }
      val loaded = loadMatrix(saved ?: error("Matrix preference disappeared"))
      matrixRooms.update { it + (matrix.id to loaded) }
      Toast.makeText(this, "Matrix connected. Select a room.", Toast.LENGTH_SHORT).show()
    } catch (error: Throwable) {
      toast(error.message ?: "Matrix browser login failed")
    } finally {
      handler.close()
      client.close()
      matrixLoading.update { it - matrix.id }
    }
  }

  private fun loadPersistedMatrixRooms() {
    scope.launch {
      val matrices =
          runCatching { getConfig(this@MainActivity).matrix }
              .getOrDefault(emptyList())
              .filter {
                it.homeserver.startsWith("https://") &&
                    it.user.isNotBlank() &&
                    it.accessToken.isNotBlank() &&
                    it.deviceId.isNotBlank()
              }
      matrices.forEach { matrix ->
        matrixLoading.update { it + matrix.id }
        try {
          val rooms = loadMatrix(matrix)
          matrixRooms.update { it + (matrix.id to rooms) }
        } catch (_: Throwable) {
          // Keep the sender visible; the UI shows no rooms available.
        } finally {
          matrixLoading.update { it - matrix.id }
        }
      }
    }
  }

  private suspend fun loadMatrix(matrix: MatrixPreference): List<MatrixRoomOption> {
    val session = getMatrixSession(this, matrix)
    attachVerificationDelegate(matrix.id, session)
    return loadJoinedRooms(session)
  }

  private fun verifyMatrix(matrix: MatrixPreference) {
    scope.launch {
      try {
        val session = getMatrixSession(this@MainActivity, matrix)
        attachVerificationDelegate(matrix.id, session)
        cancelPendingSasStart()
        activeController = session.verificationController
        verification.value =
            MatrixVerificationPrompt.Waiting(
                "Sending a verification request to your other Matrix device…")
        session.verificationController.requestDeviceVerification()
        verification.value =
            MatrixVerificationPrompt.Waiting(
                "Waiting for your other Matrix device to accept the request…")
      } catch (error: Throwable) {
        verification.value =
            MatrixVerificationPrompt.Failed(
                error.message ?: "Unable to request device verification.")
      }
    }
  }

  override fun onResume() {
    super.onResume()
    refreshCompanion()
  }

  private fun refreshCompanion() {
    notifyIfCompanionLost(this)
    associatedCompanionDevices(this)?.let { companionDevices.value = it }
  }

  private fun pairCompanion() =
      startCompanionPairing(
          this,
          launch = { companionChooserLauncher.launch(IntentSenderRequest.Builder(it).build()) },
          onAssociated = ::refreshCompanion,
          onFailure = ::toast,
      )

  private fun runVerification(block: suspend (SessionVerificationController) -> Unit) {
    val controller = activeController ?: return
    scope.launch {
      try {
        block(controller)
      } catch (error: Throwable) {
        verification.value =
            MatrixVerificationPrompt.Failed(error.message ?: "Device verification failed.")
      }
    }
  }

  private fun startSasAfterPeerGracePeriod(controller: SessionVerificationController) {
    cancelPendingSasStart()
    sasStartJob =
        scope.launch {
          delay(1_000)
          if (activeController !== controller) return@launch
          verification.value = MatrixVerificationPrompt.Waiting("Starting emoji comparison…")
          try {
            controller.startSasVerification()
          } catch (error: CancellationException) {
            throw error
          } catch (error: Throwable) {
            verification.value =
                MatrixVerificationPrompt.Failed(error.message ?: "Device verification failed.")
          }
        }
  }

  private fun cancelPendingSasStart() {
    sasStartJob?.cancel()
    sasStartJob = null
  }

  private fun attachVerificationDelegate(matrixId: String, session: MatrixSdkSession) {
    val controller = session.verificationController
    if (!attachedControllers.add(controller)) return
    controller.setDelegate(
        object : SessionVerificationControllerDelegate {
          override fun didReceiveVerificationRequest(details: SessionVerificationRequestDetails) {
            scope.launch {
              activeController = controller
              verification.value =
                  MatrixVerificationPrompt.Incoming(
                      details.senderProfile.userId,
                      details.deviceDisplayName ?: details.deviceId,
                      details.flowId,
                  )
            }
          }

          override fun didAcceptVerificationRequest() {
            scope.launch {
              activeController = controller
              startSasAfterPeerGracePeriod(controller)
            }
          }

          override fun didStartSasVerification() {
            scope.launch {
              cancelPendingSasStart()
              activeController = controller
              verification.value = MatrixVerificationPrompt.Waiting("Preparing the security code…")
            }
          }

          override fun didReceiveVerificationData(data: SessionVerificationData) {
            val prompt =
                when (data) {
                  is SessionVerificationData.Emojis ->
                      MatrixVerificationPrompt.Emojis(
                          data.emojis.map { it.symbol() to it.description() })
                  is SessionVerificationData.Decimals ->
                      MatrixVerificationPrompt.Decimals(data.values.map { it.toInt() })
                }
            data.destroy()
            scope.launch {
              activeController = controller
              verification.value = prompt
            }
          }

          override fun didFail() {
            scope.launch {
              cancelPendingSasStart()
              verification.value = MatrixVerificationPrompt.Failed("Device verification failed.")
            }
          }

          override fun didCancel() {
            scope.launch {
              cancelPendingSasStart()
              verification.value =
                  MatrixVerificationPrompt.Failed("The other device cancelled verification.")
            }
          }

          override fun didFinish() {
            scope.launch {
              markMatrixVerified(matrixId)
              verification.value = MatrixVerificationPrompt.Finished
            }
          }
        },
    )
  }

  private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

  private companion object {
    const val MATRIX_SSO_REDIRECT = "sms2email://matrix/sso"
  }
}
