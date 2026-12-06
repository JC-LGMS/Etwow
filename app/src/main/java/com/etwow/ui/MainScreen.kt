// SPDX-FileCopyrightText: 2026 Jean-Cyril Poiraud <jclgms@gmail.com>
// SPDX-License-Identifier: AGPL-3.0-only
package com.etwow.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.etwow.BuildConfig
import com.etwow.R
import com.etwow.data.Connection
import com.etwow.data.ScooterBus
import com.etwow.data.Settings
import com.etwow.protocol.SpeedModes
import com.etwow.service.ScooterService

private enum class Page { Main, Settings, Info }

/** Modes de conduite du nouveau protocole (opcode 09, actions 0..3). */
private val DRIVE_MODES = listOf("WALK", "ECO", "DRIVE", "SPORT")

@Composable
fun MainScreen() {
    var page by rememberSaveable { mutableStateOf(Page.Main) }
    var showChangelog by remember { mutableStateOf(false) }

    // Le retour système ramène à la page principale au lieu de quitter.
    BackHandler(enabled = page != Page.Main) { page = Page.Main }

    when (page) {
        Page.Main -> MainPage(
            onSettings = { page = Page.Settings },
            onInfo = { page = Page.Info },
            onVersion = { showChangelog = true },
        )

        Page.Settings -> SettingsPage(onBack = { page = Page.Main })
        Page.Info -> InfoPage(onBack = { page = Page.Main })
    }

    if (showChangelog) {
        ChangelogDialog(onDismiss = { showChangelog = false })
    }
}

@Composable
private fun MainPage(onSettings: () -> Unit, onInfo: () -> Unit, onVersion: () -> Unit) {
    val context = LocalContext.current
    val state by ScooterBus.state.collectAsState()
    val settings = remember { Settings(context) }
    var autoLight by remember { mutableStateOf(settings.autoLight) }
    var confirmLock by remember { mutableStateOf(false) }
    val connected = state.connection == Connection.Connected
    val moving = state.speedKmh?.let { it > 0.0 } == true

    Screen {
        Header(version = "v${BuildConfig.VERSION_NAME}", onVersion = onVersion)

        CardBox {
            Text(
                buildString {
                    append(
                        when (state.connection) {
                            Connection.Connected -> "Connecté · ${state.deviceName ?: "trottinette"}"
                            Connection.Connecting -> "Connexion…"
                            Connection.Idle -> "Inactif"
                            Connection.Offline -> "Hors ligne"
                        },
                    )
                    if (state.simulator) append(" · simulateur")
                },
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            )
            state.pending?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { ScooterService.send(context, ScooterService.ACTION_RECONNECT) }) {
                    Text(if (connected) "Reconnecter" else "Connecter")
                }
                OutlinedButton(onClick = { ScooterService.send(context, ScooterService.ACTION_STOP) }) {
                    Text("Déconnecter")
                }
            }
            if (!bluetoothAllowed(context)) {
                Text(
                    "Autorisation Bluetooth manquante : accorde-la dans les réglages du téléphone " +
                        "pour lancer la connexion.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                )
            }
        }

        CardBox {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                    Text(
                        state.speedKmh?.let { "%.0f".format(it) } ?: "—",
                        fontSize = 56.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("km/h", modifier = Modifier.padding(bottom = 12.dp))
                }
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Metric("Batterie", state.batteryPercent?.let { "$it %" } ?: "—")
                    Metric("Trip", state.tripKm?.let { "%.1f km".format(it) } ?: "—")
                    Metric("Odomètre", state.odoKm?.let { "%.1f km".format(it) } ?: "—")
                }
            }
        }

        CardBox {
            val locked = state.locked == true
            val lightOn = state.lightOn == true
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CommandToggle(
                    "Verrou",
                    active = locked,
                    enabled = connected,
                    modifier = Modifier.weight(1f),
                ) {
                    when {
                        locked -> ScooterService.send(context, ScooterService.ACTION_UNLOCK)
                        moving -> confirmLock = true
                        else -> ScooterService.send(context, ScooterService.ACTION_LOCK)
                    }
                }
                CommandToggle(
                    "Phare",
                    active = lightOn,
                    enabled = connected,
                    modifier = Modifier.weight(1f),
                ) {
                    ScooterService.send(
                        context,
                        if (lightOn) ScooterService.ACTION_LIGHT_OFF else ScooterService.ACTION_LIGHT_ON,
                    )
                }
                OutlinedButton(
                    onClick = { ScooterService.send(context, ScooterService.ACTION_HORN) },
                    enabled = connected,
                    modifier = Modifier.weight(1f),
                ) { Text("Klaxon") }
            }
            if (connected && moving && !locked) {
                Text(
                    "Verrouillage en roulant : la trottinette peut s'arrêter brutalement.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Zero start")
                    Text(
                        "Démarrer au pied pour que la trottinette accélère",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.zeroStart == true,
                    enabled = connected,
                    onCheckedChange = {
                        ScooterService.send(context, ScooterService.ACTION_ZERO_START, on = it)
                    },
                )
            }

            // Uniquement si la machine transmet réellement un mode de conduite (nouveau protocole).
            if (state.driveMode != null) {
                val driveLabel = DRIVE_MODES.getOrNull(state.driveMode!!) ?: "—"
                Text("Mode de conduite : $driveLabel")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DRIVE_MODES.forEachIndexed { index, label ->
                        val selected = state.driveMode == index
                        OutlinedButton(
                            onClick = { ScooterService.send(context, ScooterService.ACTION_DRIVE_MODE, mode = index) },
                            enabled = connected,
                            colors = if (selected) {
                                ButtonDefaults.buttonColors()
                            } else {
                                ButtonDefaults.outlinedButtonColors()
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(label, fontSize = 10.sp, maxLines = 1) }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Phare automatique")
                    Text(
                        state.solarSummary ?: "—",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                    )
                }
                Switch(
                    checked = autoLight,
                    onCheckedChange = {
                        autoLight = it
                        // Le service lit le réglage à chaque trame : pas besoin de le démarrer ici
                        // (sinon le commutateur reconnectait malgré « Connexion automatique » off).
                        settings.autoLight = it
                    },
                )
            }

            Text("Limite de vitesse : ${state.mode?.let { SpeedModes.label(it) } ?: "—"}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SpeedModes.all.sortedBy { SpeedModes.kmh(it) }.forEach { mode ->
                    val selected = state.mode == mode
                    val colors = if (selected) {
                        ButtonDefaults.buttonColors()
                    } else {
                        ButtonDefaults.outlinedButtonColors()
                    }
                    OutlinedButton(
                        onClick = { ScooterService.send(context, ScooterService.ACTION_SET_MODE, mode) },
                        enabled = connected,
                        colors = colors,
                    ) { Text(SpeedModes.kmh(mode)?.toString() ?: "?") }
                }
            }
        }

        NavRow("Réglages", onSettings)
        NavRow("Informations techniques", onInfo)
    }

    if (confirmLock) {
        AlertDialog(
            onDismissRequest = { confirmLock = false },
            title = { Text("Verrouiller en roulant ?") },
            text = { Text("La trottinette peut s'arrêter brutalement. Continuer ?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLock = false
                    ScooterService.send(context, ScooterService.ACTION_LOCK)
                }) { Text("Verrouiller") }
            },
            dismissButton = {
                TextButton(onClick = { confirmLock = false }) { Text("Annuler") }
            },
        )
    }
}

