package com.intercom.segluky

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt

enum class Wt9011Status {
    OFF,
    NO_PERMISSION,
    NO_BLUETOOTH,
    NO_DEVICE,
    SCANNING,
    FOUND,
    CONNECTING,
    CALIBRATING,
    READY,
    NO_DATA,
    ERROR
}

data class Wt9011Device(
    val name: String,
    val address: String,
    val rssi: Int = 0
) {
    val label: String
        get() = when {
            name.isBlank() -> address
            address.isBlank() -> name
            else -> "$name · $address"
        }
}

data class Wt9011State(
    val status: Wt9011Status = Wt9011Status.OFF,
    val detail: String = "",
    val deviceName: String = "",
    val deviceAddress: String = "",
    val enabled: Boolean = true,
    val thresholdDegrees: Float = Wt9011Settings.DEFAULT_THRESHOLD_DEGREES,
    val pitchThresholdDegrees: Float = Wt9011Settings.DEFAULT_PITCH_THRESHOLD_DEGREES,
    /** Eje X horizontal: Pitch del sensor (-izquierda / +derecha). */
    val axisXDegrees: Float? = null,
    /** Eje Y vertical: Roll del sensor (+cabeceo / -culeo). */
    val axisYDegrees: Float? = null,
    /** Extremos de inclinacion lateral y cabeceo desde la ultima calibracion. */
    val maxAxisXDegrees: Float? = null,
    val minAxisXDegrees: Float? = null,
    val maxAxisYDegrees: Float? = null,
    val minAxisYDegrees: Float? = null,
    /** El cabeceo supera su umbral: solo alerta CABECEO PELIGROSO. */
    val pitchAlert: Boolean = false,
    /** Angulos de actitud del WT9011 en grados (X cabeceo, Y inclinacion, Z rumbo). */
    val sensorAngleXDegrees: Float? = null,
    val sensorAngleYDegrees: Float? = null,
    val sensorAngleZDegrees: Float? = null,
    /** Rumbo magnetico del sensor (angulo Z en 9 ejes), 0-360. */
    val yawDegrees: Float? = null,
    /** Temperatura interna del modulo, leida del registro 0x40. */
    val tempC: Float? = null,
    val calibrated: Boolean = false,
    val hz: Int = 0,
    val frames: Long = 0L,
    val monitoring: Boolean = false,
    val updatedAtMs: Long = 0L
) {
    val connected: Boolean
        get() = status == Wt9011Status.CALIBRATING ||
            status == Wt9011Status.READY ||
            status == Wt9011Status.NO_DATA

    /** Enlace vivo, calibrado y con tramas: sirve para grabar un recorrido. */
    val functional: Boolean
        get() = enabled && status == Wt9011Status.READY && calibrated

    /** Estado del semaforo de vuelco lateral: 0 correcto, 1 cerca, 2 SOS. */
    val tiltLevel: Int
        get() {
            val lateral = axisXDegrees ?: return 0
            val angle = abs(lateral)
            if (angle >= thresholdDegrees) return 2
            if (angle >= thresholdDegrees - YELLOW_BAND_DEGREES) return 1
            return 0
        }

    companion object {
        const val YELLOW_BAND_DEGREES = 15f
    }
}

data class Wt9011Fall(
    val leanDegrees: Float,
    val thresholdDegrees: Float
)

/**
 * Dueño del enlace BLE con el WT9011DCL-BT50 y del calculo de inclinacion.
 *
 * La interfaz puede conectarse con el monitor parado para comprobar los ejes.
 * El servicio pone [setMonitoring] a true y recibe [onFall] solo cuando la
 * condicion de vuelco esta activa. Este sensor nunca sustituye a los avisos
 * del movil: es una condicion mas.
 */
@SuppressLint("MissingPermission")
object Wt9011Controller {

    private const val SCAN_TIMEOUT_MS = 12_000L
    private const val DESCRIPTOR_TIMEOUT_MS = 2_500L
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val NO_DATA_MS = 2_500L
    private const val CONFIG_SETTLE_MS = 350L
    private const val TEMPERATURE_FIRST_MS = 2_000L
    private const val TEMPERATURE_PERIOD_MS = 5_000L

