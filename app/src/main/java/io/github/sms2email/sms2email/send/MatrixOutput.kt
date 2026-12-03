package io.github.sms2email.sms2email.send

import android.content.Context
import io.github.sms2email.sms2email.preferences.MatrixPreference
import io.github.sms2email.sms2email.preferences.MatrixRoomOption
import io.github.sms2email.sms2email.preferences.getConfig
import io.github.sms2email.sms2email.preferences.updateMatrix
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientSessionDelegate
import org.matrix.rustcomponents.sdk.LogLevel
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SessionVerificationController
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import org.matrix.rustcomponents.sdk.SyncListenerV2
import org.matrix.rustcomponents.sdk.SyncResponseV2
import org.matrix.rustcomponents.sdk.SyncSettingsV2
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.TracingConfiguration
import org.matrix.rustcomponents.sdk.VerificationState
import org.matrix.rustcomponents.sdk.VerificationStateListener
import org.matrix.rustcomponents.sdk.initPlatform
import org.matrix.rustcomponents.sdk.messageEventContentFromMarkdown
import org.matrix.rustsdk.Android

class MatrixSdkSession(
    val client: Client,
    val syncTask: TaskHandle,
    val verificationController: SessionVerificationController,
    val verificationStateTask: TaskHandle,
)

private val matrixInitialized = AtomicBoolean(false)
private val sessionLock = Mutex()
private val sessions = ConcurrentHashMap<String, MatrixSdkSession>()
private val _verifiedMatrixIds = MutableStateFlow<Set<String>>(emptySet())
val verifiedMatrixIds: StateFlow<Set<String>> = _verifiedMatrixIds

private fun ensureMatrixInit(context: Context) {
  if (!matrixInitialized.compareAndSet(false, true)) return
  try {
    Android.init(context.applicationContext)
    initPlatform(
        TracingConfiguration(LogLevel.WARN, emptyList(), emptyList(), true, null, null),
        false,
    )
  } catch (error: Throwable) {
    matrixInitialized.set(false)
    throw error
  }
}

fun markMatrixVerified(matrixId: String) {
  _verifiedMatrixIds.update { it + matrixId }
}

suspend fun newMatrixLoginClient(context: Context, homeserver: String): Client =
    withContext(Dispatchers.IO) {
      ensureMatrixInit(context)
      ClientBuilder().serverNameOrHomeserverUrl(homeserver).build()
    }

suspend fun forgetMatrixSession(matrixId: String) {
  _verifiedMatrixIds.update { it - matrixId }
  val session = sessionLock.withLock { sessions.remove(matrixId) } ?: return
  session.verificationController.setDelegate(null)
  runCatching { session.verificationStateTask.cancel() }
  runCatching { session.syncTask.cancel() }
  session.verificationStateTask.close()
  session.syncTask.close()
  session.verificationController.close()
  session.client.close()
}

suspend fun getMatrixSession(context: Context, matrix: MatrixPreference): MatrixSdkSession =
    withContext(Dispatchers.IO) {
      sessionLock.withLock {
        sessions[matrix.id]?.let {
          return@withLock it
        }
        val appContext = context.applicationContext
        ensureMatrixInit(appContext)
        val client =
            ClientBuilder()
                .serverNameOrHomeserverUrl(matrix.homeserver)
                .sessionPaths(
                    storePath(appContext, matrix, "data"),
                    storePath(appContext, matrix, "cache"),
                )
                .setSessionDelegate(sessionDelegate(appContext, matrix))
                .build()
        try {
          client.restoreSession(matrix.toSession(client.homeserver()))
          client.syncOnceV2(SyncSettingsV2())
          val verificationController = client.getSessionVerificationController()
          val stateTask =
              client.encryption().use { encryption ->
                encryption.verificationStateListener(
                    object : VerificationStateListener {
                      override fun onUpdate(status: VerificationState) {
                        _verifiedMatrixIds.update { current ->
                          when (status) {
                            VerificationState.VERIFIED -> current + matrix.id
                            VerificationState.UNVERIFIED -> current - matrix.id
                            VerificationState.UNKNOWN -> current
                          }
                        }
                      }
                    },
                )
              }
          val syncTask =
              client.syncV2(
                  SyncSettingsV2(),
                  object : SyncListenerV2 {
                    override fun onUpdate(response: SyncResponseV2) = Unit
                  },
              )
          MatrixSdkSession(client, syncTask, verificationController, stateTask).also {
            sessions[matrix.id] = it
          }
        } catch (error: Throwable) {
          client.close()
          throw error
        }
      }
    }

suspend fun loadJoinedRooms(session: MatrixSdkSession): List<MatrixRoomOption> =
    withContext(Dispatchers.IO) {
      withTimeout(30_000) {
        while (true) {
          val rooms = session.client.rooms()
          val options =
              try {
                rooms.mapNotNull { room ->
                  if (room.membership() != Membership.JOINED) return@mapNotNull null
                  val name = room.displayName().orEmpty()
                  MatrixRoomOption(
                      id = room.id(),
                      name = name.ifBlank { room.canonicalAlias().orEmpty().ifBlank { room.id() } },
                  )
                }
              } finally {
                rooms.forEach { it.close() }
              }
          if (options.isNotEmpty()) return@withTimeout options
          delay(500)
        }
        emptyList()
      }
    }

suspend fun sendMatrix(context: Context, event: SmsEvent, matrix: MatrixPreference) {
  val session = getMatrixSession(context, matrix)
  withContext(Dispatchers.IO) {
    val room =
        withTimeout(30_000) {
          while (true) {
            session.client.getRoom(matrix.roomId)?.let {
              return@withTimeout it
            }
            delay(500)
          }
          error("Unreachable")
        }
    room.use {
      it.timeline()
          .send(messageEventContentFromMarkdown("SMS from ${event.sender}:\n${event.body}"))
    }
  }
}

private fun MatrixPreference.toSession(homeserverUrl: String) =
    Session(
        accessToken = accessToken,
        refreshToken = refreshToken.ifBlank { null },
        userId = user,
        deviceId = deviceId,
        homeserverUrl = homeserverUrl,
        oauthData = null,
        slidingSyncVersion = SlidingSyncVersion.NONE,
    )

private fun storePath(context: Context, matrix: MatrixPreference, kind: String): String {
  val key = "${matrix.id}|${matrix.homeserver}|${matrix.user}|${matrix.deviceId}"
  val hash =
      MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") {
        "%02x".format(it)
      }
  return File(File(context.filesDir, "matrix-rust/$hash"), kind).apply { mkdirs() }.absolutePath
}

private fun sessionDelegate(context: Context, matrix: MatrixPreference) =
    object : ClientSessionDelegate {
      override fun retrieveSessionFromKeychain(userId: String): Session =
          runBlocking(Dispatchers.IO) {
            val stored =
                getConfig(context).matrix.firstOrNull { it.id == matrix.id && it.user == userId }
                    ?: matrix.takeIf { it.user == userId }
                    ?: error("No stored Matrix session for $userId")
            stored.toSession(stored.homeserver)
          }

      override fun saveSessionInKeychain(session: Session) {
        runBlocking(Dispatchers.IO) {
          updateMatrix(context, matrix.id) {
            it.copy(
                homeserver = session.homeserverUrl,
                user = session.userId,
                accessToken = session.accessToken,
                refreshToken = session.refreshToken.orEmpty(),
                deviceId = session.deviceId,
            )
          }
        }
      }
    }