@Composable
private fun SettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    var autoConnect by remember { mutableStateOf(settings.autoConnect) }
    var simulator by remember { mutableStateOf(settings.simulator) }
    var simulatorNew by remember { mutableStateOf(settings.simulatorNew) }
    var confirmReset by remember { mutableStateOf(false) }

    Screen {
        SubHeader("Réglages", onBack)
        CardBox {
            ToggleRow("Connexion automatique", autoConnect) {
                autoConnect = it
                settings.autoConnect = it
                // Désactivé : le service doit s'arrêter, sinon il continue à se reconnecter.
                ScooterService.send(
                    context,
                    if (it) ScooterService.ACTION_START else ScooterService.ACTION_STOP,
                )
            }
            ToggleRow("Mode simulateur", simulator) {
                simulator = it
                settings.simulator = it
                ScooterService.send(context, ScooterService.ACTION_RECONNECT)
            }
            ToggleRow("Simulateur, nouveau protocole", simulatorNew) {
                simulatorNew = it
                settings.simulatorNew = it
                ScooterService.send(context, ScooterService.ACTION_RECONNECT)
            }
            Text(
                "Le trip est remis à zéro sur la trottinette : action irréversible.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = { confirmReset = true }) { Text("Réinitialiser le trip") }
        }
        Text(
            "Développé par Jean-Cyril Poiraud avec OpenCode et Deepseek v4.1 Flash 1017",
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Réinitialiser le trip ?") },
            text = { Text("La trottinette remet son compteur de trajet à zéro. Reporter la valeur n'est pas possible.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    ScooterService.send(context, ScooterService.ACTION_RESET_TRIP)
                }) { Text("Réinitialiser") }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("Annuler") }
            },
        )
    }
}