    private val SERVICE_UUID: UUID = UUID.fromString("0000ffe5-0000-1000-8000-00805f9a34fb")
    private val NOTIFY_UUID: UUID = UUID.fromString("0000ffe4-0000-1000-8000-00805f9a34fb")
    private val WRITE_UUID: UUID = UUID.fromString("0000ffe9-0000-1000-8000-00805f9a34fb")
    private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 30_000L)

    private val _state = MutableStateFlow(Wt9011State())
    val state: StateFlow<Wt9011State> = _state.asStateFlow()

    private val _scanResults = MutableStateFlow<List<Wt9011Device>>(emptyList())
    val scanResults: StateFlow<List<Wt9011Device>> = _scanResults.asStateFlow()

    /** El servicio lo usa para abrir la cuenta atras; se ejecuta en el hilo principal. */
    var onFall: ((Wt9011Fall) -> Unit)? = null

    /**
     * Muestra de inclinacion lateral y cabeceo relativos a la calibracion para
     * el perfil de recorrido. Se entrega a la frecuencia del sensor (~50 Hz) y
     * en el hilo principal; el grabador la reduce a 2 Hz. No interviene en la
     * deteccion de vuelco.
     */
    var onLeanSample: ((timestampMs: Long, leanDegrees: Float, pitchDegrees: Float) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())

    private var applicationContext: Context? = null
    private var device = Wt9011Device("", "")
    private var gatt: BluetoothGatt? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var wanted = false
    private var monitoring = false
    /** Enlace mantenido solo para ver la temperatura con el monitor parado. */
    private var preview = false
    private var connectedNotified = false
    private var scanning = false
    private var reconnectAttempts = 0

    private val parserLock = Any()
    private var parser = Wt9011Parser { SystemClock.elapsedRealtimeNanos() }
    private var tiltWatch = Wt9011TiltWatch()

    private var descriptorTimeout: Runnable? = null
    private var scanTimeout: Runnable? = null
    private val configQueue = ArrayDeque<ByteArray>()
    private var configInFlight = false

    @Volatile
    private var sessionGeneration = 0
    private var lastSampleAt = 0L
    private var connectedAt = 0L
    private var noDataLogged = false
    private var fallEmitted = false
    private var maxAxisX: Float? = null
    private var minAxisX: Float? = null
    private var maxAxisY: Float? = null
    private var minAxisY: Float? = null

    private var framesWindowStart = 0L
    private var framesWindowCount = 0
    private var lastUiPublishAt = 0L

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            val name = runCatching { result.device.name }.getOrNull()
                ?: result.scanRecord?.deviceName
                ?: ""
            val advertisesService = result.scanRecord?.serviceUuids
                ?.any { it.uuid == SERVICE_UUID } == true
            if (!name.startsWith("WT901", ignoreCase = true) && !advertisesService) return
            val candidate = Wt9011Device(
                name = name,
                address = result.device.address,
                rssi = result.rssi
            )
            val current = _scanResults.value
            val merged = (current.filterNot { it.address == candidate.address } + candidate)
                .sortedByDescending { it.rssi }
                .take(20)
            _scanResults.value = merged
            _state.value = _state.value.copy(
                status = Wt9011Status.SCANNING,
                detail = if (merged.size == 1) "1 sensor encontrado" else "${merged.size} sensores encontrados"
            )
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            if (errorCode == 1) {
                // SCAN_FAILED_ALREADY_STARTED: habia un escaneo viejo abierto.
                // Se cancela y se pide otra pulsacion de BUSCAR.
                stopScanInternal()
                publish(Wt9011Status.FOUND, "Ya habia una busqueda activa. Pulsa BUSCAR de nuevo.")
                return
            }
            publish(Wt9011Status.ERROR, "No se pudo buscar por BLE (codigo $errorCode)")
        }
    }

    private val reconnectRunnable = Runnable {
        val context = applicationContext ?: return@Runnable
        if (!wanted || gatt != null) return@Runnable
        if (!reconnectAllowed()) {
            stopReconnectForPolicy()
            return@Runnable
        }
        openGatt(context, device, resetAttempts = false)
    }

    /**
     * Si el GATT se queda colgado intentando conectar, se cierra y se pasa al
     * siguiente intento periodico en vez de dejar el enlace bloqueado.
     */
    private val connectTimeoutRunnable = Runnable {
        if (!wanted || connectedNotified || gatt == null) return@Runnable
        closeGatt()
        if (reconnectAllowed()) {
            publish(Wt9011Status.CONNECTING, "Sin enlace; reintentando con el sensor...")
            scheduleReconnect()
        } else {
            stopReconnectForPolicy()
        }
    }

    private val temperaturePoll = object : Runnable {
        override fun run() {
            if (!wanted || !connectedNotified) return
            val g = gatt
            val characteristic = writeChar
            if (g != null && characteristic != null && !configInFlight) {
                // Lectura del registro 0x40; no necesita desbloquear.
                writeBytes(g, characteristic, Wt9011Config.TEMPERATURE_READ)
            }
            handler.postDelayed(this, TEMPERATURE_PERIOD_MS)
        }
    }

    private val noDataCheck = object : Runnable {
        override fun run() {
            if (!wanted) return
            val now = SystemClock.elapsedRealtime()
            val age = if (lastSampleAt > 0L) now - lastSampleAt else now - connectedAt
            if (age >= NO_DATA_MS && _state.value.connected) {
                if (!noDataLogged) {
                    noDataLogged = true
                    _state.value = _state.value.copy(
                        status = Wt9011Status.NO_DATA,
                        detail = "Conectado, pero sin datos del sensor"
                    )
                    logIfMonitoring("SENSOR DE VUELCO: conectado sin datos")
                }
            }
            handler.postDelayed(this, 1_000L)
        }
    }

    fun hasScanPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun hasConnectPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun hasPermissions(context: Context): Boolean =
        hasScanPermission(context) && hasConnectPermission(context)

    fun bluetoothEnabled(context: Context): Boolean =
        runCatching { adapter(context)?.isEnabled == true }.getOrDefault(false)

    fun locationEnabled(context: Context): Boolean =
        runCatching {
            (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)
                ?.isLocationEnabled == true
        }.getOrDefault(false)

    fun refreshSettings(context: Context) {
        applicationContext = context.applicationContext
        val saved = Wt9011Settings.loadDevice(context)
        val threshold = Wt9011Settings.loadThreshold(context)
        val pitchThreshold = Wt9011Settings.loadPitchThreshold(context)
        device = saved
        _state.value = _state.value.copy(
            deviceName = saved.name,
            deviceAddress = saved.address,
            enabled = Wt9011Settings.loadEnabled(context),
            thresholdDegrees = threshold,
            pitchThresholdDegrees = pitchThreshold
        )
        tiltWatch.setThreshold(threshold)
        tiltWatch.setPitchThreshold(pitchThreshold)
    }

    @Synchronized
    fun startScan(context: Context): Boolean {
        applicationContext = context.applicationContext
        refreshSettings(context)
        if (!hasPermissions(context)) {
            publish(Wt9011Status.NO_PERMISSION, "Concede los permisos de Bluetooth para buscar el sensor.")
            return false
        }
        val adapter = adapter(context)
        if (adapter == null) {
            publish(Wt9011Status.NO_BLUETOOTH, "Este movil no tiene Bluetooth.")
            return false
        }
        if (!adapter.isEnabled) {
            publish(Wt9011Status.NO_BLUETOOTH, "Activa el Bluetooth del movil.")
            return false
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && !locationEnabled(context)) {
            publish(Wt9011Status.ERROR, "Activa la ubicacion del sistema: sin ella Android no entrega BLE.")
            return false
        }
        stopScanInternal()
        _scanResults.value = emptyList()
        scanning = true
        _state.value = _state.value.copy(
            status = Wt9011Status.SCANNING,
            detail = "Buscando sensores WT901..."
        )
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            scanning = false
            publish(Wt9011Status.NO_BLUETOOTH, "El Bluetooth no ofrece busqueda BLE.")
            return false
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        return try {
            scanner.startScan(null, settings, scanCallback)
            scanTimeout = Runnable {
                stopScanInternal()
                if (_state.value.status == Wt9011Status.SCANNING) {
                    if (_scanResults.value.isEmpty()) {
                        publish(Wt9011Status.NO_DEVICE, "No se encontro ningun WT901. Enciende el sensor.")
                    } else {
                        publish(
                            Wt9011Status.FOUND,
                            "${_scanResults.value.size} sensor(es) encontrado(s); elige uno"
                        )
                    }
                }
            }
            handler.postDelayed(scanTimeout!!, SCAN_TIMEOUT_MS)
            true
        } catch (error: SecurityException) {
            scanning = false
            publish(Wt9011Status.NO_PERMISSION, "Android denego el permiso de busqueda BLE.")
            false
        } catch (error: Exception) {
            scanning = false
            publish(Wt9011Status.ERROR, "No se pudo iniciar la busqueda BLE: ${error.message.orEmpty()}")
            false
        }
    }

    @Synchronized
    fun stopScan() {
        stopScanInternal()
        if (_state.value.status == Wt9011Status.SCANNING) {
            _state.value = _state.value.copy(status = Wt9011Status.OFF, detail = "")
        }
    }

    @Synchronized
    fun connect(context: Context, target: Wt9011Device = Wt9011Settings.loadDevice(context)): Boolean {
        applicationContext = context.applicationContext
        refreshSettings(context)
        if (!hasPermissions(context)) {
            publish(Wt9011Status.NO_PERMISSION, "Concede los permisos de Bluetooth para conectar.")
            return false
        }
        val adapter = adapter(context)
        if (adapter == null) {
            publish(Wt9011Status.NO_BLUETOOTH, "Este movil no tiene Bluetooth.")
            return false
        }
        if (!adapter.isEnabled) {
            publish(Wt9011Status.NO_BLUETOOTH, "Activa el Bluetooth del movil.")
            return false
        }
        if (target.address.isBlank()) {
            publish(Wt9011Status.NO_DEVICE, "Elige el sensor en la lista.")
            return false
        }
        device = target
        Wt9011Settings.saveDevice(context, target)
        _state.value = _state.value.copy(
            deviceName = target.name,
            deviceAddress = target.address
        )
        wanted = true
        reconnectAttempts = 0
        stopScanInternal()
        closeGatt()
        resetSession()
        publish(Wt9011Status.CONNECTING, "Conectando con ${target.label}...")
        return openGatt(context, target, resetAttempts = true)
    }

    @Synchronized
    fun disconnect() {
        wanted = false
        maxAxisX = null
        minAxisX = null
        maxAxisY = null
        minAxisY = null
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(noDataCheck)
        handler.removeCallbacks(temperaturePoll)
        stopScanInternal()
        closeGatt()
        resetSession()
        _state.value = _state.value.copy(
            status = Wt9011Status.OFF,
            detail = "Desconectado",
            pitchAlert = false,
            axisXDegrees = null,
            axisYDegrees = null,
            maxAxisXDegrees = null,
            minAxisXDegrees = null,
            maxAxisYDegrees = null,
            minAxisYDegrees = null,
            sensorAngleXDegrees = null,
            sensorAngleYDegrees = null,
            sensorAngleZDegrees = null,
            yawDegrees = null,
            tempC = null,
            calibrated = false,
            hz = 0,
            frames = 0L,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    /**
     * Mantiene el enlace mientras la pantalla de MOTO esta visible.
     *
     * Sirve para comprobar la conexion y ver la temperatura sin arrancar el
     * monitor. Si el monitor esta activo, el enlace sigue igual.
     */
    @Synchronized
    fun setPreview(context: Context, active: Boolean) {
        applicationContext = context.applicationContext
        refreshSettings(context)
        preview = active
        if (active) {
            if (_state.value.enabled && device.address.isNotBlank() && gatt == null) {
                connect(context, device)
            }
        } else if (!monitoring) {
            disconnect()
        }
    }

    /**
     * Las reconexiones automaticas solo se hacen con MONITOR ON o SOS ON. La
     * vista previa de MOTO puede conectar una vez, pero si se pierde el enlace
     * con ambos interruptores apagados no se insiste.
     */
    private fun reconnectAllowed(): Boolean {
        if (monitoring) return true
        val context = applicationContext ?: return false
        return runCatching { ContactsRepository(context).areSosActionsEnabled() }
            .getOrDefault(false)
    }

    private fun stopReconnectForPolicy() {
        wanted = false
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(connectTimeoutRunnable)
        publish(
            Wt9011Status.ERROR,
            "Sin enlace. Activa MONITOR ON o SOS ON para reintentar."
        )
    }

    /** La pantalla principal avisa cuando cambia el interruptor SOS ON/OFF. */
    @Synchronized
    fun onReconnectPolicyChanged(context: Context) {
        applicationContext = context.applicationContext
        if (!reconnectAllowed()) {
            if (!monitoring && gatt == null) {
                handler.removeCallbacks(reconnectRunnable)
                handler.removeCallbacks(connectTimeoutRunnable)
                if (wanted || _state.value.status == Wt9011Status.CONNECTING) {
                    stopReconnectForPolicy()
                }
            }
            return
        }
        if ((monitoring || preview) && _state.value.enabled &&
            device.address.isNotBlank() && gatt == null) {
            connect(context, device)
        }
    }

    /** El servicio lo llama al arrancar o detener el monitor. */
    @Synchronized
    fun setMonitoring(context: Context, active: Boolean) {
        applicationContext = context.applicationContext
        refreshSettings(context)
        monitoring = active
        _state.value = _state.value.copy(monitoring = active)
        if (active) {
            maxAxisX = null
            minAxisX = null
            maxAxisY = null
            minAxisY = null
            _state.value = _state.value.copy(
                maxAxisXDegrees = null,
                minAxisXDegrees = null,
                maxAxisYDegrees = null,
                minAxisYDegrees = null
            )
            // Si el enlace ya viene de la vista previa y estaba calibrado, no
            // se reinicia la calibracion: el grabador recibe datos al momento.
            // Si no habia enlace, connect() crea un tiltWatch limpio y calibra.
            if (gatt == null) {
                tiltWatch.calibrate()
            }
            if (_state.value.enabled && device.address.isNotBlank() && gatt == null) {
                connect(context, device)
            }
        } else if (!preview) {
            // Sin monitor y sin pantalla de MOTO no hay nada que medir.
            disconnect()
        }
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean) {
        Wt9011Settings.saveEnabled(context, enabled)
        _state.value = _state.value.copy(enabled = enabled)
        if (!enabled) {
            disconnect()
        } else if ((monitoring || preview) &&
            device.address.isNotBlank() && gatt == null) {
            connect(context, device)
        }
    }

    @Synchronized
    fun setThreshold(context: Context, degrees: Float) {
        val value = degrees.coerceIn(
            Wt9011Settings.MIN_THRESHOLD_DEGREES,
            Wt9011Settings.MAX_THRESHOLD_DEGREES
        )
        Wt9011Settings.saveThreshold(context, value)
        tiltWatch.setThreshold(value)
        _state.value = _state.value.copy(thresholdDegrees = value)
    }

    @Synchronized
    fun setPitchThreshold(context: Context, degrees: Float) {
        val value = degrees.coerceIn(
            Wt9011Settings.MIN_PITCH_THRESHOLD_DEGREES,
            Wt9011Settings.MAX_PITCH_THRESHOLD_DEGREES
        )
        Wt9011Settings.savePitchThreshold(context, value)
        tiltWatch.setPitchThreshold(value)
        _state.value = _state.value.copy(pitchThresholdDegrees = value)
    }

    @Synchronized
    fun calibrate(force: Boolean = false) {
        tiltWatch.calibrate(force)
        fallEmitted = false
        maxAxisX = null
        minAxisX = null
        maxAxisY = null
        minAxisY = null
        _state.value = _state.value.copy(
            status = if (wanted) Wt9011Status.CALIBRATING else _state.value.status,
            detail = if (wanted) "Calibrando: deja la moto quieta y vertical" else _state.value.detail,
            calibrated = false,
            pitchAlert = false,
            axisXDegrees = null,
            axisYDegrees = null,
            maxAxisXDegrees = null,
            minAxisXDegrees = null,
            maxAxisYDegrees = null,
            minAxisYDegrees = null
        )
    }

    private fun openGatt(context: Context, target: Wt9011Device, resetAttempts: Boolean): Boolean {
        val adapter = adapter(context) ?: run {
            publish(Wt9011Status.NO_BLUETOOTH, "Este movil no tiene Bluetooth.")
            return false
        }
        val remote = try {
            adapter.getRemoteDevice(target.address)
        } catch (error: IllegalArgumentException) {
            publish(Wt9011Status.ERROR, "Direccion BLE no valida.")
            return false
        }
        if (resetAttempts) {
            reconnectAttempts = 0
            handler.removeCallbacks(reconnectRunnable)
        }
        connectedNotified = false
        val opened = runCatching {
            remote.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        gatt = opened
        if (opened == null) {
            if (reconnectAllowed()) {
                publish(Wt9011Status.CONNECTING, "Sin enlace; reintentando con el sensor...")
                scheduleReconnect()
            } else {
                stopReconnectForPolicy()
            }
            return false
        }
        handler.removeCallbacks(connectTimeoutRunnable)
        handler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
        return true
    }

    private fun resetSession() {
        val context = applicationContext ?: return
        sessionGeneration++
        synchronized(parserLock) {
            parser = Wt9011Parser { SystemClock.elapsedRealtimeNanos() }
            parser.registerListener = { register -> onRegisterFrame(register) }
        }
        tiltWatch = Wt9011TiltWatch(
            thresholdDegrees = Wt9011Settings.loadThreshold(context),
            pitchThresholdDegrees = Wt9011Settings.loadPitchThreshold(context)
        )
        tiltWatch.setThreshold(_state.value.thresholdDegrees)
        tiltWatch.setPitchThreshold(_state.value.pitchThresholdDegrees)
        configQueue.clear()
        configInFlight = false
        lastSampleAt = 0L
        connectedAt = 0L
        noDataLogged = false
        fallEmitted = false
        maxAxisX = null
        minAxisX = null
        maxAxisY = null
        minAxisY = null
        framesWindowStart = 0L
        framesWindowCount = 0
        lastUiPublishAt = 0L
        _state.value = _state.value.copy(
            tempC = null,
            pitchAlert = false,
            maxAxisXDegrees = null,
            minAxisXDegrees = null,
            maxAxisYDegrees = null,
            minAxisYDegrees = null
        )
    }

    private fun closeGatt() {
        descriptorTimeout?.let { handler.removeCallbacks(it) }
        descriptorTimeout = null
        handler.removeCallbacks(connectTimeoutRunnable)
        handler.removeCallbacks(noDataCheck)
        handler.removeCallbacks(temperaturePoll)
        connectedNotified = false
        notifyChar = null
        writeChar = null
        val current = gatt
        gatt = null
        if (current != null) {
            runCatching { current.disconnect() }
            runCatching { current.close() }
        }
    }

    private fun scheduleReconnect() {
        if (!wanted) return
        if (!reconnectAllowed()) {
            stopReconnectForPolicy()
            return
        }
        val delay = RECONNECT_DELAYS_MS[reconnectAttempts.coerceIn(0, RECONNECT_DELAYS_MS.lastIndex)]
        reconnectAttempts++
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delay)
    }

    private fun stopScanInternal() {
        scanTimeout?.let { handler.removeCallbacks(it) }
        scanTimeout = null
        scanning = false
        // Se llama siempre: si quedo un escaneo viejo abierto, Android devuelve
        // SCAN_FAILED_ALREADY_STARTED (codigo 1) y hay que cerrarlo.
        runCatching {
            adapter(applicationContext)?.bluetoothLeScanner?.stopScan(scanCallback)
        }
    }

    private fun adapter(context: Context?): BluetoothAdapter? {
        if (context == null) return null
        val fromManager = runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }.getOrNull()
        return fromManager ?: runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()
    }

    private fun publish(status: Wt9011Status, detail: String) {
        _state.value = _state.value.copy(
            status = status,
            detail = detail,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private fun logIfMonitoring(message: String) {
        if (monitoring) SafetyStateStore.log(message)
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                connectedAt = SystemClock.elapsedRealtime()
                lastSampleAt = 0L
                noDataLogged = false
                handler.postDelayed(noDataCheck, 1_000L)
                val mtuRequested = runCatching { g.requestMtu(247) }.getOrDefault(false)
                if (!mtuRequested) discoverServices(g, 0)
                return
            }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val wasConnected = connectedNotified
                closeGatt()
                if (wanted) {
                    if (wasConnected) {
                        logIfMonitoring("SENSOR DE VUELCO: enlace perdido; reintentando")
                    }
                    if (reconnectAllowed()) {
                        publish(Wt9011Status.CONNECTING, "Sin enlace; reintentando con el sensor...")
                        scheduleReconnect()
                    } else {
                        stopReconnectForPolicy()
                    }
                } else {
                    publish(Wt9011Status.OFF, "Desconectado")
                }
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                logIfMonitoring("SENSOR DE VUELCO: estado GATT $status")
            }
        }

        private fun discoverServices(g: BluetoothGatt, attempt: Int) {
            if (attempt > 5) {
                publish(Wt9011Status.ERROR, "No se pudieron descubrir los servicios BLE.")
                return
            }
            val started = runCatching { g.discoverServices() }.getOrDefault(false)
            if (!started) {
                handler.postDelayed({ discoverServices(g, attempt + 1) }, 600L)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                publish(Wt9011Status.ERROR, "Descubrimiento de servicios fallido ($status)")
                return
            }
            var service = g.getService(SERVICE_UUID)
            if (service == null) {
                service = g.services?.firstOrNull { candidate ->
                    candidate.characteristics.any {
                        it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                    }
                }
            }
            if (service == null) {
                publish(Wt9011Status.ERROR, "El sensor no expone el servicio FFE5.")
                return
            }
            val notify = service.getCharacteristic(NOTIFY_UUID)
                ?: service.characteristics.firstOrNull {
                    it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                }
            val write = service.getCharacteristic(WRITE_UUID)
                ?: service.characteristics.firstOrNull {
                    it.properties and (
                        BluetoothGattCharacteristic.PROPERTY_WRITE or
                            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                        ) != 0
                }
            if (notify == null) {
                publish(Wt9011Status.ERROR, "El sensor no tiene notificaciones.")
                return
            }
            notifyChar = notify
            writeChar = write
            val enabled = runCatching { g.setCharacteristicNotification(notify, true) }.getOrDefault(false)
            val descriptor = notify.getDescriptor(CCCD_UUID)
            if (enabled && descriptor != null) {
                @Suppress("DEPRECATION")
                runCatching {
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(descriptor)
                }
                val fallback = Runnable {
                    if (!connectedNotified) {
                        markConnected(g)
                    }
                }
                descriptorTimeout?.let { handler.removeCallbacks(it) }
                descriptorTimeout = fallback
                handler.postDelayed(fallback, DESCRIPTOR_TIMEOUT_MS)
            } else {
                markConnected(g)
            }
        }

        private fun markConnected(g: BluetoothGatt) {
            if (connectedNotified) return
            connectedNotified = true
            reconnectAttempts = 0
            handler.removeCallbacks(connectTimeoutRunnable)
            descriptorTimeout?.let { handler.removeCallbacks(it) }
            descriptorTimeout = null
            connectedAt = SystemClock.elapsedRealtime()
            _state.value = _state.value.copy(
                status = Wt9011Status.CALIBRATING,
                detail = "Sensor conectado; configurando y calibrando",
                deviceName = device.name,
                deviceAddress = device.address
            )
            logIfMonitoring("SENSOR DE VUELCO: conectado (${device.label})")
            // La cola de comandos y el temporizador viven en el hilo principal.
            handler.post { sendConfigPlan(g) }
            handler.removeCallbacks(temperaturePoll)
            handler.postDelayed(temperaturePoll, TEMPERATURE_FIRST_MS)
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                markConnected(g)
            } else {
                publish(Wt9011Status.ERROR, "No se pudieron activar las notificaciones ($status)")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== gatt) return
            discoverServices(g, 0)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (g !== gatt) return
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            if (data.isEmpty()) return
            val generation = sessionGeneration
            synchronized(parserLock) {
                parser.feed(data) { sample ->
                    // La politica de vuelco y el detector se tocan en el hilo
                    // principal; el parser se queda en el hilo del callback.
                    handler.post {
                        if (generation == sessionGeneration) onSample(sample)
                    }
                }
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                logIfMonitoring("SENSOR DE VUELCO: escritura con estado $status")
            }
        }
    }

    private fun sendConfigPlan(g: BluetoothGatt) {
        configQueue.clear()
        Wt9011Config.plan().forEach { configQueue.addLast(it) }
        configInFlight = false
        pumpConfig(g)
    }

    private fun pumpConfig(g: BluetoothGatt) {
        if (g !== gatt) return
        if (configInFlight) return
        val characteristic = writeChar
        if (characteristic == null) {
            configQueue.clear()
            logIfMonitoring("SENSOR DE VUELCO: el sensor no acepta escritura")
            return
        }
        val next = configQueue.pollFirst() ?: run {
            handler.postDelayed({
                if (_state.value.status == Wt9011Status.CALIBRATING) {
                    _state.value = _state.value.copy(
                        detail = "Sensor configurado a 50 Hz; esperando calibracion"
                    )
                }
            }, CONFIG_SETTLE_MS)
            return
        }
        configInFlight = true
        val sent = writeBytes(g, characteristic, next)
        if (!sent) {
            logIfMonitoring("SENSOR DE VUELCO: no se pudo escribir ${Wt9011Config.hex(next)}")
        }
        handler.postDelayed({
            configInFlight = false
            pumpConfig(g)
        }, Wt9011Config.COMMAND_GAP_MS)
    }

    // El resultado de writeCharacteristic es BluetoothStatusCodes.SUCCESS (0).
    // Se compara con 0 para no cargar esa clase en Android 12 o anterior.
    @SuppressLint("WrongConstant")
    @Suppress("DEPRECATION")
    private fun writeBytes(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        bytes: ByteArray
    ): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // BluetoothStatusCodes.SUCCESS es 0; no se referencia la clase
                // para no cargarla en Android 12 o anterior.
                g.writeCharacteristic(
                    characteristic,
                    bytes,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                ) == 0
            } else {
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                characteristic.value = bytes
                g.writeCharacteristic(characteristic)
            }
        } catch (error: SecurityException) {
            false
        }
    }

    /** Respuesta `55 71`: el registro 0x40 es la temperatura interna. */
    private fun onRegisterFrame(register: Wt9011Register) {
        if (register.address != 0x40 || register.values.isEmpty()) return
        val temperature = register.values[0] / 100f
        if (!temperature.isFinite() || temperature < -40f || temperature > 85f) return
        handler.post {
            if (!wanted) return@post
            _state.value = _state.value.copy(
                tempC = temperature,
                updatedAtMs = System.currentTimeMillis()
            )
        }
    }

    /** Conserva el valor mayor con signo. */
    private fun maxValue(previous: Float?, candidate: Float?): Float? {
        if (candidate == null) return previous
        if (previous == null || candidate > previous) return candidate
        return previous
    }

    /** Conserva el valor menor con signo. */
    private fun minValue(previous: Float?, candidate: Float?): Float? {
        if (candidate == null) return previous
        if (previous == null || candidate < previous) return candidate
        return previous
    }

    private fun onSample(sample: Wt9011Sample) {
        val now = SystemClock.elapsedRealtime()
        lastSampleAt = now
        if (noDataLogged) {
            noDataLogged = false
            _state.value = _state.value.copy(
                status = if (_state.value.calibrated) Wt9011Status.READY else Wt9011Status.CALIBRATING
            )
        }

        if (framesWindowStart == 0L) framesWindowStart = now
        framesWindowCount++
        if (now - framesWindowStart >= 1_000L) {
            val hz = (framesWindowCount * 1_000L / (now - framesWindowStart)).toInt()
            framesWindowStart = now
            framesWindowCount = 0
            if (_state.value.hz != hz) {
                _state.value = _state.value.copy(hz = hz)
            }
        }

        val reading = tiltWatch.feed(
            angleXDegrees = sample.angleX,
            angleYDegrees = sample.angleY,
            gyroDps = sample.gyroModuleDps,
            timestamp = now
        )
        if (reading.calibrated) {
            val lateral = reading.axisXDegrees
            val pitch = reading.axisYDegrees
            if (lateral != null && pitch != null) {
                runCatching { onLeanSample?.invoke(now, lateral, pitch) }
            }
        }
        val levelStatus = when {
            !reading.calibrated -> Wt9011Status.CALIBRATING
            else -> Wt9011Status.READY
        }
        val lateralAbs = reading.axisXDegrees?.let { abs(it) }
        val newLevel = when {
            lateralAbs == null -> 0
            lateralAbs >= tiltWatch.thresholdDegrees -> 2
            lateralAbs >= tiltWatch.thresholdDegrees - Wt9011State.YELLOW_BAND_DEGREES -> 1
            else -> 0
        }
        val current = _state.value
        if (reading.calibrated && !current.calibrated) {
            maxAxisX = reading.axisXDegrees
            minAxisX = reading.axisXDegrees
            maxAxisY = reading.axisYDegrees
            minAxisY = reading.axisYDegrees
        } else {
            maxAxisX = maxValue(maxAxisX, reading.axisXDegrees)
            minAxisX = minValue(minAxisX, reading.axisXDegrees)
            maxAxisY = maxValue(maxAxisY, reading.axisYDegrees)
            minAxisY = minValue(minAxisY, reading.axisYDegrees)
        }
        val shouldPublish = now - lastUiPublishAt >= 200L ||
            reading.calibrated != current.calibrated ||
            newLevel != current.tiltLevel ||
            reading.pitchAlert != current.pitchAlert ||
            levelStatus != current.status
        if (reading.pitchAlert && !current.pitchAlert) {
            val pitch = reading.axisYDegrees ?: 0f
            logIfMonitoring(
                "CABECEO PELIGROSO: ${pitch.toInt()} grados " +
                    "(umbral ${tiltWatch.pitchThresholdDegrees.toInt()} grados)"
            )
        }
        if (shouldPublish) {
            lastUiPublishAt = now
            _state.value = current.copy(
                status = levelStatus,
                detail = if (reading.calibrated) {
                    "Enlace correcto; inclinacion lateral y cabeceo en vivo"
                } else {
                    "Calibrando: deja la moto quieta y vertical"
                },
                axisXDegrees = reading.axisXDegrees,
                axisYDegrees = reading.axisYDegrees,
                pitchAlert = reading.pitchAlert,
                maxAxisXDegrees = maxAxisX,
                minAxisXDegrees = minAxisX,
                maxAxisYDegrees = maxAxisY,
                minAxisYDegrees = minAxisY,
                sensorAngleXDegrees = sample.angleX,
                sensorAngleYDegrees = sample.angleY,
                sensorAngleZDegrees = sample.angleZ,
                yawDegrees = Wt9011Parser.headingFromYaw(sample.angleZ),
                calibrated = reading.calibrated,
                frames = parser.frames,
                updatedAtMs = System.currentTimeMillis()
            )
        }

        if (reading.triggered) {
            if (!fallEmitted && monitoring && _state.value.enabled) {
                fallEmitted = true
                val fall = Wt9011Fall(
                    leanDegrees = reading.axisXDegrees ?: 0f,
                    thresholdDegrees = tiltWatch.thresholdDegrees
                )
                onFall?.invoke(fall)
            }
        } else {
            fallEmitted = false
        }
    }
}
