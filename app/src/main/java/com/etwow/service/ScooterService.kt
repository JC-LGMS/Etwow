// SPDX-FileCopyrightText: 2026 Jean-Cyril Poiraud <jclgms@gmail.com>
// SPDX-License-Identifier: AGPL-3.0-only
package com.etwow.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.etwow.MainActivity
import com.etwow.R
import com.etwow.ble.BleScooterTransport
import com.etwow.ble.ScooterTransport
import com.etwow.ble.SimulatedScooterTransport
import com.etwow.data.Connection
import com.etwow.data.ScooterBus
import com.etwow.data.ScooterSnapshot
import com.etwow.data.Settings
import com.etwow.data.TripMeter
import com.etwow.protocol.EtwowProtocol
import com.etwow.protocol.SpeedModes
import com.etwow.protocol.hex
import com.etwow.solar.AutoLight
import com.etwow.solar.SolarTimes
import com.etwow.widget.SpeedLimitWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Service de premier plan : propriétaire unique de la connexion, du phare automatique et des
 * actions du widget. L'UI et le widget ne parlent jamais au BLE directement.
 */
class ScooterService : Service(), ScooterTransport.Listener {

    companion object {
        private const val CHANNEL_ID = "scooter_v2"
        private const val NOTIFICATION_ID = 1

        const val ACTION_START = "com.etwow.action.START"
        const val ACTION_STOP = "com.etwow.action.STOP"
        const val ACTION_RECONNECT = "com.etwow.action.RECONNECT"
        const val ACTION_LOCK = "com.etwow.action.LOCK"
        const val ACTION_UNLOCK = "com.etwow.action.UNLOCK"
        const val ACTION_LIGHT_ON = "com.etwow.action.LIGHT_ON"
        const val ACTION_LIGHT_OFF = "com.etwow.action.LIGHT_OFF"
        const val ACTION_SET_MODE = "com.etwow.action.SET_MODE"
        const val ACTION_SET_25 = "com.etwow.action.SET_25"
        const val ACTION_ZERO_START = "com.etwow.action.ZERO_START"
        const val ACTION_HORN = "com.etwow.action.HORN"
        const val ACTION_RESET_TRIP = "com.etwow.action.RESET_TRIP"
        const val ACTION_DRIVE_MODE = "com.etwow.action.DRIVE_MODE"
        const val EXTRA_MODE = "mode"
        const val EXTRA_ON = "on"

        fun start(context: Context) = send(context, ACTION_START)

        fun send(context: Context, action: String, mode: Int? = null, on: Boolean? = null) {
            val intent = Intent(context, ScooterService::class.java).setAction(action)
            if (mode != null) intent.putExtra(EXTRA_MODE, mode)
            if (on != null) intent.putExtra(EXTRA_ON, on)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private lateinit var settings: Settings
    private var transport: ScooterTransport? = null
    private var pending: Pending? = null
    private var pendingJob: Job? = null
    private var notificationKey = ""
    private var widgetKey = ""
    private var foregroundBlocked = false

    // Override manuel du phare : suspendu jusqu'à la prochaine transition calculée.
    private var lightOverride = false
    private var lightOverrideDesired = false

    // Trip : la trottinette ne le transmet pas ; on cumule les écarts d'odomètre, comme l'app
    // officielle. lastOdoKm repart à zéro à chaque connexion pour ne pas compter le trajet hors ligne.
    private var lastOdoKm: Double? = null

    // Trip en mémoire : écrit en préférences à la déconnexion et au plus une fois par minute.
    private var savedTripKm = 0.0
    private var tripPersistedAt = 0L

    // Position : rafraîchie au plus une fois par minute, sinon mémorisée.
    private var positionAt = 0L

    // Nouveau protocole (trames de 20 octets) : décidé par le nom de l'appareil, ou dès la
    // première trame reçue qui en porte la signature.
    private var newProtocol = false

    // Appui sur le widget hors ligne : envoyer 25 km/h dès que la connexion aboutit.
    private var pending25 = false

    private data class Pending(val label: String, val matches: (ScooterSnapshot) -> Boolean)

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        savedTripKm = settings.savedTripKm
        createChannel()
        if (!startForegroundNotification()) {
            // Sans BLUETOOTH_CONNECT/SCAN accordé, un FGS connectedDevice tue le processus :
            // on s'arrête proprement et l'UI invite à autoriser.
            foregroundBlocked = true
            stopSelf()
            return
        }
        ScooterBus.update {
            it.copy(simulator = settings.simulator)
        }
        scope.launch {
            while (isActive) {
                applyAutoLight()
                delay(60_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (foregroundBlocked) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP -> {
                stopTransport()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RECONNECT -> restart()

            ACTION_LOCK -> lock()
            ACTION_UNLOCK -> command(unlockFrame(), "déverrouillage") { it.locked == false }

            ACTION_LIGHT_ON -> manualLight(on = true)
            ACTION_LIGHT_OFF -> manualLight(on = false)

            ACTION_SET_MODE -> {
                val mode = intent.getIntExtra(EXTRA_MODE, -1)
                if (mode in SpeedModes.all) setMode(mode)
            }

            ACTION_SET_25 -> set25()

            ACTION_ZERO_START -> {
                val on = intent.getBooleanExtra(EXTRA_ON, true)
                command(zeroStartFrame(on), "zero start") { it.zeroStart == on }
            }

            ACTION_HORN -> writeOnly(hornFrame(), "klaxon")

            ACTION_RESET_TRIP -> resetTrip()

            ACTION_DRIVE_MODE -> {
                val mode = intent.getIntExtra(EXTRA_MODE, -1)
                if (mode in 0..3) driveMode(mode)
            }

            else -> if (transport == null) restart()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        persistTrip()
        stopTransport()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // --- liaison -------------------------------------------------------------------------

    private fun restart() {
        stopTransport()
        val simulated = settings.simulator
        ScooterBus.update {
            it.copy(
                simulator = simulated,
                connection = Connection.Connecting,
            )
        }
        ScooterBus.log(if (simulated) "mode simulateur" else "mode Bluetooth")
        setNewProtocol(simulated && settings.simulatorNew)
        transport = if (simulated) {
            SimulatedScooterTransport(this, settings.simulatorNew)
        } else {
            BleScooterTransport(applicationContext, this)
        }.also { it.start() }
        render()
    }

    private fun stopTransport() {
        transport?.stop()
        transport = null
        pending = null
        clearTelemetry()
        ScooterBus.update { it.copy(connection = Connection.Idle) }
        render()
    }

    /** Efface les valeurs de la trottinette précédente (le trip persisté reste). */
    private fun clearTelemetry() {
        ScooterBus.update {
            it.copy(
                speedKmh = null,
                batteryPercent = null,
                tripKm = null,
                odoKm = null,
                statusByte = null,
                locked = null,
                lightOn = null,
                zeroStart = null,
                driveMode = null,
                pending = null,
            )
        }
    }

    // Les callbacks BLE arrivent sur un thread Binder : tout le service reste sur le principal.
    override fun onConnection(state: Connection, name: String?, address: String?) {
        scope.launch { handleConnection(state, name, address) }
    }

    private fun handleConnection(state: Connection, name: String?, address: String?) {
        if (state != Connection.Connected) {
            // Valeurs de la trottinette précédente : les effacer, sinon l'UI les présente comme
            // actuelles alors que la liaison est perdue. Le trip persisté reste.
            lastOdoKm = null
            persistTrip()
            pending = null
            pendingJob?.cancel()
            clearTelemetry()
        }
        if (state == Connection.Connected && name != null) {
            setNewProtocol(EtwowProtocol.NEW_PROTOCOL_NAMES.any { name.startsWith(it) })
        }
        ScooterBus.update {
            it.copy(
                connection = state,
                deviceName = name ?: it.deviceName,
                deviceAddress = address ?: it.deviceAddress,
            )
        }
        render()
        if (state == Connection.Connected) {
            applyAutoLight()
            // Un appui sur le widget hors ligne doit aboutir à 25 km/h dès la connexion.
            if (pending25) {
                pending25 = false
                set25()
            }
        }
    }

    override fun onNotification(bytes: ByteArray) {
        scope.launch { handleNotification(bytes) }
    }

    private fun handleNotification(bytes: ByteArray) {
        val telemetry = EtwowProtocol.decode(bytes)
        if (telemetry == null) {
            ScooterBus.log("← ${bytes.hex()} (ignorée)")
            return
        }
        // Journal brut : c'est la seule façon de corriger un décodage faux sur la vraie machine.
        ScooterBus.log("← ${bytes.hex()}")
        if (EtwowProtocol.isNewFrame(bytes)) setNewProtocol(true)
        // Le nouveau protocole transmet le trip : ne pas le remplacer par un cumul d'odomètre.
        val odo = telemetry.odoKm
        val trip = telemetry.tripKm ?: if (odo != null && !newProtocol) updateTrip(odo) else null
        // Nouveau protocole : le trip est transmis, on le persiste comme l'ancien cumul.
        if (telemetry.tripKm != null) {
            savedTripKm = telemetry.tripKm
            persistTripSoon()
        }
        ScooterBus.update { snap ->
            snap.copy(
                speedKmh = telemetry.speedKmh ?: snap.speedKmh,
                batteryPercent = telemetry.batteryPercent ?: snap.batteryPercent,
                odoKm = telemetry.odoKm ?: snap.odoKm,
                tripKm = trip ?: snap.tripKm,
                statusByte = telemetry.status ?: snap.statusByte,
                locked = telemetry.locked ?: snap.locked,
                lightOn = telemetry.lightOn ?: snap.lightOn,
                zeroStart = telemetry.zeroStart ?: snap.zeroStart,
                driveMode = telemetry.driveMode ?: snap.driveMode,
                mode = telemetry.speedMode ?: snap.mode,
            )
        }
        checkPending()
        render()
        // Une trame de statut arrive à la connexion et à chaque changement : c'est le bon moment
        // pour appliquer le phare automatique sans attendre le tick d'une minute.
        if (telemetry.status != null) applyAutoLight()
    }

    override fun onLog(line: String) {
        scope.launch {
            ScooterBus.log(line)
            render()
        }
    }

    /** Trip = somme des écarts d'odomètre, persistée ; voir [TripMeter]. */
    private fun updateTrip(odo: Double): Double {
        val previous = lastOdoKm
        lastOdoKm = odo
        savedTripKm = TripMeter.next(savedTripKm, previous, odo)
        persistTripSoon()
        return savedTripKm
    }

    /** Une mort du processus ne doit pas coûter plus d'une minute de trajet. */
    private fun persistTripSoon() {
        val now = SystemClock.elapsedRealtime()
        if (now - tripPersistedAt >= 60_000) {
            tripPersistedAt = now
            persistTrip()
        }
    }

    /** Écrit le trip en préférences : déconnexion, destruction et au plus une fois par minute. */
    private fun persistTrip() {
        if (settings.savedTripKm != savedTripKm) settings.savedTripKm = savedTripKm
    }

    private fun setNewProtocol(value: Boolean) {
        newProtocol = value
    }

    // --- commandes -----------------------------------------------------------------------

    private fun lockFrame(): ByteArray =
        if (newProtocol) EtwowProtocol.lockNew() else EtwowProtocol.lock()

    private fun unlockFrame(): ByteArray =
        if (newProtocol) EtwowProtocol.unlockNew() else EtwowProtocol.unlock()

    private fun lightFrame(on: Boolean): ByteArray = if (newProtocol) {
        if (on) EtwowProtocol.lightOnNew() else EtwowProtocol.lightOffNew()
    } else {
        if (on) EtwowProtocol.lightOn() else EtwowProtocol.lightOff()
    }

    private fun modeFrame(mode: Int): ByteArray =
        if (newProtocol) EtwowProtocol.setModeNew(mode) else EtwowProtocol.setMode(mode)

    private fun zeroStartFrame(on: Boolean): ByteArray =
        if (newProtocol) EtwowProtocol.zeroStartNew(on) else EtwowProtocol.zeroStart(on)

    private fun hornFrame(): ByteArray =
        if (newProtocol) EtwowProtocol.hornNew() else EtwowProtocol.horn()

    private fun writeOnly(frame: ByteArray, label: String): Boolean {
        val link = transport
        if (link == null || ScooterBus.state.value.connection != Connection.Connected) {
            ScooterBus.log("$label impossible : non connecté")
            return false
        }
        if (!link.write(frame)) {
            ScooterBus.log("$label impossible : liaison non prête")
            return false
        }
        ScooterBus.log("$label envoyé")
        return true
    }

    private fun lock() {
        // Verrouillage en roulant autorisé sur demande (05/12/2026) : l'UI demande confirmation
        // quand la vitesse est > 0. La trottinette peut s'arrêter brutalement.
        ScooterBus.state.value.speedKmh?.takeIf { it > 0 }?.let {
            ScooterBus.log("verrouillage demandé en roulant (${"%.0f".format(it)} km/h)")
        }
        command(lockFrame(), "verrouillage") { it.locked == true }
    }

    private fun manualLight(on: Boolean) {
        if (ScooterBus.state.value.connection != Connection.Connected) return
        lightOverride = true
        lightOverrideDesired = currentDesiredLight() ?: !on
        command(lightFrame(on), "phare") { it.lightOn == on }
    }

    private fun setMode(mode: Int) {
        // Le nouveau protocole ne renvoie pas la limite : on l'applique localement après écriture.
        if (newProtocol) {
            if (writeOnly(modeFrame(mode), "limite ${SpeedModes.kmh(mode)} km/h")) {
                ScooterBus.update { it.copy(mode = mode) }
            }
            return
        }
        command(modeFrame(mode), "limite ${SpeedModes.kmh(mode)} km/h") { it.mode == mode }
    }

    /** Le nouveau protocole ne renvoie pas la limite : on l'applique localement après écriture. */
    private fun driveMode(mode: Int) {
        if (!newProtocol) {
            ScooterBus.log("mode de conduite : réservé au nouveau protocole")
            return
        }
        if (writeOnly(EtwowProtocol.driveModeNew(mode), "mode de conduite")) {
            ScooterBus.update { it.copy(driveMode = mode) }
        }
    }

    private fun resetTrip() {
        val sent = writeOnly(
            if (newProtocol) EtwowProtocol.resetTripNew() else EtwowProtocol.resetTrip(),
            "remise à zéro du trip",
        )
        if (!sent) return
        settings.savedTripKm = 0.0
        savedTripKm = 0.0
        ScooterBus.update { it.copy(tripKm = 0.0) }
    }

    /** Le widget ne fait qu'une chose : passer à 25 km/h. Réappuyer ne change rien. */
    private fun set25() {
        val snap = ScooterBus.state.value
        if (snap.connection != Connection.Connected) {
            // Widget hors ligne : on relance la connexion et on enverra 25 km/h dès qu'elle aboutit.
            ScooterBus.log("widget : hors ligne, connexion demandée puis 25 km/h")
            pending25 = true
            if (transport == null) restart()
            return
        }
        if (snap.mode == SpeedModes.L3_25) return
        setMode(SpeedModes.L3_25)
    }

    private fun command(frame: ByteArray, label: String, matches: (ScooterSnapshot) -> Boolean) {
        val link = transport
        if (link == null || ScooterBus.state.value.connection != Connection.Connected) {
            ScooterBus.log("$label impossible : non connecté")
            return
        }
        pending = Pending(label, matches)
        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(6_000)
            if (pending != null) {
                pending = null
                ScooterBus.log("$label : pas de confirmation")
                ScooterBus.update { it.copy(pending = null) }
                render()
            }
        }
        ScooterBus.update { it.copy(pending = "$label…") }
        if (!link.write(frame)) {
            pending = null
            pendingJob?.cancel()
            ScooterBus.log("$label impossible : liaison non prête")
            ScooterBus.update { it.copy(pending = null) }
            render()
            return
        }
        render()
    }

    private fun checkPending() {
        val current = pending ?: return
        if (!current.matches(ScooterBus.state.value)) return
        pending = null
        pendingJob?.cancel()
        ScooterBus.log("${current.label} confirmé par notification")
        ScooterBus.update { it.copy(pending = null) }
    }

    // --- phare automatique ---------------------------------------------------------------

    private fun currentDesiredLight(): Boolean? {
        if (!settings.autoLight) return null
        val (lat, lon) = position() ?: return null
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val day = SolarTimes.forDate(now.toLocalDate(), lat, lon, zone)
        return AutoLight.shouldBeOn(now, day)
    }

    private fun applyAutoLight() {
        val (lat, lon) = position() ?: run {
            if (settings.autoLight) ScooterBus.update { it.copy(solarSummary = "position inconnue") }
            return
        }
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val day = SolarTimes.forDate(now.toLocalDate(), lat, lon, zone)
        val format = DateTimeFormatter.ofPattern("HH:mm")
        val summary = when {
            day.polarDay -> "jour polaire · phare éteint"
            day.polarNight -> "nuit polaire · phare allumé"
            else -> "lever ${day.sunrise?.format(format) ?: "—"} · coucher ${day.sunset?.format(format) ?: "—"}"
        }
        ScooterBus.update { it.copy(solarSummary = summary) }

        if (!settings.autoLight) {
            lightOverride = false
            return
        }
        val desired = AutoLight.shouldBeOn(now, day)
        val snap = ScooterBus.state.value
        val send = AutoLight.shouldCommand(desired, snap.lightOn, lightOverride, lightOverrideDesired)
        if (lightOverride && desired != lightOverrideDesired) lightOverride = false
        if (snap.connection != Connection.Connected || !send) return
        command(lightFrame(desired), "phare auto") {
            it.lightOn == desired
        }
    }

    /**
     * Position : dernier point connu du téléphone (au plus une fois par minute), sinon demande
     * d'un point courant : sans lui, le phare auto restait mort sur un téléphone jamais localisé.
     */
    private fun position(): Pair<Double, Double>? {
        val now = SystemClock.elapsedRealtime()
        if (now - positionAt >= 60_000) {
            positionAt = now
            val known = lastKnownPosition()
            if (known != null) savePosition(known.first, known.second) else requestCurrentPosition()
        }
        settings.latitude?.let { lat -> settings.longitude?.let { lon -> return lat to lon } }
        return null
    }

    private fun savePosition(lat: Double, lon: Double) {
        if (settings.latitude != lat || settings.longitude != lon) {
            settings.latitude = lat
            settings.longitude = lon
        }
    }

    private fun requestCurrentPosition() {
        if (Build.VERSION.SDK_INT < 30) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val manager = getSystemService(LocationManager::class.java) ?: return
        runCatching {
            manager.getCurrentLocation(LocationManager.NETWORK_PROVIDER, null, mainExecutor) { location ->
                if (location != null) savePosition(location.latitude, location.longitude)
            }
        }
    }

    private fun lastKnownPosition(): Pair<Double, Double>? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return null
        val manager = getSystemService(LocationManager::class.java) ?: return null
        val location = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
            .maxByOrNull { it.time }
            ?: return null
        return location.latitude to location.longitude
    }

    // --- notification et widget ----------------------------------------------------------

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel("scooter")
        // IMPORTANCE_MIN : pas d'icône dans la barre d'état, pas de son ; la notification du
        // service reste dans le volet (obligatoire), mais elle ne dérange plus.
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_MIN,
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val snap = ScooterBus.state.value
        val text = when (snap.connection) {
            Connection.Connected -> listOfNotNull(
                getString(R.string.notification_connected),
                snap.mode?.let { SpeedModes.label(it) },
                snap.batteryPercent?.let { "$it %" },
            ).joinToString(" · ")

            Connection.Connecting -> getString(R.string.notification_connecting)
            else -> getString(R.string.notification_disconnected)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    /** false si le système refuse le type connectedDevice faute d'autorisation Bluetooth. */
    private fun startForegroundNotification(): Boolean {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            true
        } catch (e: SecurityException) {
            ScooterBus.log("service arrêté : autorisation Bluetooth manquante")
            false
        }
    }

    private fun render() {
        val snap = ScooterBus.state.value
        val key = "${snap.connection}|${snap.mode}|${snap.batteryPercent}|${snap.deviceName}"
        if (key != notificationKey) {
            notificationKey = key
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification())
        }
        val widget = "${snap.connection}|${snap.mode}|${snap.pending}"
        if (widget != widgetKey) {
            widgetKey = widget
            SpeedLimitWidget.update(this)
        }
    }
}
