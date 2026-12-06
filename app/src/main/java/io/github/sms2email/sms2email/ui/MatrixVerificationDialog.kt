package io.github.sms2email.sms2email.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

sealed interface MatrixVerificationPrompt {
  data class Incoming(val userId: String, val device: String, val flowId: String) :
      MatrixVerificationPrompt

  data class Waiting(val message: String) : MatrixVerificationPrompt

  data class Emojis(val emojis: List<Pair<String, String>>) : MatrixVerificationPrompt

  data class Decimals(val values: List<Int>) : MatrixVerificationPrompt

  data object Finished : MatrixVerificationPrompt

  data class Failed(val message: String) : MatrixVerificationPrompt
}

@Composable
fun MatrixVerificationDialog(
    prompt: MatrixVerificationPrompt,
    onAccept: () -> Unit,
    onConfirm: () -> Unit,
    onMismatch: () -> Unit,
    onCancel: () -> Unit,
    onDone: () -> Unit,
) {
  if (prompt is MatrixVerificationPrompt.Finished) {
    var seconds by remember(prompt) { mutableIntStateOf(5) }
    LaunchedEffect(prompt) {
      repeat(5) {
        delay(1_000)
        seconds--
      }
      onDone()
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Verification completed") },
        confirmButton = { Button(onClick = onDone) { Text("OK (${seconds}s)") } },
    )
    return
  }

  AlertDialog(
      onDismissRequest = {
        if (prompt is MatrixVerificationPrompt.Failed) onDone() else onCancel()
      },
      title = {
        Text(
            when (prompt) {
              is MatrixVerificationPrompt.Incoming -> "Verify this device"
              is MatrixVerificationPrompt.Emojis,
              is MatrixVerificationPrompt.Decimals -> "Compare security codes"
              is MatrixVerificationPrompt.Failed -> "Verification ended"
              is MatrixVerificationPrompt.Waiting -> "Waiting for verification"
            },
        )
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          when (prompt) {
            is MatrixVerificationPrompt.Incoming ->
                Text(
                    "${prompt.userId} wants to verify ${prompt.device}. Accept only if you started this on your other device.")
            is MatrixVerificationPrompt.Emojis -> {
              Text("Compare these seven emoji, in order, with the other device.")
              prompt.emojis.forEachIndexed { index, (symbol, description) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                  Text(symbol, fontSize = 28.sp)
                  Text("${index + 1}. $description", modifier = Modifier.padding(top = 6.dp))
                }
              }
            }
            is MatrixVerificationPrompt.Decimals -> {
              Text("Compare this code with the other device:")
              Text(prompt.values.joinToString(" - "), fontSize = 24.sp)
            }
            is MatrixVerificationPrompt.Failed -> Text(prompt.message)
            is MatrixVerificationPrompt.Waiting -> Text(prompt.message)
          }
        }
      },
      confirmButton = {
        when (prompt) {
          is MatrixVerificationPrompt.Incoming -> Button(onClick = onAccept) { Text("Accept") }
          is MatrixVerificationPrompt.Emojis,
          is MatrixVerificationPrompt.Decimals -> Button(onClick = onConfirm) { Text("They match") }
          is MatrixVerificationPrompt.Failed -> Button(onClick = onDone) { Text("Done") }
          is MatrixVerificationPrompt.Waiting -> TextButton(onClick = onCancel) { Text("Cancel") }
        }
      },
      dismissButton = {
        when (prompt) {
          is MatrixVerificationPrompt.Incoming -> TextButton(onClick = onCancel) { Text("Reject") }
          is MatrixVerificationPrompt.Emojis,
          is MatrixVerificationPrompt.Decimals ->
              TextButton(onClick = onMismatch) { Text("They differ") }
          else -> Unit
        }
      },
  )
}
