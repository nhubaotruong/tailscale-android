// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.tailscale.ipn.ui.theme.AppTheme
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** Shows every tailmix profile at once: a chip row to pick one, one list for its detail. */
class TailmixActivity : ComponentActivity() {
  private val vpnPermission =
      registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) startTunnelService()
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent {
      AppTheme {
        TailmixScreen(
            onStart = ::startTunnel,
            onToggle = { name, enabled -> Tailmix.setEnabled(name, enabled) },
        )
      }
    }
  }

  private fun startTunnel() {
    val prepare = VpnService.prepare(this)
    if (prepare != null) {
      vpnPermission.launch(prepare)
    } else {
      startTunnelService()
    }
  }

  private fun startTunnelService() {
    val intent = Intent(this, TailmixVpnService::class.java).setAction(TailmixVpnService.ACTION_START)
    ContextCompat.startForegroundService(this, intent)
  }
}

@Composable
private fun TailmixScreen(onStart: () -> Unit, onToggle: (String, Boolean) -> Unit) {
  var status by remember { mutableStateOf<JSONObject?>(null) }
  var selected by remember { mutableStateOf<String?>(null) }

  LaunchedEffect(Unit) {
    while (true) {
      status = Tailmix.status()
      delay(1000)
    }
  }

  val profiles = status?.profiles().orEmpty()
  // Until the user picks a chip, show the first profile.
  val current = profiles.firstOrNull { it.name() == selected } ?: profiles.firstOrNull()

  Scaffold { padding ->
    Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
      Text(
          text = if (Tailmix.running()) "tailmix running" else "tailmix stopped",
          style = MaterialTheme.typography.titleLarge,
      )
      if (!Tailmix.running()) {
        Button(onClick = onStart, modifier = Modifier.padding(vertical = 8.dp)) { Text("Start") }
        return@Column
      }
      if (profiles.isEmpty()) {
        Text("No profiles yet.", modifier = Modifier.padding(vertical = 8.dp))
        return@Column
      }
      Row(
          modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        profiles.forEach { profile ->
          FilterChip(
              selected = profile.name() == current?.name(),
              onClick = { selected = profile.name() },
              label = { Text("${profile.name()} · ${profile.string("runtimeState")}") },
          )
        }
      }
      LazyColumn(
          modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        if (current != null) {
          items(current.details()) { (label, value) ->
            Card {
              Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, style = MaterialTheme.typography.labelMedium)
                Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
              }
            }
          }
        }
      }
      current?.let { profile ->
        val enabled = profile.optBoolean("enabled")
        Button(
            onClick = { onToggle(profile.name(), !enabled) },
            modifier = Modifier.padding(top = 8.dp),
        ) {
          Text(if (enabled) "Disable ${profile.name()}" else "Enable ${profile.name()}")
        }
      }
    }
  }
}

private fun JSONObject.profiles(): List<JSONObject> {
  val array: JSONArray = optJSONArray("profiles") ?: return emptyList()
  return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
}

private fun JSONObject.string(key: String): String = optString(key).ifEmpty { "-" }

private fun JSONObject.name(): String = string("name")

private fun JSONObject.details(): List<Pair<String, String>> {
  val ips = optJSONArray("selfIps")?.let { array ->
    (0 until array.length()).joinToString(", ") { array.optString(it) }
  } ?: "-"
  return buildList {
    add("kind" to string("kind"))
    add("state" to string("runtimeState"))
    add("addresses" to ips)
    add("peers" to optInt("peerCount").toString())
    add("default route" to optBoolean("defaultRoute").toString())
    optString("magicDnsSuffix").takeIf { it.isNotEmpty() }?.let { add("magic dns" to it) }
    optString("lastError").takeIf { it.isNotEmpty() }?.let { add("error" to it) }
  }
}