@Composable
private fun InfoPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val state by ScooterBus.state.collectAsState()
    val logs by ScooterBus.logs.collectAsState()

    Screen {
        SubHeader("Informations techniques", onBack)
        CardBox {
            InfoLine("Nom", state.deviceName ?: "—")
            InfoLine("Statut", state.statusByte?.let { "0x%02X".format(it) } ?: "—")
            InfoLine("Mode", state.mode?.let { SpeedModes.label(it) } ?: "—")
            InfoLine("Verrou", yesNo(state.locked))
            InfoLine("Phare", yesNo(state.lightOn))
            InfoLine("Adresse", state.deviceAddress ?: "—")
            // Permet de comparer avec l'afficheur de la trottinette quand un décodage est faux.
            // Sur le nouveau protocole ces types n'existent pas : la ligne reste absente.
            listOf("Trame batterie" to 2, "Trame distance" to 4, "Trame type 5" to 5).forEach { (label, type) ->
                val frame = lastFrame(logs, type)
                if (frame != "—") InfoLine(label, frame)
            }
        }
        CardBox {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Trames (${logs.size})", fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { copyLogs(context, logs) }) { Text("Copier") }
            }
            val framesScroll = rememberScrollState()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(320.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)),
            ) {
                Text(
                    if (logs.isEmpty()) "Aucune trame." else logs.joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(framesScroll)
                        .padding(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 14.dp),
                )
                ScrollIndicator(
                    framesScroll,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun Screen(content: @Composable () -> Unit) {
    // Sans Surface au-dessus, LocalContentColor resterait noir : les titres hors carte seraient illisibles.
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun Header(version: String, onVersion: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.ic_launcher),
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp)),
            )
            Spacer(Modifier.width(12.dp))
            Text("Etwow", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            version,
            color = MaterialTheme.colorScheme.primary,
            fontSize = 15.sp,
            modifier = Modifier
                .clickable(onClick = onVersion)
                .padding(8.dp),
        )
    }
}

@Composable
private fun SubHeader(title: String, onBack: () -> Unit) {
    Column {
        Text(
            "← Retour",
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable(onClick = onBack)
                .padding(vertical = 6.dp),
        )
        Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    }
}

/** Carte sans titre, pour les blocs qui n'en ont pas besoin. */
@Composable
private fun CardBox(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            content()
        }
    }
}

/** Action à deux états : fond plein quand l'état est actif, contour sinon. */
@Composable
private fun CommandToggle(
    label: String,
    active: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    if (active) {
        Button(onClick = onClick, enabled = enabled, modifier = modifier) { Text(label) }
    } else {
        OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier) { Text(label) }
    }
}

@Composable
private fun NavRow(title: String, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 18.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(title, fontSize = 16.sp)
            Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Deux colonnes de largeur fixe : valeurs alignées à droite, libellés alignés à gauche.
        Text(
            value,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.width(104.dp),
        )
        Text(
            label,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.width(104.dp),
        )
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun ChangelogDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer") } },
        title = { Text("Journal des modifications") },
        text = {
            val scroll = rememberScrollState()
            Box(modifier = Modifier.heightIn(max = 360.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scroll)
                        .padding(end = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CHANGELOG.forEach { entry ->
                        Text("v${entry.version} — ${entry.date}", fontWeight = FontWeight.SemiBold)
                        entry.items.forEach { item -> Text("• $item", fontSize = 13.sp) }
                    }
                }
                ScrollIndicator(
                    scroll,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight(),
                )
            }
        },
    )
}

/**
 * Indicateur de position vertical (Compose Android n'en fournit pas) : barre fine dont la
 * hauteur et la position suivent le défilement, et qu'on peut glisser pour défiler.
 */
@Composable
private fun ScrollIndicator(state: ScrollState, modifier: Modifier = Modifier) {
    if (state.maxValue <= 0) return
    BoxWithConstraints(modifier.width(16.dp)) {
        val density = LocalDensity.current
        val viewport = constraints.maxHeight.toFloat()
        val content = viewport + state.maxValue
        val thumb = (viewport * viewport / content)
            .coerceAtLeast(with(density) { 24.dp.toPx() })
            .coerceAtMost(viewport)
        val scrollable = viewport - thumb
        val offset = state.value.toFloat() / state.maxValue * scrollable
        // Le pouce ne parcourt que `scrollable` px : un px de doigt vaut maxValue / scrollable px de contenu.
        val ratio = if (scrollable > 0f) state.maxValue / scrollable else 1f
        // Toute la colonne est saisissable (16 dp), pas seulement le pouce de 4 dp.
        Box(
            Modifier
                .fillMaxSize()
                .draggable(
                    orientation = Orientation.Vertical,
                    state = rememberDraggableState { state.dispatchRawDelta(it * ratio) },
                ),
        )
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(0, offset.toInt()) }
                .fillMaxWidth()
                .height(with(density) { thumb.toDp() }),
        ) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(4.dp)
                    .background(
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                        RoundedCornerShape(2.dp),
                    ),
            )
        }
    }
}

private fun copyLogs(context: Context, logs: List<String>) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("Etwow", logs.joinToString("\n")))
}

/** Avant Android 12, le Bluetooth ne demande aucune permission d'exécution. */
private fun bluetoothAllowed(context: Context): Boolean =
    Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED

/** Dernière trame reçue de ce type, telle quelle : « ← 04 00 12 ». */
private fun lastFrame(logs: List<String>, type: Int): String =
    logs.lastOrNull { it.contains("← 0$type ") } ?: "—"

private fun yesNo(value: Boolean?): String = when (value) {
    true -> "oui"
    false -> "non"
    null -> "—"
}
