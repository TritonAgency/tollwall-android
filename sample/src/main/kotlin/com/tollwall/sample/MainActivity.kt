package com.tollwall.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.tollwall.sdk.Tollwall
import com.tollwall.sdk.TollwallException
import kotlinx.coroutines.launch

/**
 * Two gated features and the customer's status. Each button registers a placement; the lambda is
 * the feature and runs when the customer may use it.
 */
class MainActivity : ComponentActivity() {

    private var addServerRuns by mutableIntStateOf(0)
    private var transferRuns by mutableIntStateOf(0)
    private var message by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val info by Tollwall.customerInfoFlow.collectAsState()
            val scope = rememberCoroutineScope()
            val isPro = info?.activeEntitlements?.contains("pro") == true
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.safeDrawingPadding().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("TollWall sample", style = MaterialTheme.typography.headlineSmall)
                        Text(if (isPro) "Status: Pro" else "Status: Free", Modifier.testTag("status"))

                        Button(
                            onClick = {
                                // Pretend two servers are saved already: the third one is paid.
                                Tollwall.register(this@MainActivity, "add_server", mapOf("server_count" to 2)) {
                                    addServerRuns++
                                }
                            },
                            modifier = Modifier.fillMaxWidth().testTag("add_server"),
                        ) { Text("Add a 3rd server") }
                        Text("add_server ran: $addServerRuns", Modifier.testTag("add_server_runs"))

                        Button(
                            onClick = {
                                val size = 6L * 1024 * 1024
                                Tollwall.register(
                                    this@MainActivity, "file_transfer",
                                    mapOf("size_bytes" to size, "direction" to "upload"),
                                ) { transferRuns++ }
                            },
                            modifier = Modifier.fillMaxWidth().testTag("file_transfer"),
                        ) { Text("Upload a 6 MB file") }
                        Text("file_transfer ran: $transferRuns", Modifier.testTag("file_transfer_runs"))

                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    message = try {
                                        val restored = Tollwall.restore()
                                        if (restored.activeEntitlements.isEmpty()) "Nothing to restore" else "Restored"
                                    } catch (e: TollwallException) {
                                        "Restore failed: ${e.code}"
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Restore purchases") }

                        OutlinedButton(
                            onClick = {
                                // A fresh, short-lived link each time; opened in a Custom Tab.
                                Tollwall.openManageSubscriptions(this@MainActivity) { error ->
                                    message = "Manage subscription failed: ${error.code}"
                                }
                            },
                            modifier = Modifier.fillMaxWidth().testTag("manage"),
                        ) { Text("Manage subscription") }

                        OutlinedButton(
                            onClick = {
                                Tollwall.reset()
                                message = "Signed out: new anonymous customer"
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Reset customer") }

                        Text(message)
                    }
                }
            }
        }
    }
}
