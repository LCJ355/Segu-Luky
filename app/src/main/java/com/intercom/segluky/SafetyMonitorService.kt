package com.intercom.segluky

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

class SafetyMonitorService : Service(), SensorEventListener, LocationListener {
    private lateinit var sensorManager: SensorManager
    private lateinit var locationManager: LocationManager
    private lateinit var wakeScreenController: WakeScreenController
    private lateinit var runtimeRepository: SafetyRuntimeRepository
    private lateinit var countdownWakeLock: PowerManager.WakeLock
    private lateinit var alarmManager: AlarmManager
    private lateinit var detector: AccidentDetector

    private var toneGenerator: ToneGenerator? = null
    private var primaryMotionSensor: Sensor? = null
    private var gyroscopeSensor: Sensor? = null
    private var gyroscopeRegistered = false
    /** Ultimo giro leido, para que cada muestra de movimiento lo lleve encima. */
    private val gyroHold = ImpactGyroHold()
    private var gravitySensor: Sensor? = null
    private var sensorsRegistered = false
    private var locationUpdatesRegistered = false
    private var monitoringEnabled = false
    private var wasMonitoringBeforeEmergency = false
    private var runtimeLoaded = false
    private var foregroundMode = ForegroundMode.NONE
    private var currentLocationIntervalMs = LOCATION_INTERVAL_INITIAL_MS
    private var currentLocationMinDistanceM = 0f

    private var lastSpeed: Float? = null
    private var lastSpeedAt: Long? = null
    private var lastAccuracy: Float? = null
    private var lastQualifiedLocation: Location? = null
    private var lastQualifiedLocationAt: Long? = null
    private var lastQualifiedLocationWallTime: Long? = null
    /** Seguimiento de ubicacion del ultimo SOS ([SosLocationFollowUp]). */
    private var locationFollowUp: SosLocationFollowUpState? = null
    private var locationFollowUpLoaded = false
    private var lastSensorEventAt: Long? = null
    private var sensorRegisteredAt: Long? = null
    private var sensorAccuracyReliable = true
    private var sensorDescription = "Sensor pendiente"
    private var orientationAccuracyReliable = true
    private var orientationConfigured = false
    /** Perfil de vehiculo con el que arranco el monitor. */
    private var vehicleProfile = VehicleProfile.PHONE
    /** Ultimo veredicto bache/accidente (solo informativo en esta version). */
    private var lastImpact: ImpactAssessment? = null
    /** Ancho del ultimo golpe contado, en ms; 0 si no se midio. */
    private var lastHitWidthMs = 0L
    /** Ritmo de los ultimos golpes, para no confundir un tramo de badenes con un choque. */
    private val impactPeriodicity = ImpactPeriodicity()
    /** Instante del golpe que se esta siguiendo, para que un hito tardio no se cuele en otro. */
    private var sequenceHitAtMs = 0L
    private var orientationGateActive = false
    private var orientationDescription = "Orientacion desactivada"
    private var orientationCalibrated = false
    private var orientationTiltDegrees: Float? = null
    private var startingOrientationFall = false
    private val fallOrientationDetector = FallOrientationDetector(
        tiltThresholdDegrees = AccidentDetector.FALL_TILT_THRESHOLD_DEGREES,
        sustainedDurationMs = FALL_SUSTAINED_TILT_MS,
        calibrationDurationMs = FALL_CALIBRATION_MS
    )
    private var gravityAttitudeSensor: Sensor? = null
    private var uprightAbortCounter = 0
    private var voiceMonitor: VoiceKeywordMonitor? = null
    private var escalationActive = false
    private var telephonyRegistered = false
    private var currentCallOffhookAt: Long? = null
    /** True while a placed call has not reported OFFHOOK yet. */
    private var awaitingCallOffhook = false
    /** Elapsed time of the last `placeEmergencyCall`, used to spot stale IDLE callbacks. */
    private var callPlacedAt: Long? = null
    private var dispatchInProgress = false
    private var dispatchWatchdogStartedAt: Long? = null
    /** Instante de inicio del recorrido que se cerrara 30 s despues de lanzar el SOS. */
    private var rideStopAtSosStartedAt: Long? = null
    private val stopRideAfterSos = Runnable {
        val expectedStart = rideStopAtSosStartedAt ?: return@Runnable
        rideStopAtSosStartedAt = null
        val currentStart = RideRecorder.state.value.startedAtElapsedMs
        if (!RideRecorder.isRecording || currentStart != expectedStart) return@Runnable
        stopRideRecording(closedBySos = true)
    }
    private var exactAlarmFallbackLogged = false
    /** Un solo hilo de entrega a la vez: la cola del bot de Telegram es compartida. */
    private val telegramWorkerRunning = AtomicBoolean(false)
    private var telegramRetry: Runnable? = null

    private val callStateListener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            if (!escalationActive) return
            when (state) {
                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    awaitingCallOffhook = false
                    if (currentCallOffhookAt == null) {
                        currentCallOffhookAt = SystemClock.elapsedRealtime()
                    }
                }
                TelephonyManager.CALL_STATE_IDLE -> onCallEnded()
                TelephonyManager.CALL_STATE_RINGING -> Unit
            }
        }
    }
    private var countdownEndsAt: Long? = null
    private var countdownEndsAtWallTime: Long? = null
    private var countdownReason = ""
    private var activeEventId: String? = null
    private var nextBeepAt: Long? = null
    private var lastSnapshotUpdateAt = 0L
    private var lastNotificationUpdateAt = 0L
    private var lastNotificationText: String? = null
    private var lastMovementUpdateAt = 0L
    private var lastPublishedMovementLevel = Int.MIN_VALUE
    private var lastPublishedMovementG = Int.MIN_VALUE
    /** Perfil aprendido de este movil: umbral efectivo y frecuencia de muestreo. */
    private lateinit var adaptive: AdaptiveSensitivity
    private val speedSamplingPolicy = SpeedSamplingPolicy()
    private var lastAdaptiveMergeAt = 0L
    private var lastAdaptivePublishAt = 0L
    private var lastAdaptivePublishKey = Int.MIN_VALUE
    private var lastRuntimeSyncAt = 0L
    private var lastSyncedValidationStart: Long? = null
    private var lastSyncedImmobileSince: Long? = null
    private var lastTelemetryUpdateAt = 0L
    private var movementLevel = 0f
    private var tickerRunning = false
    private var lastPersistedRuntime: PersistedSafetyRuntime? = null
    private var backgroundStartRequestCode = 0

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        wakeScreenController = WakeScreenController(this)
        runtimeRepository = SafetyRuntimeRepository(this)
        countdownWakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Segu-Luky:SosCountdown")
            .apply { setReferenceCounted(false) }
        toneGenerator = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 100) }.getOrNull()

        detector = AccidentDetector(
            listener = object : AccidentDetector.Listener {
                override fun onValidationStarted(startedAt: Long, fromPromotion: Boolean) {
                    if (activeEventId == null) activeEventId = UUID.randomUUID().toString()
                    // Clasificacion bache/accidente: por ahora solo se mide. El veredicto
                    // va al registro y al snapshot; no cambia cuando salta el SOS.
                    // Si la validacion viene del rescate de bolsillo no hay golpe que
                    // clasificar: el impacto quedo 15 s atras y medir la muestra de
                    // ahora inventaria un choque y ensuciaria el ritmo de badenes.
                    if (!fromPromotion) assessImpact(startedAt)
                    SafetyStateStore.update {
                        it.copy(
                            phase = SafetyPhase.VALIDATING,
                            detail = if (startingOrientationFall) {
                                "Validando golpe y caida confirmada"
                            } else {
                                "Validando posible impacto"
                            },
                            validationStartedAt = startedAt,
                            immobileSince = detector.runtimeState().immobileSince,
                            countdownEndsAt = null
                        )
                    }
                    SafetyStateStore.log(
                        if (startingOrientationFall) "Caida confirmada; validacion iniciada" else "Validacion iniciada"
                    )
                    syncGyroscopeListener()
                    adaptive.onEvent(SystemClock.elapsedRealtime())
                    persistRuntime()
                }

                override fun onValidationExpired() {
                    activeEventId = null
                    countdownReason = ""
                    SafetyStateStore.update {
                        it.copy(
                            phase = SafetyPhase.MONITORING,
                            detail = "Validacion descartada por tiempo maximo",
                            validationStartedAt = null,
                            immobileSince = null,
                            countdownEndsAt = null
                        )
                    }
                    SafetyStateStore.log("Validacion descartada; no se detecto inmovilidad continua")
                    syncGyroscopeListener()
                    persistRuntime()
                }

                override fun onAutomaticEmergency() {
                    beginCountdown("impacto e inmovilidad durante 5 min")
                }

                override fun onManualEmergency(reason: String) {
                    beginCountdown(reason)
                }

                override fun onExternalEmergency(reason: String) {
                    beginCountdown(reason)
                }

                override fun onVibrationDetected() {
                    // A screen that lights up on every strong bump is the single
                    // most expensive reaction available. It is only justified when
                    // the hit is being treated as a possible crash, so the rider
                    // can see and cancel the SOS.
                    val phase = detector.runtimeState().phase
                    if (phase != SafetyPhase.FALL_CANDIDATE && phase != SafetyPhase.COUNTDOWN) return
                    wakeScreenController.wakeFor(CANDIDATE_SCREEN_WAKE_MS)
                    SafetyStateStore.log("Movimiento fuerte detectado; pantalla activada")
                }

                override fun onMotionDetected() {
                    SafetyStateStore.update {
                        it.copy(detail = "Movimiento detectado; validacion reiniciada")
                    }
                }

                override fun onFallCandidateArmed() {
                    SafetyStateStore.update {
                        it.copy(
                            phase = SafetyPhase.FALL_CANDIDATE,
                            detail = "POSIBLE CAIDA: golpe detectado, verificando inclinacion..."
                        )
                    }
                    SafetyStateStore.log(
                        "Golpe detectado (pico ${formatG(detector.lastHitPeakG)} g, " +
                            "umbral ${formatG(detector.effectiveSensitivityG)} g); " +
                            "esperando caida confirmada (inclinacion 55 grados / 4 s)"
                    )
                    adaptive.onEvent(SystemClock.elapsedRealtime())
                    // The candidate is the only phase where the rider can still
                    // cancel before the countdown, so make it visible immediately.
                    wakeScreenController.wakeFor(CANDIDATE_SCREEN_WAKE_MS)
                    // Speed and tilt confirmation need fresh fixes during the
                    // 15 s candidate window.
                    setLocationUpdateInterval(LOCATION_INTERVAL_VALIDATION_MS, 0f)
                    // The monitor heartbeat is slow, so surface the candidate now.
                    syncGyroscopeListener()
                    updateNotification(force = true)
                }

                override fun onFallCandidateExpired() {
                    SafetyStateStore.update {
                        it.copy(
                            phase = SafetyPhase.MONITORING,
                            detail = "Golpe sin caida; monitor rearmado",
                            validationStartedAt = null,
                            immobileSince = null,
                            countdownEndsAt = null
                        )
                    }
                    SafetyStateStore.log("Golpe sin caida confirmada; monitor rearmado")
                    syncGyroscopeListener()
                    restoreLocationInterval()
                    persistRuntime()
                    updateNotification(force = true)
                }

                override fun onFallCandidateAborted() {
                    SafetyStateStore.update {
                        it.copy(
                            phase = SafetyPhase.MONITORING,
                            detail = "Caida descartada: el movil volvio a vertical",
                            validationStartedAt = null,
                            immobileSince = null,
                            countdownEndsAt = null
                        )
                    }
                    SafetyStateStore.log("Caida descartada; monitor rearmado")
                    syncGyroscopeListener()
                    restoreLocationInterval()
                    persistRuntime()
                    updateNotification(force = true)
                }

                override fun onFallCandidatePromotedToValidation() {
                    SafetyStateStore.update {
                        it.copy(
                            phase = SafetyPhase.VALIDATING,
                            detail = "Golpe a velocidad sin inclinacion: vigilando inmovilidad"
                        )
                    }
                    SafetyStateStore.log(
                        "Caida sin inclinacion (movil en el bolsillo): golpe a " +
                            "${formatG(detector.lastHitPeakG)} g, se vigila la inmovilidad"
                    )
                    syncGyroscopeListener()
                    setLocationUpdateInterval(LOCATION_INTERVAL_VALIDATION_MS, 0f)
                    persistRuntime()
                    updateNotification(force = true)
                }
            },
            now = { SystemClock.elapsedRealtime() }
        )
        detector.setGolpeSensitivity(loadSensitivity(this))
        vehicleProfile = loadVehicleProfile(this)
        SafetyStateStore.update { it.copy(vehicleProfile = vehicleProfile) }
        adaptive = AdaptiveSensitivity(
            mode = loadAdaptationWindowMode(this),
            initialProfile = loadDeviceProfile(this)
        )
        adaptive.setUserSensitivity(loadSensitivity(this))
        detector.setAdaptiveFloor(adaptive.effectiveThresholdG)
        orientationConfigured = loadFallOrientationGate(this)
        detector.setFallOrientationGateEnabled(orientationConfigured)
        voiceMonitor = VoiceKeywordMonitor(
            onKeyword = ::runOnVoiceKeyword,
            onState = { levelDb, recognizing, detail ->
                SafetyStateStore.update {
                    it.copy(
                        voiceLevelDb = levelDb,
                        voiceRecognizing = recognizing,
                        voiceDetail = detail
                    )
                }
            }
        )
        Wt9011Controller.refreshSettings(this)
        Wt9011Controller.onFall = ::onExternalFall
        Wt9011Controller.onLeanSample = ::onLeanSample
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        loadRuntimeOnce()

        when (intent?.action) {
            ACTION_START -> {
                if (!resumePendingDispatchIfAny()) resumePersistedStateOrStartMonitoring()
            }
            ACTION_CONFIRM -> {
                if (ensureEmergencyForeground() && !detector.confirm("confirmacion manual")) {
                    SafetyStateStore.log("Confirmacion ignorada: la cuenta atras ya esta activa")
                }
            }
            ACTION_CANCEL -> {
                if (ensureForegroundForCurrentState()) cancelActiveEvent()
            }
            ACTION_STOP -> stopMonitoringAndService()
            ACTION_START_RIDE -> startRideFromIntent()
            ACTION_STOP_RIDE -> stopRideFromIntent()
            ACTION_ALARM_COMPLETE -> {
                val restoredEnd = restoredCountdownEnd()
                if (restoredEnd == null) {
                    if (!resumePendingDispatchIfAny()) {
                        if (monitoringEnabled) {
                            // A duplicated backup alarm must never tear down a
                            // healthy monitor or an in-flight delivery.
                            if (!sensorsRegistered) activateMonitoring(preserveDetectorState = true)
                            SafetyStateStore.log("Alarma SOS duplicada ignorada")
                        } else {
                            runtimeRepository.clearActiveState()
                            stopSelfResult(startId)
                        }
                    }
                } else if (startEmergencyForeground("Completando protocolo SOS")) {
                    countdownEndsAt = restoredEnd
                    if (monitoringEnabled && !sensorsRegistered) {
                        activateMonitoring(preserveDetectorState = true)
                    }
                    if (SystemClock.elapsedRealtime() >= restoredEnd) completeProtocol() else startTicker()
                }
            }
            ACTION_WHATSAPP_ADVANCE -> continueEmergencyDispatch()
            ACTION_DISPATCH_WATCHDOG -> handleDispatchWatchdog()
            ACTION_ESCALATE -> handleEscalationAlarm()
            ACTION_SET_SENSITIVITY -> {
                val g = intent.getFloatExtra(EXTRA_SENSITIVITY_G, Float.NaN)
                if (!monitoringEnabled && g.isFinite()) {
                    detector.setGolpeSensitivity(g)
                    adaptive.setUserSensitivity(g)
                    detector.setAdaptiveFloor(adaptive.effectiveThresholdG)
                }
            }
            ACTION_RELOAD_CONFIG -> {
                val wasOrientationConfigured = orientationConfigured
                vehicleProfile = loadVehicleProfile(this)
                if (vehicleProfile != VehicleProfile.MOTO && RideRecorder.isRecording) {
                    stopRideRecording()
                }
                SafetyStateStore.update { it.copy(vehicleProfile = vehicleProfile) }
                orientationConfigured = loadFallOrientationGate(this)
                val sensitivity = loadSensitivity(this)
                detector.setFallOrientationGateEnabled(orientationConfigured)
                detector.setGolpeSensitivity(sensitivity)
                adaptive.setUserSensitivity(sensitivity)
                adaptive.setMode(loadAdaptationWindowMode(this), SystemClock.elapsedRealtime())
                detector.setAdaptiveFloor(adaptive.effectiveThresholdG)
                if (monitoringEnabled && foregroundMode != ForegroundMode.NONE) {
                    val registered = primaryMotionSensor
                    val needsRebind = registered == null ||
                        registered.maximumRange < sensitivity * AccidentDetector.STANDARD_GRAVITY
                    if (needsRebind) {
                        unregisterSensors()
                        registerSensors()
                    } else {
                        // Rebinding would discard the learned riding attitude and leave
                        // the fall gate uncalibrated for a few seconds mid-journey, so a
                        // settings change only refreshes the gate settings.
                        bindAttitudeGate(keepCalibration = wasOrientationConfigured == orientationConfigured)
                    }
                    restartVoiceMonitor()
                } else if (countdownEndsAt == null) {
                    // Satisfy the startForegroundService contract and stop right away.
                    if (startSpecialForeground("Configuracion aplicada")) {
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    }
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                SafetyStateStore.update {
                    it.copy(orientationDetail = orientationDescription)
                }
            }
            null -> {
                if (!resumePendingDispatchIfAny()) resumePersistedStateOrStop()
            }
        }

        return if (monitoringEnabled || countdownEndsAt != null || dispatchInProgress ||
            RideRecorder.isRecording
        ) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        // DETENER MONITOR usa stopService, asi que aqui tambien se guarda lo aprendido:
        // si no, el perfil y el pico del viaje se perderian en cada parada normal.
        if (monitoringEnabled || detector.currentPhase != SafetyPhase.STOPPED) {
            saveDeviceProfile(this, adaptive.mergeIntoProfile())
            saveRidePeak(this, detector.ridePeakG)
        }
        stopTicker()
        window.removeCallbacksAndMessages(null)
        rideStopAtSosStartedAt = null
        if (RideRecorder.isRecording) {
            RideRecorder.stop()
        }
        Wt9011Controller.onFall = null
        Wt9011Controller.onLeanSample = null
        Wt9011Controller.setMonitoring(this, false)
        ObdLinkController.disconnect()
        unregisterSensors()
        removeLocationUpdates()
        releaseCountdownWakeLock()
        stopVoiceMonitor()
        escalationActive = false
        cancelEscalationAlarm()
        cancelDispatchWatchdog()
        clearCallTracking()
        unregisterTelephonyListener()
        toneGenerator?.release()
        toneGenerator = null
        wakeScreenController.release()
        // The foreground notification goes away with the service, but the sticky
        // emergency alert (id 1002) would survive as an undismissable leftover.
        getSystemService(NotificationManager::class.java).cancel(EMERGENCY_ALERT_NOTIFICATION_ID)
        SafetyStateStore.reset()
        super.onDestroy()
    }

    /**
     * Condicion independiente del sensor externo. No compite con el movil:
     * cualquier otra condicion sigue pudiendo disparar y, si ya hay cuenta
     * atras, esta se ignora.
     */
    private fun onExternalFall(fall: Wt9011Fall) {
        if (!monitoringEnabled) return
        if (detector.currentPhase == SafetyPhase.COUNTDOWN) return
        if (countdownEndsAt != null ||
            dispatchInProgress ||
            EmergencyDispatchRepository(this).load() != null
        ) {
            SafetyStateStore.log("Vuelco ignorado: SOS o envio en curso")
            return
        }
        val lean = "${fall.leanDegrees.toInt()} grados"
        val threshold = "${fall.thresholdDegrees.toInt()} grados"
        SafetyStateStore.log(
            "VUELCO DETECTADO POR SENSOR EXTERNO: inclinacion lateral $lean (umbral $threshold)"
        )
        if (!ensureEmergencyForeground()) {
            SafetyStateStore.log("Vuelco detectado, pero Android no dejo preparar el SOS")
            return
        }
        if (!detector.confirmExternalFall("vuelco: sensor externo $lean")) {
            SafetyStateStore.log("Vuelco ignorado: la cuenta atras ya esta activa")
        }
    }

    /** Muestra del WT9011 para el perfil; el grabador la ignora si no graba. */
    private fun onLeanSample(timestampMs: Long, leanDegrees: Float, pitchDegrees: Float) {
        RideRecorder.onLean(timestampMs, leanDegrees, pitchDegrees)
    }

    private fun startRideFromIntent() {
        if (vehicleProfile != VehicleProfile.MOTO) {
            refuseRide("Recorrido no iniciado: solo esta disponible en MOTO")
            return
        }
        if (countdownEndsAt != null || dispatchInProgress ||
            (detector.currentPhase != SafetyPhase.STOPPED &&
                detector.currentPhase != SafetyPhase.MONITORING)
        ) {
            refuseRide("Recorrido no iniciado: hay un evento de seguridad activo")
            return
        }
        // El servicio pudo recibir el intent con el monitor apagado. En ese caso
        // se comprueba el sensor de vista previa antes de arrancar: al activar el
        // monitor el WT9011 vuelve a calibrar y no se puede exigir READY aqui.
        val wasMonitoring = monitoringEnabled
        if (!Wt9011Controller.state.value.functional) {
            refuseRide("Recorrido no iniciado: WT9011 no conectado, sin datos o sin calibrar")
            return
        }
        if (!monitoringEnabled) {
            if (!resumePendingDispatchIfAny()) resumePersistedStateOrStartMonitoring()
        }
        if (!monitoringEnabled) {
            refuseRide("Recorrido no iniciado: el monitor no arranco")
            return
        }
        if (countdownEndsAt != null || dispatchInProgress ||
            (detector.currentPhase != SafetyPhase.STOPPED &&
                detector.currentPhase != SafetyPhase.MONITORING)
        ) {
            refuseRide("Recorrido no iniciado: hay un evento de seguridad activo")
            return
        }
        if (wasMonitoring && !Wt9011Controller.state.value.functional) {
            refuseRide("Recorrido no iniciado: el WT9011 dejo de responder")
            return
        }
        if (!RideRecorder.start(this)) {
            refuseRide("Recorrido no iniciado: no se pudo abrir el CSV")
            return
        }
        // Si el GPS ya estaba activo, el fix reciente sirve como inicio aunque
        // el primer callback nuevo tarde un segundo en llegar.
        val seedFix = lastQualifiedLocation
        val seedFixAt = lastQualifiedLocationAt
        if (seedFix != null && seedFixAt != null) {
            val age = SystemClock.elapsedRealtime() - seedFixAt
            if (age in 0..RIDE_START_LOCATION_MAX_AGE_MS) {
                RideRecorder.onLocation(seedFix.latitude, seedFix.longitude)
            }
        }
        window.removeCallbacks(stopRideAfterSos)
        rideStopAtSosStartedAt = null
        restartLocationUpdates()
        updateNotification(force = true)
        SafetyStateStore.log("Recorrido iniciado")
    }

    private fun stopRideFromIntent() {
        if (RideRecorder.isRecording) {
            stopRideRecording()
            return
        }
        // Si el servicio se desperto solo para un STOP sin grabacion, cumple el
        // contrato de startForeground y cierra.
        if (!monitoringEnabled) {
            if (startSpecialForeground("Recorrido detenido")) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            stopSelf()
        }
    }

    private fun stopRideRecording(closedBySos: Boolean = false) {
        window.removeCallbacks(stopRideAfterSos)
        rideStopAtSosStartedAt = null
        RideRecorder.stop(closedBySos)
        // Tras un SOS no hace falta reenganchar los proveedores: basta con
        // devolver el intervalo normal, salvo que ya haya otro evento de
        // seguridad en curso.
        if (monitoringEnabled) {
            if (closedBySos) {
                val phase = detector.currentPhase
                val emergency = phase == SafetyPhase.COUNTDOWN ||
                    phase == SafetyPhase.VALIDATING ||
                    phase == SafetyPhase.FALL_CANDIDATE
                if (!emergency) restoreLocationInterval()
            } else {
                restartLocationUpdates()
            }
        }
        updateNotification(force = true)
        val error = RideRecorder.state.value.error
        if (error.isNullOrBlank()) {
            SafetyStateStore.log(
                if (closedBySos) {
                    "SOS: recorrido guardado 30 s despues del aviso"
                } else {
                    "Recorrido guardado"
                }
            )
        } else {
            SafetyStateStore.log("Recorrido: $error")
        }
    }

    /**
     * Cierra el recorrido 30 s despues de que termina la cuenta atras y el SOS
     * empieza a avisar. Si la cuenta atras se cancela antes, no se programa y la
     * grabacion sigue. El retraso deja en el CSV el golpe y lo que ocurre justo
     * despues, sin alargar la grafica con la moto ya parada.
     */
    private fun scheduleRideStopAfterSos() {
        window.removeCallbacks(stopRideAfterSos)
        rideStopAtSosStartedAt = null
        if (!RideRecorder.isRecording) return
        val startedAt = RideRecorder.state.value.startedAtElapsedMs ?: return
        rideStopAtSosStartedAt = startedAt
        window.postDelayed(stopRideAfterSos, RIDE_STOP_AFTER_SOS_MS)
        SafetyStateStore.log("SOS lanzado; el recorrido se cerrara en 30 s")
    }

    /**
     * Cierra una peticion que no puede grabar. Si el servicio no estaba activo,
     * hay que llamar a startForeground igualmente y apagarlo: Android no perdona
     * un startForegroundService que no llega a mostrar su notificacion.
     */
    private fun refuseRide(reason: String) {
        SafetyStateStore.log(reason)
        if (!monitoringEnabled) {
            if (startSpecialForeground("Recorrido no iniciado")) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            stopSelf()
        }
    }

    /** Recalcula el intervalo de GPS: 1 Hz mientras se graba, 20 s si no. */
    private fun restartLocationUpdates() {
        if (!canUsePreciseLocation()) return
        if (locationUpdatesRegistered) removeLocationUpdates()
        requestLocationUpdates()
    }

    /** Vuelve al intervalo que toque tras cerrar una validacion o un SOS. */
    private fun restoreLocationInterval() {
        if (!locationUpdatesRegistered) {
            if (canUsePreciseLocation()) requestLocationUpdates()
            return
        }
        if (RideRecorder.isRecording) {
            setLocationUpdateInterval(LOCATION_INTERVAL_RIDE_MS, 0f)
        } else {
            setLocationUpdateInterval(LOCATION_INTERVAL_ROUTINE_MS, LOCATION_MIN_DISTANCE_ROUTINE_M)
        }
    }

    private fun runOnVoiceKeyword(word: String) {
        if (!monitoringEnabled) return
        if (countdownEndsAt != null || EmergencyDispatchRepository(this).load() != null) {
            SafetyStateStore.log("Voz ignorada: SOS o envio en curso")
            return
        }
        if (ensureEmergencyForeground() && !detector.confirm("voz: \"$word\"")) {
            SafetyStateStore.log("Voz ignorada: la cuenta atras ya esta activa")
        }
    }

    private fun restartVoiceMonitor() {
        val monitor = voiceMonitor ?: return
        val enabled = monitoringEnabled && loadVoiceKeywordsGate(this)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        monitor.start(this, enabled, hasMic)
        refreshForegroundType()
    }

    private fun stopVoiceMonitor() {
        voiceMonitor?.stop()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onSensorChanged(event: SensorEvent) {
        val eventTime = event.timestamp / 1_000_000L
        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY -> {
                detector.onGravitySensor(event.values[0], event.values[1], event.values[2], eventTime)
                if (orientationConfigured) {
                    onGravityAttitude(
                        event.values[0],
                        event.values[1],
                        event.values[2],
                        eventTime
                    )
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                lastSensorEventAt = eventTime
                val dynamicG = detector.onLinearAcceleration(
                    event.values[0],
                    event.values[1],
                    event.values[2],
                    eventTime
                )
                onMotionSample(dynamicG, eventTime)
                updateMovementLevel(
                    level = (dynamicG / AccidentDetector.MAX_SENSITIVITY_G).coerceIn(0f, 1f),
                    dynamicG = dynamicG
                )
                syncDetectorRuntime()
            }
            Sensor.TYPE_ACCELEROMETER -> {
                lastSensorEventAt = eventTime
                detector.onAccelerometer(
                    event.values[0],
                    event.values[1],
                    event.values[2],
                    eventTime
                )?.let { dynamicG ->
                    onMotionSample(dynamicG, eventTime)
                    updateMovementLevel(
                        level = (dynamicG / AccidentDetector.MAX_SENSITIVITY_G).coerceIn(0f, 1f),
                        dynamicG = dynamicG
                    )
                }
                syncDetectorRuntime()
            }
            Sensor.TYPE_GYROSCOPE -> {
                if (!gyroscopeRegistered) return
                detector.onGyroscope(event.values[0], event.values[1], event.values[2])
                gyroHold.update(eventTime, event.values[0], event.values[1], event.values[2])
                syncDetectorRuntime()
            }
        }
    }

    private fun onGravityAttitude(x: Float, y: Float, z: Float, timestamp: Long) {
        val reading = fallOrientationDetector.onGravity(x, y, z, timestamp)
        orientationCalibrated = reading.calibrated
        orientationTiltDegrees = reading.tiltDegrees
        if (reading.sustainedFall) {
            detector.onFallTilt(true, timestamp)
            return
        }
        if (detector.runtimeState().phase != SafetyPhase.FALL_CANDIDATE) {
            uprightAbortCounter = 0
            return
        }
        val tilt = reading.tiltDegrees
        if (reading.calibrated && tilt != null && tilt < AccidentDetector.FALL_UPRIGHT_ABORT_DEGREES) {
            uprightAbortCounter++
            if (uprightAbortCounter >= UPRIGHT_ABORT_SAMPLES) {
                uprightAbortCounter = 0
                detector.abortFallCandidate()
            }
        } else {
            uprightAbortCounter = 0
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        val reliable = accuracy != SensorManager.SENSOR_STATUS_UNRELIABLE
        if (sensor == gravitySensor) {
            // The attitude gate must fail closed: an unreliable gravity reading can
            // no longer confirm a fall, so the detector falls back to the plain
            // strong-hit rule instead of trusting a bad tilt.
            orientationAccuracyReliable = reliable
            setOrientationGateActive(
                orientationConfigured && orientationAccuracyReliable && gravityAttitudeSensor != null
            )
        }
        if (sensor != primaryMotionSensor) return
        sensorAccuracyReliable = reliable
        if (!sensorAccuracyReliable) {
            SafetyStateStore.update {
                it.copy(sensorAvailable = false, sensorDetail = "$sensorDescription: precision no fiable")
            }
        }
    }

    override fun onLocationChanged(location: Location) {
        val eventTime = location.elapsedRealtimeNanos / 1_000_000L
        val previousLocation = lastQualifiedLocation
        val previousLocationAt = lastQualifiedLocationAt
        val accuracy = location.accuracy.takeIf { location.hasAccuracy() && it.isFinite() }
        val qualifiedFix = accuracy != null && accuracy <= MAX_QUALIFIED_GPS_ACCURACY_METERS
        lastAccuracy = accuracy

        val speed = if (location.hasSpeed() && location.speed.isFinite() && location.speed >= 0f) {
            location.speed * 3.6f
        } else {
            null
        }
        val speedQualified = speed != null &&
            (!location.hasSpeedAccuracy() || location.speedAccuracyMetersPerSecond <= MAX_SPEED_ACCURACY_MS)

        if (qualifiedFix) {
            lastQualifiedLocation = Location(location)
            lastQualifiedLocationAt = eventTime
            lastQualifiedLocationWallTime = System.currentTimeMillis()
            if (speedQualified) {
                lastSpeed = speed
                lastSpeedAt = eventTime
            }
            maybeSendLocationFollowUp(location)
        }
        if (RideRecorder.isRecording) {
            if (speedQualified && speed != null) {
                RideRecorder.onSpeed(eventTime, speed)
            }
            if (qualifiedFix) {
                RideRecorder.onLocation(location.latitude, location.longitude)
            }
            if (qualifiedFix && previousLocation != null && previousLocationAt != null) {
                val deltaMs = eventTime - previousLocationAt
                if (deltaMs in 0..MAX_RIDE_LOCATION_GAP_MS) {
                    val deltaM = previousLocation.distanceTo(location).toDouble()
                    if (deltaM.isFinite()) {
                        RideRecorder.onDistance(deltaM)
                    }
                }
            }
        }
        detector.onLocation(
            speedKmh = speed.takeIf { speedQualified },
            timestamp = eventTime,
            qualifiedFix = qualifiedFix
        )
        if (qualifiedFix && countdownEndsAt == null && !RideRecorder.isRecording &&
            (currentLocationIntervalMs != LOCATION_INTERVAL_ROUTINE_MS ||
                currentLocationMinDistanceM != LOCATION_MIN_DISTANCE_ROUTINE_M)
        ) {
            setLocationUpdateInterval(LOCATION_INTERVAL_ROUTINE_MS, LOCATION_MIN_DISTANCE_ROUTINE_M)
        }
        // The location is only persisted when the change is meaningful, so this
        // stays cheap even though GPS callbacks are frequent.
        persistRuntime()
        publishTelemetry(eventTime, force = true)
    }

    override fun onProviderDisabled(provider: String) {
        if (provider != LocationManager.GPS_PROVIDER) return
        lastQualifiedLocation = null
        lastQualifiedLocationAt = null
        lastQualifiedLocationWallTime = null
        lastSpeedAt = null
        lastSpeed = null
        detector.clearLocation()
        removeLocationUpdates()
        if (monitoringEnabled) {
            startSpecialForeground("Monitor activo; GPS desactivado")
            // The network provider may still be enabled; dropping every location
            // callback just because GPS was turned off also loses speed and the
            // last useful map fix.
            if (hasPreciseLocationPermission(this)) requestLocationUpdates()
        }
        SafetyStateStore.update {
            it.copy(
                gpsAvailable = false,
                gpsFixAgeSeconds = null,
                speedKmh = null,
                detail = "GPS desactivado"
            )
        }
    }

    override fun onProviderEnabled(provider: String) {
        if (provider != LocationManager.GPS_PROVIDER || !monitoringEnabled) return
        if (hasPreciseLocationPermission(this)) {
            startLocationForeground("Monitor de seguridad activo")
            requestLocationUpdates()
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit

    private fun loadRuntimeOnce() {
        if (runtimeLoaded) return
        val runtime = runtimeRepository.load()
        monitoringEnabled = runtime.monitoringEnabled
        countdownEndsAt = runtime.countdownEndsAt
        countdownEndsAtWallTime = runtime.countdownEndsAtWallTime
        countdownReason = runtime.countdownReason
        activeEventId = runtime.eventId
        if (runtime.latitude != null && runtime.longitude != null) {
            lastQualifiedLocation = Location(LocationManager.GPS_PROVIDER).apply {
                latitude = runtime.latitude
                longitude = runtime.longitude
                runtime.locationAccuracyMeters?.let {
                    accuracy = it
                }
            }
            lastQualifiedLocationWallTime = runtime.locationWallTime
            val wallAge = runtime.locationWallTime?.let { System.currentTimeMillis() - it }
            if (wallAge != null && wallAge in 0..MAP_LINK_LOCATION_WINDOW_MS) {
                lastQualifiedLocationAt = SystemClock.elapsedRealtime() - wallAge
            }
        }
        detector.restoreRuntime(
            AccidentDetector.RuntimeState(
                phase = runtime.phase,
                validationStartedAt = runtime.validationStartedAt,
                immobileSince = runtime.immobileSince
            )
        )
        lastPersistedRuntime = runtime
        runtimeLoaded = true
    }

    /**
     * A delivery pipeline can outlive the process. When the service starts again
     * (user, START_STICKY, alarm or accessibility advance) the pending dispatch
     * must take priority over a plain monitor resume.
     */
    private fun resumePendingDispatchIfAny(): Boolean {
        val dispatch = EmergencyDispatchRepository(this).load() ?: return false
        if (runtimeRepository.wasEventCompleted(dispatch.eventId)) {
            EmergencyDispatchRepository(this).clear()
            // Un evento ya cerrado no debe dejar avisos de Telegram en la cola.
            TelegramBotOutbox(this).clearEvent(dispatch.eventId)
            return false
        }
        if (monitoringEnabled && !sensorsRegistered) {
            activateMonitoring(preserveDetectorState = true)
        }
        if (!startEmergencyForeground("Reanudando avisos SOS")) return false
        dispatchInProgress = true
        SafetyStateStore.update {
            it.copy(dispatchInProgress = true, detail = "Reanudando avisos SOS pendientes")
        }
        scheduleDispatchWatchdog(DISPATCH_WATCHDOG_INITIAL_MS)
        // Un SOS interrumpido puede dejar avisos de Telegram a medias: se reintentan.
        processTelegramBotOutbox()
        continueEmergencyDispatch()
        return true
    }

    private fun resumePersistedStateOrStartMonitoring() {
        if (hasPersistedActiveState()) {
            resumePersistedStateOrStop()
        } else {
            activateMonitoring(preserveDetectorState = false)
        }
    }

    private fun resumePersistedStateOrStop() {
        val end = restoredCountdownEnd()
        countdownEndsAt = end
        if (end != null) {
            if (!startEmergencyForeground("Cuenta atras SOS recuperada")) {
                failAndStop("No se pudo recuperar la cuenta atras SOS")
                return
            }
            if (monitoringEnabled) activateMonitoring(preserveDetectorState = true)
            startTicker()
            publishRestoredCountdown(end)
            if (SystemClock.elapsedRealtime() >= end) completeProtocol()
            return
        }

        if (monitoringEnabled) {
            if (!activateMonitoring(preserveDetectorState = true)) {
                runtimeRepository.clearActiveState()
            }
        } else {
            stopSelf()
        }
    }

    private fun hasPersistedActiveState(): Boolean =
        countdownEndsAt != null ||
            (monitoringEnabled && detector.runtimeState().phase == SafetyPhase.VALIDATING)

    private fun ensureMonitoringForeground(): Boolean {
        if (monitoringEnabled && foregroundMode != ForegroundMode.NONE) return true
        return activateMonitoring(preserveDetectorState = detector.runtimeState().phase == SafetyPhase.VALIDATING)
    }

    private fun canUsePreciseLocation(): Boolean =
        hasPreciseLocationPermission(this) && isGpsProviderEnabled(this)

    private fun ensureEmergencyForeground(): Boolean {
        if (foregroundMode != ForegroundMode.NONE) return true
        wasMonitoringBeforeEmergency = monitoringEnabled
        if (!startEmergencyForeground("Preparando cuenta atras SOS")) {
            failAndStop("No se pudo iniciar la cuenta atras SOS")
            return false
        }
        startTicker()
        return true
    }

    private fun ensureForegroundForCurrentState(): Boolean {
        if (foregroundMode != ForegroundMode.NONE) return true
        return if (countdownEndsAt != null) {
            startEmergencyForeground("Cuenta atras SOS activa").also { if (it) startTicker() }
        } else if (monitoringEnabled) {
            activateMonitoring(preserveDetectorState = true)
        } else {
            false
        }
    }

    private fun activateMonitoring(preserveDetectorState: Boolean): Boolean {
        val started = if (canUsePreciseLocation()) {
            // Starting a location foreground service from the background is
            // restricted on modern Android. A special-use service still keeps
            // the motion monitor alive, just without live GPS.
            startLocationForeground("Monitor de seguridad activo") ||
                startSpecialForeground("Monitor activo; GPS no disponible")
        } else {
            startSpecialForeground("Monitor activo; GPS no disponible")
        }
        if (!started) {
            failAndStop("Android no permitio iniciar el monitor")
            return false
        }

        monitoringEnabled = true
        runtimeRepository.setMonitoringRequested(true)
        // El sensor de vuelco solo existe en MODO MOTO. En COCHE o MOVIL se
        // desconecta para no gastar bateria ni dejar una condicion que no toca.
        if (vehicleProfile == VehicleProfile.MOTO) {
            Wt9011Controller.setMonitoring(this, true)
        } else {
            Wt9011Controller.setMonitoring(this, false)
        }
        // En coche se intenta enlazar con el adaptador al arrancar el monitor; si no
        // hay adaptador o falla, la app sigue con el movil y el GPS (el fallo queda
        // en la tarjeta del coche, nunca en el camino del SOS).
        if (vehicleProfile == VehicleProfile.CAR && ObdLinkController.isEnabled(this)) {
            val saved = ObdLinkController.savedDevice(this)
            if (saved.address.isNotBlank() && ObdLinkController.hasPermission(this)) {
                ObdLinkController.connect(this, saved)
            }
        }
        val dispatchPending = EmergencyDispatchRepository(this).load() != null
        if (countdownEndsAt == null) {
            // Una cuenta atras persistida que ya no se puede recuperar dejaba el
            // detector armado para siempre: el monitor seguia "activo" pero no
            // volvia a vigilar ni a disparar el SOS.
            detector.abandonOrphanedCountdown()
            countdownEndsAtWallTime = null
        }
        if (!preserveDetectorState ||
            (detector.runtimeState().phase == SafetyPhase.MONITORING && !dispatchPending)
        ) {
            detector.resumeMonitoring()
            activeEventId = null
            countdownReason = ""
        }
        // Viaje nuevo: se olvida el pico anterior y la ventana corta, pero no el perfil
        // aprendido del movil (eso es justo lo que se afina con el uso).
        detector.resetRidePeak()
        adaptive.resetWindow(SystemClock.elapsedRealtime())
        detector.setAdaptiveFloor(adaptive.effectiveThresholdG)
        saveRidePeak(this, 0f)
        registerSensors()
        if (!sensorsRegistered) {
            failAndStop("No hay un sensor de movimiento utilizable")
            return false
        }
        if (canUsePreciseLocation()) requestLocationUpdates()
        startTicker()
        restartVoiceMonitor()
        publishDetectorState(if (preserveDetectorState) "Estado de seguridad recuperado" else "")
        persistRuntime()
        SafetyStateStore.log("Servicio iniciado")
        return true
    }

    private fun registerSensors() {
        if (sensorsRegistered) return

        val linearWakeUp = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION, true)
        val accelerometerWakeUp = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
        val linear = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val requiredRange = loadSensitivity(this) * AccidentDetector.STANDARD_GRAVITY
        val candidates = listOfNotNull(linearWakeUp, accelerometerWakeUp, linear, accelerometer)
            .distinctBy { it.id }
        val ordered = candidates.filter { it.maximumRange >= requiredRange } +
            candidates.filter { it.maximumRange < requiredRange }
        val selected = ordered.firstOrNull { sensor ->
            val latencyUs = if (sensor.fifoMaxEventCount > 0) SENSOR_BATCH_LATENCY_US else 0
            sensorManager.registerListener(
                this,
                sensor,
                SensorManager.SENSOR_DELAY_GAME,
                latencyUs
            )
        }
        primaryMotionSensor = selected

        if (selected == null) {
            sensorDescription = "Sensor de movimiento no disponible"
            SafetyStateStore.update { it.copy(sensorAvailable = false, sensorDetail = sensorDescription) }
            SafetyStateStore.log(sensorDescription)
            return
        }

        sensorsRegistered = true
        sensorRegisteredAt = SystemClock.elapsedRealtime()
        sensorAccuracyReliable = true
        val kind = if (selected.type == Sensor.TYPE_LINEAR_ACCELERATION) "lineal" else "acelerometro con filtro"
        val wake = if (selected.isWakeUpSensor) "wake-up" else "no wake-up"
        val maxG = selected.maximumRange / AccidentDetector.STANDARD_GRAVITY
        sensorDescription = "$kind, $wake, max ${"%.1f".format(maxG)} g"
        SafetyStateStore.update {
            it.copy(sensorAvailable = sensorsRegistered, sensorDetail = sensorDescription)
        }
        SafetyStateStore.log(if (sensorsRegistered) "Sensor activo: $sensorDescription" else "Fallo al registrar $sensorDescription")
        if (maxG < loadSensitivity(this)) {
            SafetyStateStore.log("ADVERTENCIA: el sensor no alcanza la sensibilidad configurada")
        }

        bindAttitudeGate(keepCalibration = false)
    }

    /**
     * Wires the gravity sensor that feeds the fall gate. [keepCalibration] keeps the
     * learned riding attitude: changing a setting mid-journey must not blind the
     * fall confirmation for the length of a fresh calibration window.
     */
    private fun bindAttitudeGate(keepCalibration: Boolean) {
        val keepAttitude = keepCalibration && orientationConfigured
        if (orientationConfigured) {
            val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY, true)
                ?: sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            // Si cambia el sensor, suelta el anterior antes de registrar el nuevo.
            if (gravitySensor != null && gravitySensor != sensor) {
                sensorManager.unregisterListener(this, gravitySensor)
            }
            gravitySensor = sensor
            if (sensor != null) {
                sensorManager.registerListener(this, sensor, GRAVITY_PERIOD_US)
            }
            gravityAttitudeSensor = sensor
            if (sensor == null) {
                orientationDescription = "Sin sensor de gravedad: la confirmacion de caida no esta disponible"
                if (!keepCalibration) SafetyStateStore.log(orientationDescription)
            } else {
                orientationDescription =
                    "Gravedad: confirma caida con inclinacion >= ${AccidentDetector.FALL_TILT_THRESHOLD_DEGREES.toInt()} grados durante 4 s"
            }
            if (!keepAttitude) {
                fallOrientationDetector.reset()
                uprightAbortCounter = 0
                orientationCalibrated = false
                orientationTiltDegrees = null
                orientationAccuracyReliable = true
            }
            // The candidate phase must stay armed from the first sample. Waiting for
            // the accuracy callback would leave the configured fall gate silently
            // disabled on devices that never report a status change.
            setOrientationGateActive(sensor != null)
        } else {
            // Sin CAIDA / ORIENTACION no hace falta escuchar la gravedad: se suelta
            // el sensor para no mantener un listener a 5 Hz durante todo el viaje.
            gravitySensor?.let { sensorManager.unregisterListener(this, it) }
            gravitySensor = null
            gravityAttitudeSensor = null
            orientationDescription = "Desactivada en configuracion"
            setOrientationGateActive(false)
            if (!keepAttitude) {
                fallOrientationDetector.reset()
                uprightAbortCounter = 0
                orientationCalibrated = false
                orientationTiltDegrees = null
            }
        }
        SafetyStateStore.update {
            it.copy(
                orientationAvailable = orientationConfigured && gravityAttitudeSensor != null,
                orientationTiltDegrees = if (keepAttitude) it.orientationTiltDegrees else null,
                orientationDetail = orientationDescription
            )
        }
    }

    private fun setOrientationGateActive(active: Boolean) {
        if (orientationGateActive == active) return
        orientationGateActive = active
        detector.setFallOrientationGateEnabled(active)
    }

    /**
     * The gyroscope only ever feeds the validation window, so it is registered on
     * demand instead of streaming at the sensor rate for the whole ride.
     */
    private fun syncGyroscopeListener() {
        val phase = detector.runtimeState().phase
        val wanted = phase == SafetyPhase.VALIDATING || phase == SafetyPhase.FALL_CANDIDATE
        if (wanted == gyroscopeRegistered) return
        if (!wanted) {
            unregisterGyroscope()
            return
        }
        val sensor = gyroscopeSensor
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE).also { gyroscopeSensor = it }
            ?: return
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        gyroscopeRegistered = true
    }

    private fun unregisterGyroscope() {
        if (!gyroscopeRegistered) return
        gyroscopeSensor?.let { sensorManager.unregisterListener(this, it) }
        gyroscopeRegistered = false
        // Sin giroscopio escuchando no hay giro que valga: que no se cuele en el
        // siguiente golpe una lectura de la ventana anterior.
        gyroHold.reset()
    }

    private fun unregisterSensors() {
        if (::sensorManager.isInitialized) sensorManager.unregisterListener(this)
        sensorsRegistered = false
        sensorRegisteredAt = null
        sensorAccuracyReliable = true
        primaryMotionSensor = null
        gyroscopeSensor = null
        gyroscopeRegistered = false
        gyroHold.reset()
        gravitySensor = null
        orientationCalibrated = false
        orientationTiltDegrees = null
        fallOrientationDetector.reset()
        setOrientationGateActive(false)
    }

    private fun requestLocationUpdates() {
        if (locationUpdatesRegistered || !hasPreciseLocationPermission(this)) return
        val detectorPhase = detector.runtimeState().phase
        currentLocationIntervalMs = when {
            detectorPhase == SafetyPhase.COUNTDOWN ||
                detectorPhase == SafetyPhase.VALIDATING ||
                detectorPhase == SafetyPhase.FALL_CANDIDATE -> LOCATION_INTERVAL_VALIDATION_MS
            RideRecorder.isRecording -> LOCATION_INTERVAL_RIDE_MS
            lastQualifiedLocationAt != null -> LOCATION_INTERVAL_ROUTINE_MS
            else -> LOCATION_INTERVAL_INITIAL_MS
        }
        currentLocationMinDistanceM = when {
            detectorPhase == SafetyPhase.COUNTDOWN ||
                detectorPhase == SafetyPhase.VALIDATING ||
                detectorPhase == SafetyPhase.FALL_CANDIDATE -> 0f
            RideRecorder.isRecording -> 0f
            lastQualifiedLocationAt != null -> LOCATION_MIN_DISTANCE_ROUTINE_M
            else -> 0f
        }
        seedFromLastKnownLocation()
        var registeredProviders = 0
        for (provider in availableLocationProviders()) {
            try {
                locationManager.requestLocationUpdates(
                    provider,
                    currentLocationIntervalMs,
                    currentLocationMinDistanceM,
                    this,
                    Looper.getMainLooper()
                )
                registeredProviders++
            } catch (_: SecurityException) {
                SafetyStateStore.log("Permiso de ubicacion revocado")
                break
            } catch (_: IllegalArgumentException) {
                SafetyStateStore.log("Proveedor de ubicacion no disponible")
            }
        }
        locationUpdatesRegistered = registeredProviders > 0
    }

    private fun availableLocationProviders(): List<String> {
        val providers = mutableListOf<String>()
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).forEach { provider ->
            val enabled = runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false)
            if (enabled) providers += provider
        }
        return providers
    }

    // Bajo techo el GPS puede tardar minutos o no fijar nunca; la ultima posicion
    // conocida mantiene informado al usuario y el mapa solo la usa si es reciente.
    @SuppressLint("MissingPermission") // Se comprueba el permiso y ademas se captura SecurityException.
    private fun seedFromLastKnownLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val best = availableLocationProviders()
            .mapNotNull { provider ->
                runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull()
            }
            .filter { fix ->
                fix.elapsedRealtimeNanos > 0L &&
                    fix.hasAccuracy() &&
                    fix.accuracy.isFinite() &&
                    fix.accuracy <= MAX_QUALIFIED_GPS_ACCURACY_METERS
            }
            .maxByOrNull { it.elapsedRealtimeNanos }
            ?: return
        val seededAt = best.elapsedRealtimeNanos / 1_000_000L
        lastQualifiedLocationAt?.let { existing -> if (seededAt <= existing) return }
        lastQualifiedLocation = Location(best)
        lastQualifiedLocationAt = seededAt
        lastQualifiedLocationWallTime = best.time.takeIf { it > 0L } ?: System.currentTimeMillis()
        lastAccuracy = best.accuracy
        val speedValid = best.hasSpeed() && best.speed.isFinite() && best.speed >= 0f &&
            (!best.hasSpeedAccuracy() || best.speedAccuracyMetersPerSecond <= MAX_SPEED_ACCURACY_MS)
        if (speedValid) {
            lastSpeed = best.speed * 3.6f
            lastSpeedAt = seededAt
        }
    }

    private fun setLocationUpdateInterval(intervalMs: Long, minDistanceM: Float = 0f) {
        if (!locationUpdatesRegistered) return
        if (currentLocationIntervalMs == intervalMs && currentLocationMinDistanceM == minDistanceM) return
        removeLocationUpdates()
        currentLocationIntervalMs = intervalMs
        currentLocationMinDistanceM = minDistanceM
        requestLocationUpdates()
    }

    private fun removeLocationUpdates() {
        if (!::locationManager.isInitialized || !locationUpdatesRegistered) return
        try {
            locationManager.removeUpdates(this)
        } catch (_: SecurityException) {
            // Permission may have been revoked while the service was running.
        }
        locationUpdatesRegistered = false
    }

    private fun startTicker() {
        if (tickerRunning) return
        tickerRunning = true
        window.post(tickRunnable)
    }

    private fun stopTicker() {
        tickerRunning = false
        window.removeCallbacks(tickRunnable)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!tickerRunning) return
            val now = SystemClock.elapsedRealtime()
            detector.tick(now)
            syncDetectorRuntime()

            val end = countdownEndsAt
            if (end == null) {
                // Monitoring only needs a slow heartbeat: the detector advances on
                // sensor and GPS callbacks, so nothing is decided here.
                publishTelemetry(now)
                window.postDelayed(this, TICK_MONITOR_INTERVAL_MS)
                return
            }

            publishTelemetry(now, force = true)
            playCountdownBeepIfDue(now, end)
            if (now >= end) {
                completeProtocol()
                return
            }
            if (now - lastSnapshotUpdateAt >= SNAPSHOT_INTERVAL_MS) {
                val seconds = remainingSeconds(end, now)
                SafetyStateStore.update {
                    it.copy(detail = "Cuenta atras activa: ${seconds}s", countdownEndsAt = end)
                }
                lastSnapshotUpdateAt = now
            }
            if (now - lastNotificationUpdateAt >= NOTIFICATION_INTERVAL_MS) {
                updateNotification()
                lastNotificationUpdateAt = now
            }
            window.postDelayed(this, TICK_COUNTDOWN_INTERVAL_MS)
        }
    }

    private fun beginCountdown(reason: String) {
        if (countdownEndsAt != null) return
        val now = SystemClock.elapsedRealtime()
        adaptive.onEvent(now)
        countdownEndsAt = now + COUNTDOWN_MS
        countdownEndsAtWallTime = System.currentTimeMillis() + COUNTDOWN_MS
        countdownReason = reason
        if (activeEventId == null) activeEventId = UUID.randomUUID().toString()
        nextBeepAt = countdownEndsAt!! - FIRST_BEEP_REMAINING_MS
        lastSnapshotUpdateAt = 0L
        SafetyStateStore.update {
            it.copy(
                phase = SafetyPhase.COUNTDOWN,
                detail = "Cuenta atras: $reason",
                validationStartedAt = null,
                immobileSince = null,
                countdownEndsAt = countdownEndsAt
            )
        }
        SafetyStateStore.log("Cuenta atras iniciada: $reason")
        syncGyroscopeListener()
        acquireCountdownWakeLock(COUNTDOWN_MS + WAKE_LOCK_GRACE_MS)
        wakeScreenController.wakeFor(COUNTDOWN_MS + WAKE_LOCK_GRACE_MS)
        if (locationUpdatesRegistered) setLocationUpdateInterval(LOCATION_INTERVAL_VALIDATION_MS, 0f)
        persistRuntime()
        scheduleSosAlarm()
        getSystemService(NotificationManager::class.java).notify(
            EMERGENCY_ALERT_NOTIFICATION_ID,
            notification("SOS en 30s; pulsa CANCELAR si estas bien", onlyAlertOnce = false)
        )
        updateNotification(force = true)
        startTicker()
    }

    private fun publishRestoredCountdown(end: Long) {
        val now = SystemClock.elapsedRealtime()
        // A restored countdown must own an event id, otherwise completeProtocol()
        // cannot identify and report the emergency.
        if (activeEventId == null) activeEventId = UUID.randomUUID().toString()
        detector.restoreRuntime(AccidentDetector.RuntimeState(SafetyPhase.COUNTDOWN, null, null))
        nextBeepAt = maxOf(now, end - FIRST_BEEP_REMAINING_MS)
        SafetyStateStore.update {
            it.copy(
                phase = SafetyPhase.COUNTDOWN,
                detail = "Cuenta atras recuperada: ${remainingSeconds(end, now)}s",
                validationStartedAt = null,
                immobileSince = null,
                countdownEndsAt = end
            )
        }
        acquireCountdownWakeLock((end - now).coerceAtLeast(0L) + WAKE_LOCK_GRACE_MS)
        scheduleSosAlarm()
        persistRuntime()
        updateNotification(force = true)
    }

    private fun completeProtocol() {
        // The ticker and the AlarmManager backup can land on the same moment. The
        // guard must run before the state is torn down and before a fresh event id
        // is minted, otherwise a second pass looks like a brand new emergency and
        // repeats the SMS/WhatsApp burst.
        val completedEventId = activeEventId ?: run {
            // Without an event id nothing can be dispatched, but the countdown must
            // still be torn down or the UI stays on a dead countdown forever.
            SafetyStateStore.log("Protocolo sin evento activo: cuenta atras descartada")
            countdownEndsAt = null
            countdownEndsAtWallTime = null
            countdownReason = ""
            nextBeepAt = null
            releaseCountdownWakeLock()
            wakeScreenController.release()
            cancelSosAlarm()
            getSystemService(NotificationManager::class.java).cancel(EMERGENCY_ALERT_NOTIFICATION_ID)
            detector.resumeMonitoring()
            finishProtocolState()
            return
        }
        if (runtimeRepository.wasEventCompleted(completedEventId)) {
            countdownEndsAt = null
            countdownEndsAtWallTime = null
            countdownReason = ""
            nextBeepAt = null
            releaseCountdownWakeLock()
            wakeScreenController.release()
            cancelSosAlarm()
            getSystemService(NotificationManager::class.java).cancel(EMERGENCY_ALERT_NOTIFICATION_ID)
            detector.resumeMonitoring()
            finishProtocolState()
            return
        }

        countdownEndsAt = null
        countdownEndsAtWallTime = null
        countdownReason = ""
        nextBeepAt = null
        releaseCountdownWakeLock()
        wakeScreenController.release()
        cancelSosAlarm()
        getSystemService(NotificationManager::class.java).cancel(EMERGENCY_ALERT_NOTIFICATION_ID)
        detector.resumeMonitoring()

        val contactsRepository = ContactsRepository(this)
        if (!contactsRepository.areSosActionsEnabled()) {
            SafetyStateStore.log("AVISOS SOS DESACTIVADOS: no se llamara ni enviara WhatsApp")
            runtimeRepository.markEventCompleted(completedEventId)
            finishProtocolState()
            return
        }
        scheduleRideStopAfterSos()

        val contacts = contactsRepository.load()
        // Aviso de voz InterCOM: a los demas motoristas del grupo (si InterCOM esta
        // activo). Sale en su propio hilo: el aviso no puede retrasar SMS,
        // WhatsApp ni llamadas, que son los canales directos con el contacto.
        dispatchIntercomNotice()
        val mapLink = if (hasFreshQualifiedLocation()) {
            lastQualifiedLocation?.let { googleMapsLink(it.latitude, it.longitude) }
        } else {
            null
        }
        // Si el aviso sale sin mapa, el primer fix que llegue despues se reenvia
        // solo ([SosLocationFollowUp]): quien recibio el SOS no puede quedarse sin
        // saber nunca donde esta el motorista solo porque el GPS desperto tarde.
        armLocationFollowUp(
            eventId = completedEventId,
            initialLinkSent = mapLink != null,
            seed = if (mapLink != null) lastQualifiedLocation else null
        )
        val callPhones = contacts.filter { it.callEnabled }.map { it.phone }
        val whatsappContacts = contacts.filter { it.whatsappEnabled }
        val whatsappPackage = whatsappPackageName()
        val autoSendRequested = WhatsAppAutoSend.isEnabled(this)
        val accessibilityReady = AutomationPermissions.isAccessibilityEnabled(this)
        val autoSend = autoSendRequested && whatsappPackage != null && accessibilityReady
        if (autoSendRequested && !accessibilityReady) {
            SafetyStateStore.log("ENVIO AUTO activo pero Accesibilidad desactivada: se ofrecera WhatsApp manual")
        }

        // Telegram: bot si hay token configurado (no necesita pantalla) y enlace
        // t.me por accesibilidad como respaldo para quien solo tenga usuario.
        val telegramContacts = contacts.filter { it.telegramEnabled }
        val telegramBotToken = contactsRepository.telegramBotToken()
            .takeIf { contactsRepository.isTelegramBotConfigured() }
        val telegramBotContacts = if (telegramBotToken == null) {
            emptyList()
        } else {
            telegramContacts.filter { it.telegramReadyForBot }
        }
        val telegramLinkContacts = telegramContacts.filter {
            !it.telegramReadyForBot && it.telegramUsername.isNotEmpty()
        }
        val telegramLinkAuto = autoSendRequested &&
            accessibilityReady &&
            telegramLinkContacts.isNotEmpty() &&
            TelegramSos.isInstalled(this)
        if (telegramBotToken == null && telegramContacts.any { it.telegramChatId.isNotEmpty() }) {
            SafetyStateStore.log("TELEGRAM: falta el token del bot; se usara el enlace t.me")
        }

        // SMS automatico: funciona con pantalla apagada/bloqueada, sin accesibilidad.
        if (loadSmsAuto(this)) {
            sendSosSms(contacts, mapLink)
        }

        if (telegramBotContacts.isNotEmpty() && telegramBotToken != null) {
            dispatchTelegramBot(telegramBotContacts, mapLink)
        }

        if ((autoSend && whatsappPackage != null && whatsappContacts.isNotEmpty()) || telegramLinkAuto) {
            WhatsAppAutoSend.disarmAll(this)
            var queued = 0
            if (autoSend && whatsappPackage != null) {
                queued += whatsappContacts.count { contact ->
                    WhatsAppAutoSend.enqueue(
                        context = this,
                        eventId = completedEventId,
                        recipient = contact.phone,
                        expectedPackage = whatsappPackage,
                        message = contact.whatsappMessageFor(mapLink),
                        ttlMillis = WhatsAppAutoSend.MAX_REQUEST_TTL_MILLIS
                    ).queued
                }
            }
            if (telegramLinkAuto) {
                queued += telegramLinkContacts.count { contact ->
                    WhatsAppAutoSend.enqueue(
                        context = this,
                        eventId = completedEventId,
                        recipient = contact.telegramUsername,
                        expectedPackage = TelegramSos.PACKAGE,
                        message = contact.sosMessageFor(mapLink),
                        ttlMillis = WhatsAppAutoSend.MAX_REQUEST_TTL_MILLIS
                    ).queued
                }
            }
            if (queued > 0 && EmergencyDispatchRepository(this).save(
                    PendingEmergencyDispatch(
                        eventId = completedEventId,
                        callPhones = callPhones,
                        callIndex = 0,
                        answered = false,
                        step = DispatchStep.WHATSAPP
                    )
                )
            ) {
                activeEventId = completedEventId
                dispatchInProgress = true
                SafetyStateStore.update {
                    it.copy(dispatchInProgress = true, detail = "Enviando avisos SOS...")
                }
                persistRuntime()
                startEmergencyForeground("Enviando avisos SOS")
                stopTicker()
                scheduleDispatchWatchdog(DISPATCH_WATCHDOG_INITIAL_MS)
                launchQueuedWhatsAppHead()
                SafetyStateStore.log("Avisos automaticos en cola: $queued; llamadas en orden al terminar los envios")
                return
            }
            WhatsAppAutoSend.disarmAll(this)
        }

        // Sin autoenvio: aviso manual para cada contacto con WhatsApp.
        // Reaching this point means no automatic send was launched (disabled, not
        // ready, enqueue failure or a failed dispatch persistence), so every
        // contact with WhatsApp must still get its manual action.
        postManualWhatsAppActions(whatsappContacts, mapLink)
        postManualTelegramActions(telegramLinkContacts, mapLink)

        if (callPhones.isNotEmpty()) {
            if (EmergencyDispatchRepository(this).save(
                    PendingEmergencyDispatch(
                        eventId = completedEventId,
                        callPhones = callPhones,
                        callIndex = 0,
                        answered = false,
                        step = DispatchStep.CALLS
                    )
                )
            ) {
                activeEventId = completedEventId
                dispatchInProgress = true
                SafetyStateStore.update {
                    it.copy(dispatchInProgress = true, detail = "Llamando a los contactos SOS en orden")
                }
                persistRuntime()
                startEmergencyForeground("Llamando a los contactos SOS en orden")
                scheduleDispatchWatchdog(DISPATCH_WATCHDOG_INITIAL_MS)
                startCallEscalation()
                return
            }
        }

        if (hasPendingTelegramJobs(completedEventId)) {
            if (EmergencyDispatchRepository(this).save(
                    PendingEmergencyDispatch(
                        eventId = completedEventId,
                        callPhones = emptyList(),
                        callIndex = 0,
                        answered = false,
                        step = DispatchStep.TELEGRAM
                    )
                )
            ) {
                activeEventId = completedEventId
                dispatchInProgress = true
                SafetyStateStore.update {
                    it.copy(dispatchInProgress = true, detail = "Esperando avisos de Telegram")
                }
                persistRuntime()
                startEmergencyForeground("Cerrando avisos de Telegram")
                scheduleDispatchWatchdog(DISPATCH_WATCHDOG_INITIAL_MS)
                processTelegramBotOutbox()
                return
            }
            SafetyStateStore.log("No se pudo guardar la espera de Telegram")
        }

        SafetyStateStore.log(
            if (whatsappContacts.isEmpty()) "SOS sin contactos configurados" else "WhatsApp manual disponible en notificacion"
        )
        runtimeRepository.markEventCompleted(completedEventId)
        dispatchInProgress = false
        finishProtocolState()
    }

    private fun continueEmergencyDispatch() {
        val repository = EmergencyDispatchRepository(this)
        val dispatch = repository.load()
        if (dispatch == null) {
            dispatchInProgress = false
            cancelDispatchWatchdog()
            SafetyStateStore.update { it.copy(dispatchInProgress = false) }
            if (monitoringEnabled || countdownEndsAt != null) {
                SafetyStateStore.log("Avisos SOS ya finalizados")
                if (monitoringEnabled && !sensorsRegistered) {
                    activateMonitoring(preserveDetectorState = true)
                }
                return
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (dispatch.step == DispatchStep.DONE) {
            finishEscalation(dispatch, answered = dispatch.answered, detail = "protocolo completado")
            return
        }
        if (monitoringEnabled && !sensorsRegistered) {
            // The process may have been recreated by an alarm or by the
            // accessibility advance; restore the monitor before finishing.
            activateMonitoring(preserveDetectorState = true)
        }
        if (!startEmergencyForeground("Continuando avisos SOS")) return

        // A dispatch written by an older build has no step. If its WhatsApp
        // queue is still pending, finish that phase before calling anyone.
        val pendingQueue = WhatsAppAutoSend.inspectQueue(this)
        val effectiveStep = if (dispatch.step == DispatchStep.CALLS &&
            pendingQueue.any { it.eventId == dispatch.eventId && !it.status.isTerminal }
        ) {
            DispatchStep.WHATSAPP
        } else {
            dispatch.step
        }

        when (effectiveStep) {
            DispatchStep.WHATSAPP -> {
                val head = WhatsAppAutoSend.inspectQueue(this).firstOrNull()
                if (head != null && !head.status.isTerminal) {
                    // launchQueuedWhatsAppHead() may fail while WhatsApp is still
                    // starting; the watchdog retries instead of dropping the queue.
                    launchQueuedWhatsAppHead()
                    scheduleDispatchWatchdog(DISPATCH_WATCHDOG_RETRY_MS)
                    return
                }
                if (head != null) {
                    WhatsAppAutoSend.advance(this, head.requestId)
                    scheduleDispatchWatchdog(0L)
                    return
                }
                val calls = dispatch.copy(step = DispatchStep.CALLS, callIndex = 0, answered = false)
                if (!repository.save(calls)) {
                    SafetyStateStore.log("No se pudo guardar el avance de avisos SOS")
                    scheduleDispatchWatchdog(DISPATCH_WATCHDOG_RETRY_MS)
                    return
                }
                SafetyStateStore.log("WhatsApp enviado a todos los contactos; comenzando llamadas en orden")
                startCallEscalation()
            }
            DispatchStep.CALLS -> startCallEscalation()
            DispatchStep.TELEGRAM -> {
                processTelegramBotOutbox()
                if (hasPendingTelegramJobs(dispatch.eventId)) {
                    scheduleDispatchWatchdog(DISPATCH_WATCHDOG_RETRY_MS)
                    return
                }
                finishEscalation(dispatch, dispatch.answered, "avisos de Telegram cerrados")
            }
            DispatchStep.DONE -> finishEscalation(dispatch, dispatch.answered, "protocolo completado")
        }
    }

    private fun startCallEscalation() {
        val dispatch = EmergencyDispatchRepository(this).load() ?: run {
            dispatchInProgress = false
            finishProtocolState()
            return
        }
        if (dispatch.callPhones.isEmpty()) {
            finishCallsOrWaitForTelegram(dispatch, answered = false, detail = "sin contactos de llamada")
            return
        }
        if (dispatch.answered) {
            finishCallsOrWaitForTelegram(dispatch, answered = true, detail = "un contacto respondio la llamada")
            return
        }
        registerTelephonyListener()
        if (escalationActive) return
        escalateCurrent(dispatch)
    }

    private fun escalateCurrent(dispatch: PendingEmergencyDispatch) {
        escalationActive = true
        val index = dispatch.callIndex
        if (index >= dispatch.callPhones.size) {
            finishCallsOrWaitForTelegram(dispatch, answered = false, detail = "sin respuesta de todos los contactos")
            return
        }
        currentCallOffhookAt = null
        val phone = dispatch.callPhones[index]
        val placed = placeEmergencyCall(phone)
        awaitingCallOffhook = placed
        callPlacedAt = if (placed) SystemClock.elapsedRealtime() else null
        SafetyStateStore.log(
            "Llamada ${index + 1}/${dispatch.callPhones.size} a $phone ${if (placed) "iniciada" else "no disponible"}"
        )
        if (placed) {
            scheduleEscalationAlarm(dispatch)
        } else {
            clearCallTracking()
            advanceEscalation(dispatch)
        }
    }

    /**
     * Called when a call has been ringing or active for ~1 minute.
     *
     * A call that is still connected once the wait budget is exhausted counts as
     * answered: a five minute connected call is a conversation (or a voicemail
     * message being recorded), so the round stops instead of dialling the next
     * contact over an active call. The app never ends a call itself.
     */
    private fun onEscalationTimeout(dispatch: PendingEmergencyDispatch) {
        if (!escalationActive) return
        val now = SystemClock.elapsedRealtime()
        val offhookAt = currentCallOffhookAt
        if (offhookAt != null) {
            if (EscalationPolicy.shouldWaitForCallEnd(offhookAt, now)) {
                SafetyStateStore.log("Llamada ${dispatch.callIndex + 1} en curso; se espera a que termine")
                scheduleEscalationAlarm(dispatch)
                return
            }
            if (EscalationPolicy.answeredByLongCall(offhookAt, now)) {
                SafetyStateStore.log("Llamada ${dispatch.callIndex + 1} larga: se da por atendida")
                finishCallsOrWaitForTelegram(dispatch, answered = true, detail = "llamada larga en curso")
                return
            }
            return
        }
        SafetyStateStore.log("Llamada ${dispatch.callIndex + 1} sin respuesta en 1 minuto")
        advanceEscalation(dispatch)
    }

    /**
     * A call ended. Android reports OFFHOOK while dialling and ringing too, so the
     * off-hook duration cannot tell an answer apart from a voicemail: the round
     * continues with the next contact and the log records a *possible* answer.
     *
     * The state machine also emits IDLE when no call of ours was in flight (for
     * example a duplicate callback after the previous call). Advancing on those
     * would skip a contact, so the event is ignored unless a call was actually
     * dialled by the escalation.
     */
    private fun onCallEnded() {
        if (!escalationActive) return
        val dispatch = EmergencyDispatchRepository(this).load() ?: return
        val offhookAt = currentCallOffhookAt
        val wasAwaiting = awaitingCallOffhook
        val now = SystemClock.elapsedRealtime()
        if (offhookAt == null && !wasAwaiting) {
            SafetyStateStore.log("Estado de llamada sin llamada propia en curso; se ignora")
            return
        }
        // A dial that reports IDLE within a couple of seconds is the previous
        // call's callback arriving late. Acting on it would skip the contact we
        // just dialled, so the scheduled timeout keeps the round going instead.
        if (offhookAt == null && EscalationPolicy.idleArrivedWhileDialing(callPlacedAt, now)) {
            SafetyStateStore.log("Fin de llamada anterior ignorado; se mantiene el marcado en curso")
            return
        }
        clearCallTracking()
        cancelEscalationAlarm()
        if (offhookAt == null) {
            SafetyStateStore.log("Llamada ${dispatch.callIndex + 1} no llego a establecerse")
        } else if (EscalationPolicy.isAnswered(offhookAt, now)) {
            SafetyStateStore.log(
                "Llamada ${dispatch.callIndex + 1} conectada ${(now - offhookAt) / 1_000}s (posible respuesta); sigue la ronda"
            )
        } else {
            SafetyStateStore.log("Llamada ${dispatch.callIndex + 1} sin respuesta; sigue la ronda")
        }
        advanceEscalation(dispatch)
    }

    private fun advanceEscalation(dispatch: PendingEmergencyDispatch) {
        clearCallTracking()
        val next = dispatch.callIndex + 1
        if (next >= dispatch.callPhones.size) {
            EmergencyDispatchRepository(this).save(dispatch.copy(callIndex = next))
            finishCallsOrWaitForTelegram(dispatch, answered = false, detail = "sin respuesta de todos los contactos")
            return
        }
        val updated = dispatch.copy(callIndex = next)
        if (!EmergencyDispatchRepository(this).save(updated)) {
            SafetyStateStore.log("No se pudo guardar el avance de llamada")
        }
        escalateCurrent(updated)
    }

    /**
     * A completed call round must not close the Telegram queue while a bot
     * message is still waiting for a retry or an in-flight HTTP request. The
     * Telegram worker is independent from the call escalation, so the dispatch
     * stays alive in [DispatchStep.TELEGRAM] until the outbox has no pending jobs.
     */
    private fun finishCallsOrWaitForTelegram(
        dispatch: PendingEmergencyDispatch,
        answered: Boolean,
        detail: String
    ) {
        if (hasPendingTelegramJobs(dispatch.eventId)) {
            // Leave the call round completely before handing the dispatch to the
            // Telegram phase: a stale escalation flag would hide the Telegram
            // branch from the watchdog and a late alarm could dial another contact.
            escalationActive = false
            clearCallTracking()
            unregisterTelephonyListener()
            cancelEscalationAlarm()
            val telegram = dispatch.copy(step = DispatchStep.TELEGRAM, answered = answered)
            if (EmergencyDispatchRepository(this).save(telegram)) {
                dispatchInProgress = true
                SafetyStateStore.update {
                    it.copy(dispatchInProgress = true, detail = "Esperando avisos de Telegram")
                }
                // The call round may already have consumed most of the watchdog
                // window. Telegram gets its own bounded window instead of being
                // closed on the first tick after a long call escalation.
                dispatchWatchdogStartedAt = SystemClock.elapsedRealtime()
                scheduleDispatchWatchdog(DISPATCH_WATCHDOG_RETRY_MS)
                processTelegramBotOutbox()
                return
            }
            SafetyStateStore.log("No se pudo guardar la espera de Telegram")
        }
        finishEscalation(dispatch, answered, detail)
    }

    private fun finishEscalation(dispatch: PendingEmergencyDispatch, answered: Boolean, detail: String) {
        escalationActive = false
        clearCallTracking()
        unregisterTelephonyListener()
        cancelEscalationAlarm()
        cancelDispatchWatchdog()
        // Never leave a late WhatsApp authorization alive after the dispatch
        // has been closed by a timeout or an answered call.
        WhatsAppAutoSend.disarmAll(this)
        dispatchInProgress = false
        SafetyStateStore.update { it.copy(dispatchInProgress = false) }
        SafetyStateStore.log("SOS: ${if (answered) "contacto atendio la llamada" else "ronda cerrada: $detail"}")
        if (!runtimeRepository.markEventCompleted(dispatch.eventId)) {
            SafetyStateStore.log("No se pudo marcar el evento SOS como completado")
        }
        EmergencyDispatchRepository(this).clear()
        finishProtocolState()
    }

    private fun clearCallTracking() {
        currentCallOffhookAt = null
        awaitingCallOffhook = false
        callPlacedAt = null
    }

    private fun registerTelephonyListener() {
        if (telephonyRegistered) return
        val telephony = getSystemService(TelephonyManager::class.java)
        val hasStatePermission = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasStatePermission) {
            SafetyStateStore.log("Sin permiso READ_PHONE_STATE: no se detectara el fin de llamada; se avanza cada minuto")
            return
        }
        val ok = runCatching {
            telephony.listen(callStateListener, PhoneStateListener.LISTEN_CALL_STATE)
            true
        }.getOrDefault(false)
        telephonyRegistered = ok
        if (!ok) SafetyStateStore.log("No se pudo escuchar el estado de la llamada")
    }

    private fun unregisterTelephonyListener() {
        if (!telephonyRegistered) return
        runCatching {
            getSystemService(TelephonyManager::class.java)
                .listen(callStateListener, PhoneStateListener.LISTEN_NONE)
        }
        telephonyRegistered = false
    }

    private fun scheduleEscalationAlarm(
        dispatch: PendingEmergencyDispatch,
        delayMs: Long = CALL_ESCALATION_TIMEOUT_MS
    ) {
        val triggerAt = System.currentTimeMillis() + delayMs
        val pending = escalationAlarmIntent()
        val scheduled = scheduleExactOrInexact(triggerAt, pending, "avance de llamada")
        if (!scheduled) {
            SafetyStateStore.log("No se pudo programar el avance de llamada")
            advanceEscalation(dispatch)
        }
    }

    private fun cancelEscalationAlarm() {
        if (!::alarmManager.isInitialized) return
        runCatching { alarmManager.cancel(escalationAlarmIntent()) }
    }

    private fun scheduleDispatchWatchdog(delayMs: Long) {
        if (delayMs <= 0L) {
            window.post { handleDispatchWatchdog() }
            return
        }
        if (dispatchWatchdogStartedAt == null) {
            dispatchWatchdogStartedAt = SystemClock.elapsedRealtime()
        }
        val triggerAt = System.currentTimeMillis() + delayMs
        val scheduled = scheduleExactOrInexact(triggerAt, dispatchWatchdogIntent(), "supervision de avisos SOS")
        if (!scheduled) {
            // Best effort while the process is alive; a dead process simply
            // loses this retry, but the next service start resumes the dispatch.
            window.postDelayed({ handleDispatchWatchdog() }, delayMs.coerceAtMost(30_000L))
        }
    }

    private fun cancelDispatchWatchdog() {
        dispatchWatchdogStartedAt = null
        if (!::alarmManager.isInitialized) return
        runCatching { alarmManager.cancel(dispatchWatchdogIntent()) }
    }

    private fun dispatchWatchdogIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        DISPATCH_WATCHDOG_REQUEST_CODE,
        Intent(this, SosAlarmReceiver::class.java).setAction(SosAlarmReceiver.ACTION_DISPATCH_WATCHDOG),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun handleDispatchWatchdog() {
        // Los reintentos del bot no dependen del resto del despacho: cada vuelta del
        // vigilante (alarma cada 10 s durante 10 min) es una ocasion de reintentar.
        processTelegramBotOutbox()
        val dispatch = EmergencyDispatchRepository(this).load()
        if (dispatch == null) {
            dispatchInProgress = false
            cancelDispatchWatchdog()
            SafetyStateStore.update { it.copy(dispatchInProgress = false) }
            if (monitoringEnabled) {
                if (!sensorsRegistered) activateMonitoring(preserveDetectorState = true)
            } else if (countdownEndsAt == null) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }
        val startedAt = dispatchWatchdogStartedAt ?: SystemClock.elapsedRealtime().also {
            dispatchWatchdogStartedAt = it
        }
        if (SystemClock.elapsedRealtime() - startedAt > DISPATCH_WATCHDOG_MAX_AGE_MS) {
            SafetyStateStore.log("Avisos SOS agotaron el tiempo maximo; se cierra el protocolo")
            WhatsAppAutoSend.disarmAll(this)
            finishEscalation(dispatch, answered = false, detail = "tiempo maximo de avisos")
            return
        }
        if (escalationActive) {
            scheduleDispatchWatchdog(DISPATCH_WATCHDOG_RETRY_MS)
            return
        }
        if (!startEmergencyForeground("Supervisando avisos SOS")) {
            scheduleDispatchWatchdog(DISPATCH_WATCHDOG_RETRY_MS)
            return
        }
        dispatchInProgress = true
        continueEmergencyDispatch()
    }

    private fun scheduleExactOrInexact(triggerAt: Long, pending: PendingIntent, label: String): Boolean =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                if (!exactAlarmFallbackLogged) {
                    exactAlarmFallbackLogged = true
                    SafetyStateStore.log("Alarmas exactas no autorizadas: $label puede retrasarse")
                }
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
            true
        }.getOrDefault(false)

    private fun escalationAlarmIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        ESCALATION_ALARM_REQUEST_CODE,
        Intent(this, SosAlarmReceiver::class.java).setAction(SosAlarmReceiver.ACTION_ESCALATE_CALL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun handleEscalationAlarm() {
        val dispatch = EmergencyDispatchRepository(this).load()
        if (dispatch == null) {
            if (monitoringEnabled || countdownEndsAt != null) {
                if (monitoringEnabled && !sensorsRegistered) {
                    activateMonitoring(preserveDetectorState = true)
                }
                SafetyStateStore.log("Aviso de llamada sin despacho activo; ignorado")
                return
            }
            stopSelf()
            return
        }
        if (!startEmergencyForeground("Continuando llamadas SOS")) return
        escalationActive = true
        if (dispatch.answered) {
            finishCallsOrWaitForTelegram(dispatch, answered = true, detail = "un contacto respondio la llamada")
            return
        }
        onEscalationTimeout(dispatch)
    }

    private fun finishProtocolState() {
        val finishedEventId = activeEventId
        activeEventId = null
        dispatchInProgress = false
        cancelDispatchWatchdog()
        reportTelegramBot(finishedEventId)
        val restoreMonitoring = monitoringEnabled || wasMonitoringBeforeEmergency
        wasMonitoringBeforeEmergency = false
        if (restoreMonitoring) {
            SafetyStateStore.update {
                it.copy(
                    phase = SafetyPhase.MONITORING,
                    detail = "Protocolo completado; monitor rearmado",
                    validationStartedAt = null,
                    immobileSince = null,
                    countdownEndsAt = null,
                    dispatchInProgress = false
                )
            }
            if (foregroundMode == ForegroundMode.NONE && canUsePreciseLocation()) {
                startLocationForeground("Monitor de seguridad activo") ||
                    startSpecialForeground("Monitor de seguridad activo")
            }
            startTicker()
            restoreLocationInterval()
            persistRuntime()
            updateNotification(force = true)
        } else {
            runtimeRepository.clearActiveState()
            SafetyStateStore.update {
                it.copy(
                    phase = SafetyPhase.STOPPED,
                    detail = "Protocolo completado; monitor detenido",
                    validationStartedAt = null,
                    immobileSince = null,
                    countdownEndsAt = null,
                    dispatchInProgress = false
                )
            }
            stopTicker()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun hasFreshQualifiedLocation(): Boolean {
        val timestamp = lastQualifiedLocationAt ?: return false
        val age = SystemClock.elapsedRealtime() - timestamp
        return age in 0..MAP_LINK_LOCATION_WINDOW_MS
    }

    private fun placeEmergencyCall(phone: String): Boolean {
        val number = phone.trim()
        if (number.isEmpty()) return false
        val callPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        if (!callPermission) {
            SafetyStateStore.log("LLAMADA no iniciada: falta permiso CALL_PHONE")
            return false
        }
        val uri = Uri.parse("tel:$number")
        return runCatching {
            getSystemService(TelecomManager::class.java).placeCall(uri, Bundle())
            true
        }.onFailure {
            SafetyStateStore.log("LLAMADA no iniciada: ${it.message.orEmpty()}")
        }.getOrDefault(false)
    }

    private fun launchQueuedWhatsAppHead(): Boolean {
        val request = WhatsAppAutoSend.peek(this) ?: return false
        if (request.status != WhatsAppRequestStatus.PENDING) return false
        val target = if (request.expectedPackage == TelegramSos.PACKAGE) {
            buildTelegramIntent(request.recipient, request.normalizedMessage)
        } else {
            buildWhatsAppIntent(
                request.expectedPackage,
                request.recipient.filter(Char::isDigit),
                request.normalizedMessage
            )
        } ?: run {
            SafetyStateStore.log("Aviso SOS: ninguna actividad puede abrir el chat")
            return false
        }
        // The accessibility click only lands while the screen is on: keep it awake
        // for the whole retry window of the send attempt.
        wakeScreenController.wakeFor(WHATSAPP_SCREEN_WAKE_MS)
        return startActivityFromBackground(withKeyguardRelay(target, request.requestId))
    }

    /**
     * Prefers the native whatsapp:// scheme, which opens the chat directly instead
     * of going through the api.whatsapp.com redirect (that one may end in a
     * browser). Falls back to the https link when the package ignores the scheme.
     */
    private fun buildWhatsAppIntent(pkg: String, number: String, message: String): Intent? {
        if (number.isEmpty()) return null
        val encoded = Uri.encode(message)
        val candidates = listOf(
            "whatsapp://send?phone=$number&text=$encoded",
            "https://api.whatsapp.com/send/?phone=$number&text=$encoded"
        )
        for (url in candidates) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg)
            val resolvable = runCatching {
                packageManager.queryIntentActivities(intent, 0).isNotEmpty()
            }.getOrDefault(false)
            if (resolvable) return intent
        }
        return null
    }

    /**
     * Para Telegram se prefiere el esquema `tg://`, que solo resuelve en Telegram;
     * el enlace https tambien lo captura el navegador del sistema.
     */
    private fun buildTelegramIntent(username: String, message: String): Intent? {
        val user = TelegramSos.normalizeUsername(username) ?: return null
        val encoded = Uri.encode(message)
        val candidates = listOf(
            "tg://resolve?domain=$user&text=$encoded",
            "https://t.me/$user?text=$encoded"
        )
        for (url in candidates) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(TelegramSos.PACKAGE)
            val resolvable = runCatching {
                packageManager.queryIntentActivities(intent, 0).isNotEmpty()
            }.getOrDefault(false)
            if (resolvable) return intent
        }
        return null
    }

    /**
     * A locked screen makes the accessibility tap impossible, so the launch goes
     * through a transparent activity that turns the screen on and asks the system
     * to dismiss the keyguard (only automatic when there is no PIN/pattern).
     *
     * [requestId] viaja con el intent para que, si el usuario cancela el
     * desbloqueo, la actividad cierre ese aviso de la cola en vez de reintentarlo.
     */
    private fun withKeyguardRelay(target: Intent, requestId: String?): Intent {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val screenOff = !getSystemService(PowerManager::class.java).isInteractive
        if (keyguard?.isKeyguardLocked != true && !screenOff) return target
        return Intent(this, WhatsAppUnlockActivity::class.java)
            .putExtra(WhatsAppUnlockActivity.EXTRA_TARGET, target)
            .putExtra(WhatsAppUnlockActivity.EXTRA_REQUEST_ID, requestId)
    }

    /**
     * Difunde el aviso de voz "Posible accidente de motorista" a traves de
     * InterCOM-Luky. Es tolerante a fallos: si InterCOM no esta instalado, no
     * trae el puente o no esta activo, el SOS sigue su curso.
     *
     * Las dos consultas al puente son binder a otra app y no tienen timeout
     * propio: hechas en el hilo principal retrasan el SMS, el WhatsApp y las
     * llamadas que vienen despues, y si InterCOM se atasca dejan el servicio sin
     * responder. Por eso salen en un hilo aparte y el resultado se anota en el
     * registro cuando llega; el protocolo no las espera.
     */
    private fun dispatchIntercomNotice() {
        val context = applicationContext
        Thread {
            val info = try {
                IntercomInstallation.inspect(context)
            } catch (error: Exception) {
                SafetyStateStore.log(
                    "AVISO DE VOZ INTERCOM: no se pudo consultar (${error.javaClass.simpleName})"
                )
                return@Thread
            }
            if (!info.installed) {
                SafetyStateStore.log("AVISO DE VOZ INTERCOM: InterCOM-Luky no instalado")
                return@Thread
            }
            val broadcast = try {
                IntercomInstallation.sendNotice(context)
            } catch (error: Exception) {
                SafetyStateStore.log("AVISO DE VOZ INTERCOM fallido: ${error.javaClass.simpleName}")
                return@Thread
            }
            val detail = IntercomNotice.detail(broadcast, info.peers, info.active)
            SafetyStateStore.log(
                "AVISO DE VOZ INTERCOM: ${IntercomInstallation.SOS_NOTICE_TEXT}$detail"
            )
        }.apply {
            isDaemon = true
            name = "segluky-intercom-notice"
        }.start()
    }

    private fun postManualWhatsAppActions(contacts: List<EmergencyContact>, mapLink: String?) {
        contacts.take(MAX_MANUAL_WHATSAPP_NOTIFICATIONS).forEachIndexed { index, contact ->
            postManualWhatsAppAction(contact, contact.whatsappMessageFor(mapLink), index)
        }
    }

    private fun postManualWhatsAppAction(
        contact: EmergencyContact,
        message: String,
        index: Int,
        title: String = "Segu-Luky: WhatsApp SOS para ${contact.name}",
        body: String = "Pulsa para abrir y enviar el mensaje de emergencia",
        requestCode: Int = MANUAL_WHATSAPP_REQUEST_CODE + index,
        notificationId: Int = MANUAL_WHATSAPP_NOTIFICATION_ID + index
    ) {
        val pkg = whatsappPackageName() ?: return
        val number = contact.phone.filter(Char::isDigit)
        if (number.isEmpty()) return
        val intent = buildWhatsAppIntent(pkg, number, message) ?: return
        val pending = PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, EMERGENCY_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pending)
            .addAction(android.R.drawable.ic_menu_send, "ABRIR WHATSAPP", pending)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(notificationId, notification)
    }

    /**
     * Via principal de Telegram: Bot API. No abre ninguna app ni necesita la
     * pantalla desbloqueada, pero requiere token del bot y chat id del contacto.
     *
     * Los avisos se guardan en una cola durable y se reintentan con espera
     * creciente ([TelegramBotRetry]): antes se hacia un unico POST y, si el movil
     * no tenia datos en el punto del accidente, ese contacto no recibia nada.
     */
    private fun dispatchTelegramBot(
        contacts: List<EmergencyContact>,
        mapLink: String?
    ) {
        if (contacts.isEmpty()) return
        val eventId = activeEventId ?: return
        val targets = contacts.map { it.telegramChatId to it.sosMessageFor(mapLink) }
        TelegramBotOutbox(this).enqueue(eventId, targets)
        processTelegramBotOutbox()
    }

    private fun hasPendingTelegramJobs(eventId: String): Boolean =
        TelegramBotOutbox(this).status(eventId).pending > 0

    /**
     * Entrega lo que toca ahora y programa el siguiente reintento. Idempotente y
     * sin bloquear: la red y el envio corren en su propio hilo.
     */
    private fun processTelegramBotOutbox() {
        if (!telegramWorkerRunning.compareAndSet(false, true)) return
        val context = applicationContext
        val worker = Thread {
            try {
                val outbox = TelegramBotOutbox(context)
                val repository = ContactsRepository(context)
                val token = if (repository.isTelegramBotConfigured()) {
                    repository.telegramBotToken()
                } else {
                    null
                }
                val due = outbox.due()
                if (due.isNotEmpty()) {
                    if (token.isNullOrBlank()) {
                        // Sin token no se puede entregar: cada trabajo gasta un intento
                        // para no reintentar en bucle hasta cerrar la ronda.
                        due.forEach { job ->
                            outbox.record(job, ok = false, error = "falta el token del bot")
                        }
                        SafetyStateStore.log("TELEGRAM bot: no hay token; avisos sin entregar")
                    } else {
                        deliverTelegramJobs(outbox, due, token)
                    }
                }
                scheduleTelegramRetry(outbox)
            } catch (error: Exception) {
                SafetyStateStore.log("TELEGRAM bot: error inesperado (${error.javaClass.simpleName})")
            } finally {
                telegramWorkerRunning.set(false)
            }
        }
        worker.isDaemon = true
        worker.name = "segluky-telegram-bot"
        runCatching { worker.start() }.onFailure {
            // Sin hilo no hay entrega, pero la marca no puede quedarse tomada.
            telegramWorkerRunning.set(false)
            SafetyStateStore.log("TELEGRAM bot: no se pudo lanzar la entrega")
        }
    }

    private fun deliverTelegramJobs(
        outbox: TelegramBotOutbox,
        jobs: List<TelegramBotJob>,
        token: String
    ) {
        val powerManager = getSystemService(PowerManager::class.java)
        val wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Segu-Luky:telegram-bot"
        )?.apply { runCatching { acquire(TELEGRAM_BOT_WAKE_LOCK_MS) } }
        try {
            val results = jobs.map { job ->
                val result = TelegramSos.sendViaBot(token, job.chatId, job.message)
                outbox.record(
                    job = job,
                    ok = result.ok,
                    error = result.detail,
                    permanent = !result.ok && TelegramBotRetry.isPermanent(result.detail)
                )
                job to result
            }
            results.groupBy { it.first.eventId }.forEach { (eventId, sent) ->
                val status = outbox.status(eventId)
                val ok = sent.count { it.second.ok }
                val failures = sent.filterNot { it.second.ok }
                    .joinToString("; ") { "${it.first.chatId} (${it.second.detail})" }
                val retry = when {
                    status.pending > 0 -> "; quedan ${status.pending} por reintentar"
                    status.exhausted > 0 -> "; ${status.exhausted} sin entregar"
                    else -> ""
                }
                val detail = if (failures.isBlank()) "" else ": $failures"
                SafetyStateStore.log(
                    "TELEGRAM bot: $ok/${sent.size} entregados en este intento$retry" +
                        detail.take(180)
                )
            }
        } finally {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    private fun scheduleTelegramRetry(outbox: TelegramBotOutbox) {
        val next = outbox.nextAttemptAtWall() ?: return
        val delay = (next - System.currentTimeMillis()).coerceIn(1_000L, 300_000L)
        window.post {
            telegramRetry?.let { window.removeCallbacks(it) }
            val runnable = Runnable { processTelegramBotOutbox() }
            telegramRetry = runnable
            window.postDelayed(runnable, delay)
        }
    }

    /**
     * Deja en el registro el resultado de los avisos de Telegram y limpia la cola:
     * al cerrar la ronda ya no hay quien reintente y un mensaje viejo no debe
     * salir con el siguiente SOS.
     */
    private fun reportTelegramBot(eventId: String?) {
        if (eventId == null) return
        val outbox = TelegramBotOutbox(this)
        // El resumen y el borrado van juntos: si se entregaba un aviso entre las dos
        // llamadas, el registro decia "sin entregar" de algo que si habia llegado.
        val status = outbox.closeEvent(eventId)
        if (status.total > 0) {
            val detail = when {
                status.pending > 0 ->
                    "TELEGRAM bot: quedan ${status.pending} sin entregar; se cierra la ronda"
                status.exhausted > 0 ->
                    "TELEGRAM bot: ${status.delivered}/${status.total} entregados y " +
                        "${status.exhausted} sin entregar"
                else -> "TELEGRAM bot: ${status.delivered}/${status.total} entregados"
            }
            val failures = if (status.failures.isBlank()) "" else ": ${status.failures}"
            SafetyStateStore.log("$detail$failures")
        }
    }

    private fun postManualTelegramActions(contacts: List<EmergencyContact>, mapLink: String?) {
        contacts.take(MAX_MANUAL_WHATSAPP_NOTIFICATIONS).forEachIndexed { index, contact ->
            postManualTelegramAction(contact, contact.sosMessageFor(mapLink), index)
        }
    }

    private fun postManualTelegramAction(
        contact: EmergencyContact,
        message: String,
        index: Int,
        title: String = "Segu-Luky: Telegram SOS para ${contact.name}",
        body: String = "Pulsa para abrir el chat y enviar el mensaje de emergencia",
        requestCode: Int = MANUAL_TELEGRAM_REQUEST_CODE + index,
        notificationId: Int = MANUAL_TELEGRAM_NOTIFICATION_ID + index
    ) {
        val intent = buildTelegramIntent(contact.telegramUsername, message) ?: return
        val pending = PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, EMERGENCY_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pending)
            .addAction(android.R.drawable.ic_menu_send, "ABRIR TELEGRAM", pending)
            .build()
        getSystemService(NotificationManager::class.java).notify(notificationId, notification)
    }

    private fun sendSosSms(contacts: List<EmergencyContact>, mapLink: String?) {
        if (contacts.isEmpty()) return
        val sent = sendSms(contacts.map { it to it.whatsappMessageFor(mapLink) })
        if (sent == null) {
            SafetyStateStore.log("SMS SOS activado pero falta el permiso de SMS")
            return
        }
        SafetyStateStore.log(
            "SMS SOS enviados: $sent/${contacts.size}" +
                if (mapLink != null) " (con enlace de mapa)" else " (sin GPS reciente)"
        )
    }

    /** Envia un SMS a cada destinatario; null cuando falta permiso o SmsManager. */
    private fun sendSms(recipients: List<Pair<EmergencyContact, String>>): Int? {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return null
        val manager = if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        } ?: return null
        var sent = 0
        recipients.forEach { (contact, text) ->
            val number = contact.phone.filter { it.isDigit() || it == '+' }
            if (number.isEmpty()) return@forEach
            val parts = runCatching { manager.divideMessage(text) }.getOrNull() ?: return@forEach
            val ok = runCatching {
                manager.sendMultipartTextMessage(number, null, parts, null, null)
                true
            }.getOrDefault(false)
            if (ok) sent++
        }
        return sent
    }

    /**
     * Arranca el seguimiento de ubicacion del SOS que se acaba de enviar.
     *
     * Se guarda en disco porque el reenvio puede caer en otro proceso: Android
     * puede matar el servicio entre el aviso y el momento en que el movil
     * recupera posicion.
     *
     * [seed] es la posicion que ya llevaba el aviso original (null si salio sin
     * mapa): sirve de referencia para no reenviar el mismo punto nada mas salir.
     */
    private fun armLocationFollowUp(
        eventId: String,
        initialLinkSent: Boolean,
        seed: Location?
    ) {
        val nowWall = System.currentTimeMillis()
        val state = SosLocationFollowUpState(
            eventId = eventId,
            armedAtWall = nowWall,
            initialLinkSent = initialLinkSent,
            lastSentAtWall = if (seed != null) nowWall else null,
            lastLatitude = seed?.latitude,
            lastLongitude = seed?.longitude
        )
        locationFollowUp = state
        locationFollowUpLoaded = true
        if (!SosLocationFollowUpRepository(this).save(state)) {
            SafetyStateStore.log("Seguimiento de ubicacion sin guardar: el reenvio no sobrevive a un reinicio")
        }
    }

    private fun loadLocationFollowUp(): SosLocationFollowUpState? {
        if (!locationFollowUpLoaded) {
            locationFollowUpLoaded = true
            locationFollowUp = SosLocationFollowUpRepository(this).load()
        }
        return locationFollowUp
    }

    private fun clearLocationFollowUp(expectedEventId: String? = null) {
        val current = loadLocationFollowUp() ?: return
        if (expectedEventId != null && current.eventId != expectedEventId) return
        SosLocationFollowUpRepository(this).clear()
        locationFollowUp = null
        // La cola de Telegram es durable: sin este cierre los reenvios de este
        // evento se quedarian en disco aunque el seguimiento ya termine.
        SosLocationFollowUp.jobEventIds(current.eventId).forEach { jobEventId ->
            reportTelegramBot(jobEventId)
        }
    }

    /**
     * Reenvia la posicion cuando el seguimiento esta pendiente. Se llama en cada
     * fix valido, y no hace nada si no hay SOS reciente o si todavia no toca.
     */
    private fun maybeSendLocationFollowUp(location: Location) {
        val state = loadLocationFollowUp() ?: return
        val nowWall = System.currentTimeMillis()
        if (SosLocationFollowUp.isExpired(state, nowWall)) {
            clearLocationFollowUp(state.eventId)
            if (state.sentCount > 0) {
                SafetyStateStore.log("SOS: seguimiento de ubicacion cerrado (${state.sentCount} reenvios)")
            }
            return
        }
        if (!SosLocationFollowUp.shouldSend(state, nowWall, location.latitude, location.longitude)) {
            return
        }
        sendLocationFollowUp(state, nowWall, location)
    }

    /**
     * Un reenvio. Solo SMS y bot de Telegram salen solos: WhatsApp y el enlace
     * t.me necesitan abrir la app y desbloquear la pantalla, asi que en esos
     * canales se deja el aviso manual en la notificacion.
     */
    private fun sendLocationFollowUp(
        state: SosLocationFollowUpState,
        nowWall: Long,
        location: Location
    ) {
        val repository = ContactsRepository(this)
        if (!repository.areSosActionsEnabled()) {
            clearLocationFollowUp(state.eventId)
            return
        }
        val contacts = repository.load()
        val mapLink = googleMapsLink(location.latitude, location.longitude)
        val message = followUpSosMessage(mapLink)
        var smsSent = 0
        if (loadSmsAuto(this) && contacts.isNotEmpty()) {
            smsSent = sendSms(contacts.map { it to message }) ?: 0
        }
        val botContacts = if (repository.isTelegramBotConfigured()) {
            contacts.filter { it.telegramReadyForBot }
        } else {
            emptyList()
        }
        if (botContacts.isNotEmpty()) {
            // Id propio: la cola deduplica por evento y el aviso original ya cerro
            // el suyo, asi que reutilizarlo descartaria el reenvio como repetido.
            TelegramBotOutbox(this).enqueue(
                SosLocationFollowUp.jobEventId(state.eventId, state.sentCount),
                botContacts.map { it.telegramChatId to message }
            )
            processTelegramBotOutbox()
        }
        // El aviso manual se ofrece una sola vez: repetirlo en cada reenvio serian
        // decenas de notificaciones en el movil de quien ya va hacia el accidente.
        val offeredManual = !state.manualOffered && postLocationFollowUpManualActions(contacts, mapLink)
        if (smsSent == 0 && botContacts.isEmpty() && !offeredManual) return

        val recorded = SosLocationFollowUp.recordSent(
            state = state,
            nowWall = nowWall,
            latitude = location.latitude,
            longitude = location.longitude,
            manualOffered = offeredManual
        )
        locationFollowUp = recorded
        SosLocationFollowUpRepository(this).save(recorded)
        val detail = buildString {
            if (smsSent > 0) append(" SMS $smsSent/${contacts.size}")
            if (botContacts.isNotEmpty()) append(" Telegram ${botContacts.size}")
            if (offeredManual) append(" aviso manual en la notificacion")
        }
        SafetyStateStore.log(
            "SOS: ubicacion actualizada enviada (${recorded.sentCount}/${SosLocationFollowUp.MAX_UPDATES})$detail"
        )
    }

    /** Devuelve true si dejo alguna notificacion para enviar a mano. */
    private fun postLocationFollowUpManualActions(
        contacts: List<EmergencyContact>,
        mapLink: String
    ): Boolean {
        val whatsapp = contacts.filter { it.whatsappEnabled }
        val telegram = contacts.filter {
            it.telegramEnabled && !it.telegramReadyForBot && it.telegramUsername.isNotEmpty()
        }
        var posted = 0
        whatsapp.take(MAX_MANUAL_WHATSAPP_NOTIFICATIONS).forEachIndexed { index, contact ->
            postManualWhatsAppAction(
                contact = contact,
                message = followUpSosMessage(mapLink),
                index = index,
                title = "Segu-Luky: ubicacion actualizada del SOS",
                body = "Pulsa para enviar la ubicacion de ${contact.name}",
                requestCode = FOLLOW_UP_WHATSAPP_REQUEST_CODE + index,
                notificationId = FOLLOW_UP_WHATSAPP_NOTIFICATION_ID + index
            )
            posted++
        }
        telegram.take(MAX_MANUAL_WHATSAPP_NOTIFICATIONS).forEachIndexed { index, contact ->
            postManualTelegramAction(
                contact = contact,
                message = followUpSosMessage(mapLink),
                index = index,
                title = "Segu-Luky: ubicacion actualizada del SOS",
                body = "Pulsa para enviar la ubicacion a ${contact.name}",
                requestCode = FOLLOW_UP_TELEGRAM_REQUEST_CODE + index,
                notificationId = FOLLOW_UP_TELEGRAM_NOTIFICATION_ID + index
            )
            posted++
        }
        return posted > 0
    }

    private fun whatsappPackageName(): String? {
        val candidates = listOf("com.whatsapp", "com.whatsapp.w4b")
        return candidates.firstOrNull { pkg ->
            runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess
        }
    }

    private fun startActivityFromBackground(intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            val requestCode = backgroundStartRequestCode and 0x3FFF
            backgroundStartRequestCode += 1
            val pending = PendingIntent.getActivity(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (Build.VERSION.SDK_INT >= 34) {
                val options = ActivityOptions.makeBasic().apply {
                    setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                }
                pending.send(options.toBundle())
            } else {
                pending.send()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun cancelActiveEvent() {
        val active = detector.runtimeState().phase == SafetyPhase.VALIDATING || countdownEndsAt != null
        if (!active) return

        countdownEndsAt = null
        countdownEndsAtWallTime = null
        countdownReason = ""
        activeEventId = null
        nextBeepAt = null
        window.removeCallbacks(stopRideAfterSos)
        rideStopAtSosStartedAt = null
        releaseCountdownWakeLock()
        wakeScreenController.release()
        cancelSosAlarm()
        getSystemService(NotificationManager::class.java).cancel(EMERGENCY_ALERT_NOTIFICATION_ID)
        detector.cancel()
        clearLocationFollowUp()
        SafetyStateStore.log("Evento cancelado por el usuario")

        // Restore the monitoring state from before the SOS was triggered. A
        // process death loses wasMonitoringBeforeEmergency, but monitoringEnabled
        // is persisted, so it is the durable signal.
        if (wasMonitoringBeforeEmergency || monitoringEnabled) {
            monitoringEnabled = true
            wasMonitoringBeforeEmergency = false
            if (!sensorsRegistered) {
                activateMonitoring(preserveDetectorState = true)
            }
            SafetyStateStore.update {
                it.copy(
                    phase = SafetyPhase.MONITORING,
                    detail = "Evento cancelado; monitor rearmado",
                    validationStartedAt = null,
                    immobileSince = null,
                    countdownEndsAt = null
                )
            }
            persistRuntime()
            updateNotification(force = true)
        } else {
            runtimeRepository.clearActiveState()
            stopTicker()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopMonitoringAndService() {
        window.removeCallbacks(stopRideAfterSos)
        rideStopAtSosStartedAt = null
        if (RideRecorder.isRecording) {
            RideRecorder.stop()
        }
        monitoringEnabled = false
        Wt9011Controller.setMonitoring(this, false)
        runtimeRepository.setMonitoringRequested(false)
        wasMonitoringBeforeEmergency = false
        countdownEndsAt = null
        countdownEndsAtWallTime = null
        countdownReason = ""
        activeEventId = null
        // Antes de soltar los sensores: funde la ventana en el perfil y guarda el pico
        // del viaje para poder enseÃ±arlo con el monitor ya detenido.
        saveDeviceProfile(this, adaptive.mergeIntoProfile())
        saveRidePeak(this, detector.ridePeakG)
        adaptive.resetWindow(SystemClock.elapsedRealtime())
        detector.setAdaptiveFloor(adaptive.effectiveThresholdG)
        detector.resetRidePeak()
        detector.resumeMonitoring()
        runtimeRepository.clearActiveState()
        releaseCountdownWakeLock()
        wakeScreenController.release()
        cancelSosAlarm()
        getSystemService(NotificationManager::class.java).cancel(EMERGENCY_ALERT_NOTIFICATION_ID)
        stopTicker()
        unregisterSensors()
        removeLocationUpdates()
        stopVoiceMonitor()
        escalationActive = false
        clearCallTracking()
        dispatchInProgress = false
        cancelEscalationAlarm()
        cancelDispatchWatchdog()
        WhatsAppAutoSend.disarmAll(this)
        TelegramBotOutbox(this).clear()
        EmergencyDispatchRepository(this).clear()
        clearLocationFollowUp()
        unregisterTelephonyListener()
        SafetyStateStore.reset()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun syncDetectorRuntime() {
        // Runs on every motion sensor callback (~50 Hz). Checking the phase is
        // allocation free, so the snapshot is only rebuilt when a validation is
        // actually running, at most RUNTIME_SYNC_INTERVAL_MS apart, and only when
        // the mirrored values really changed. Publishing identical snapshots used
        // to emit a StateFlow update 50 times per second during the whole
        // five minute validation window.
        if (detector.currentPhase != SafetyPhase.VALIDATING || countdownEndsAt != null) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRuntimeSyncAt < RUNTIME_SYNC_INTERVAL_MS) return
        lastRuntimeSyncAt = now
        val state = detector.runtimeState()
        if (state.validationStartedAt == lastSyncedValidationStart &&
            state.immobileSince == lastSyncedImmobileSince
        ) {
            return
        }
        lastSyncedValidationStart = state.validationStartedAt
        lastSyncedImmobileSince = state.immobileSince
        SafetyStateStore.update {
            it.copy(
                validationStartedAt = state.validationStartedAt,
                immobileSince = state.immobileSince,
                countdownEndsAt = null
            )
        }
    }

    private fun persistRuntime() {
        val detectorState = detector.runtimeState()
        val previous = lastPersistedRuntime
        val candidateWallTime = lastQualifiedLocationWallTime
        // A fresher fix updates the wall clock so a restored location stays
        // useful, but rewriting it on every fix would defeat the write cache.
        // A 15 s bucket still leaves the fix well inside the 5 minute map window.
        val wallTime = if (previous?.locationWallTime != null &&
            candidateWallTime != null &&
            abs(candidateWallTime - previous.locationWallTime) < LOCATION_WALL_TIME_PERSIST_INTERVAL_MS
        ) {
            previous.locationWallTime
        } else {
            candidateWallTime
        }
        val runtime = PersistedSafetyRuntime(
            monitoringEnabled = monitoringEnabled,
            phase = if (countdownEndsAt != null) SafetyPhase.COUNTDOWN else detectorState.phase,
            validationStartedAt = detectorState.validationStartedAt,
            immobileSince = detectorState.immobileSince,
            countdownEndsAt = countdownEndsAt,
            countdownEndsAtWallTime = countdownEndsAtWallTime,
            countdownReason = countdownReason,
            eventId = activeEventId,
            latitude = lastQualifiedLocation?.latitude,
            longitude = lastQualifiedLocation?.longitude,
            locationAccuracyMeters = lastAccuracy,
            locationWallTime = wallTime
        )
        if (lastPersistedRuntime.matchesMeaningfully(runtime)) return
        if (runtimeRepository.save(runtime)) {
            lastPersistedRuntime = runtime
        } else {
            SafetyStateStore.log("No se pudo guardar el estado de seguridad")
        }
    }

    private fun publishDetectorState(detail: String) {
        val detectorState = detector.runtimeState()
        SafetyStateStore.update {
            it.copy(
                phase = detectorState.phase,
                detail = detail,
                validationStartedAt = detectorState.validationStartedAt,
                immobileSince = detectorState.immobileSince,
                countdownEndsAt = countdownEndsAt
            )
        }
    }

    private fun publishTelemetry(now: Long, force: Boolean = false) {
        if (!force && now - lastTelemetryUpdateAt < SNAPSHOT_INTERVAL_MS) return
        lastTelemetryUpdateAt = now
        val locationAge = lastQualifiedLocationAt?.let { timestamp ->
            if (now >= timestamp) now - timestamp else Long.MAX_VALUE
        }
        val speedAge = lastSpeedAt?.let { timestamp ->
            if (now >= timestamp) now - timestamp else Long.MAX_VALUE
        }
        val sensorAge = (lastSensorEventAt ?: sensorRegisteredAt)?.let { timestamp ->
            if (now >= timestamp) now - timestamp else Long.MAX_VALUE
        }
        val gpsFresh = locationAge != null &&
            locationAge <= AccidentDetector.RECENT_LOCATION_WINDOW_MS &&
            isGpsProviderEnabled(this)
        val speedFresh = speedAge != null && speedAge <= AccidentDetector.RECENT_LOCATION_WINDOW_MS
        val sensorFresh = sensorsRegistered && sensorAccuracyReliable &&
            sensorAge != null && sensorAge <= SENSOR_STALE_MS
        val orientationAvailable = orientationConfigured && gravityAttitudeSensor != null
        val orientationDetail = when {
            !orientationConfigured -> "Desactivada en configuracion"
            gravityAttitudeSensor == null -> "Sin sensor de gravedad: confirmacion de caida no disponible"
            !orientationCalibrated -> "Gravedad: calibrando actitud de conduccion..."
            else -> orientationTiltDegrees?.let {
                "Inclinacion ${it.toInt()} grados; caida si se mantiene >= ${AccidentDetector.FALL_TILT_THRESHOLD_DEGREES.toInt()} grados 4 s"
            } ?: orientationDescription
        }

        val obdState = ObdLinkController.state.value
        val obdSpeed = obdState.freshSpeed(System.currentTimeMillis())
        val policySpeed = obdSpeed ?: lastSpeed.takeIf {
            speedAge != null && speedAge <= SPEED_POLICY_MAX_AGE_MS
        }
        speedSamplingPolicy.update(policySpeed, now)
        SafetyStateStore.update {
            it.copy(
                vehicleProfile = vehicleProfile,
                obd = obdState,
                gpsAvailable = gpsFresh,
                gpsAccuracyMeters = lastAccuracy,
                gpsFixAgeSeconds = locationAge?.takeIf { age -> age != Long.MAX_VALUE }?.div(1_000L),
                speedKmh = obdSpeed ?: lastSpeed.takeIf { speedFresh },
                sensorAvailable = sensorFresh,
                sensorDetail = if (sensorFresh) sensorDescription else "$sensorDescription: sin datos recientes",
                orientationAvailable = orientationAvailable,
                orientationTiltDegrees = orientationTiltDegrees,
                orientationDetail = orientationDetail
            )
        }
    }

    /**
     * Alimenta el aprendizaje por movil: umbral efectivo, frecuencia de muestreo y
     * ficha del dispositivo. Se ejecuta en cada muestra, asi que solo hace trabajo
     * barato (histograma, comparaciones y, como mucho, un rebindeo por permanencia).
     */
    /**
     * Clasifica el golpe que se acaba de contar (bache grande o accidente) con las
     * senales disponibles. Solo mide: el veredicto se registra y se muestra, pero
     * el disparo del SOS sigue igual hasta validar con datos reales.
     *
     * [trigger] es el instante del golpe, el mismo que acaba de usar el detector:
     * la muestra mas reciente del buffer puede ser bastante posterior (p. ej. al
     * promover un candidato de bolsillo) y entonces la ventana de impacto salia
     * vacia y se inventaba una entrada en el ritmo de badenes.
     */
    private fun assessImpact(trigger: Long) {
        val obdSnapshot = ObdLinkController.state.value
        val now = System.currentTimeMillis()
        val speed = impactSpeed(obdSnapshot, now)
        // Una sola foto del buffer: ancho y secuencia tienen que mirar lo mismo.
        val windowSamples = ImpactSampleRecorder.snapshot()
        val hitAtMs = trigger
        // B4: cada golpe contado entra en la memoria de ritmo.
        impactPeriodicity.record(hitAtMs)
        sequenceHitAtMs = hitAtMs
        val width = ImpactSequence.widthQuality(
            samples = windowSamples,
            thresholdG = detector.effectiveSensitivityG,
            hitAtMs = hitAtMs
        )
        // A - revision externa: el ancho solo alimenta al clasificador si la
        // frecuencia permite medirlo. A 20-50 Hz la tolerancia de 20 ms no resuelve
        // nada y "ancho >= 60 ms" significaria cosas distintas en cada movil, asi
        // que se registra como diagnostico pero no puntua.
        lastHitWidthMs = if (width.reliable) width.widthMs else 0L
        val signals = ImpactSignals(
            peakG = detector.lastHitPeakG,
            thresholdG = detector.effectiveSensitivityG,
            jerkGPerSecond = detector.lastJerkGPerSecond,
            widthMs = lastHitWidthMs,
            speedBeforeKmh = speed,
            // En el instante del golpe todavia no hay "despues": pasarlo igual que
            // "antes" daba una caida de 0 km/h y restaba siempre 6 puntos por
            // "velocidad intacta". El valor real se rellena a los 2 s.
            speedAfterKmh = null,
            rpmAfter = obdSnapshot.rpm,
            attitudeChangeDegrees = orientationTiltDegrees,
            hasVehicleLink = obdSnapshot.isConnected
        )
        val assessment = ImpactClassifier.assess(signals)
        lastImpact = assessment
        // B2: lectura de la secuencia completa (impacto, giro y desaceleracion).
        // De momento solo se registra, igual que el clasificador puntual.
        val confidence = ImpactSequence.orientationConfidence(
            calibrated = orientationCalibrated,
            accuracyReliable = orientationAccuracyReliable
        )
        val secuencia = ImpactSequence.evaluate(
            samples = windowSamples,
            hitAtMs = hitAtMs,
            thresholdG = detector.effectiveSensitivityG,
            speedBeforeKmh = speed,
            speedAfterKmh = null,
            rpmAfter = obdSnapshot.rpm,
            orientationConfidence = confidence,
            gyroConfidence = gyroQualityNow()
        )
        val adaptiveState = adaptive.snapshot()
        val hzReal = adaptiveState.deliveredHz.toInt()
        SafetyStateStore.log(
            "Secuencia: ${secuencia.level.label} (${secuencia.score}, ${secuencia.phase}) - " +
                "giro conf ${formatG(gyroQualityNow())} - $hzReal Hz reales " +
                "(pedidos ${adaptiveState.tier.hz} Hz)"
        )
        if (width.widthMs > 0L) {
            SafetyStateStore.log(
                "Ancho: ${width.widthMs} ms (${width.samplesAbove} muestras, " +
                    "${hzFromInterval(width.sampleIntervalMs)} Hz, " +
                    "tolerancia ${width.toleranceMs} ms, " +
                    (if (width.reliable) "fiable" else "NO fiable: no puntua") + ")"
            )
        }
        SafetyStateStore.update { it.copy(impactAssessment = assessment.summary) }
        SafetyStateStore.log("Golpe: ${assessment.summary}")
        // A los 2 s se mira cuanto ha caido la velocidad: es lo que separa de verdad
        // un bache de una colision. Tambien solo se registra.
        window.postDelayed({
            // Si en estos 2 s ha entrado otro golpe, este veredicto ya es viejo:
            // sobrescribirlo tapaba la medicion del golpe nuevo.
            if (hitAtMs != sequenceHitAtMs) return@postDelayed
            val obdAfter = ObdLinkController.state.value
            val after = impactSpeed(obdAfter, System.currentTimeMillis())
            // B3: a los 2 s la ventana de giro ya tiene datos de verdad. El
            // giroscopio solo se escucha durante la validacion, asi que la lectura
            // tomada justo en el golpe casi siempre llega sin giro; aqui si puede
            // puntuar la rotacion.
            val segunda = ImpactSequence.evaluate(
                samples = ImpactSampleRecorder.snapshot(),
                hitAtMs = hitAtMs,
                thresholdG = detector.effectiveSensitivityG,
                speedBeforeKmh = speed,
                speedAfterKmh = after,
                rpmAfter = obdAfter.rpm,
                orientationConfidence = ImpactSequence.orientationConfidence(
                    calibrated = orientationCalibrated,
                    accuracyReliable = orientationAccuracyReliable
                ),
                gyroConfidence = gyroQualityNow()
            )
            SafetyStateStore.log(
                "Secuencia a los 2 s: ${segunda.level.label} " +
                    "(${segunda.score}, ${segunda.phase})"
            )
            // C - revision externa: el ritmo de badenes solo resta con contexto
            // benigno (el vehiculo siguio circulando). Sin eso, varios golpes
            // regulares pueden ser justo un accidente con impactos multiples.
            if (impactPeriodicity.isRepetitivePattern()) {
                val benigno = benignContext(speed, after, obdAfter.rpm, segunda)
                val ajustada = impactPeriodicity.adjust(segunda, benign = benigno)
                val detalle = impactPeriodicity.description()
                if (!benigno) {
                    SafetyStateStore.log(
                        "Patron repetitivo ($detalle): sin contexto benigno, no resta " +
                            "(${segunda.level.label})"
                    )
                } else {
                    val cambio = if (ajustada.level == segunda.level) {
                        "se mantiene ${ajustada.level.label}"
                    } else {
                        "${segunda.level.label} -> ${ajustada.level.label}"
                    }
                    SafetyStateStore.log("Patron repetitivo ($detalle): $cambio (${ajustada.score})")
                }
            }
            val withDrop = ImpactClassifier.assess(
                signals.copy(speedAfterKmh = after, rpmAfter = obdAfter.rpm)
            )
            lastImpact = withDrop
            SafetyStateStore.update { it.copy(impactAssessment = withDrop.summary) }
            SafetyStateStore.log("Golpe a los 2 s: ${withDrop.summary}")
        }, 2_000L)
        // Revision externa (1.80s): a los 2 s solo hay 2 s de datos, asi que las
        // ventanas de 5 s (desaceleracion) y 15 s (recuperacion) se miran en su
        // propio hito, sobre el mismo golpe. Igual que el resto: solo registro.
        scheduleSequenceMilestone(hitAtMs, speed, ImpactSequence.DECEL_WINDOW_MS)
        scheduleSequenceMilestone(hitAtMs, speed, ImpactSequence.RECOVERY_WINDOW_MS)
    }

    /**
     * Velocidad con la que se clasifica un golpe. El dato del OBD solo vale si
     * es reciente; la ultima velocidad conocida, solo mientras siga
     * representando la situacion actual. Sin ese limite, un dato de hace
     * minutos servia de "antes" y de "despues" a la vez: la caida salia
     * 0 km/h y restaba 6 puntos por "velocidad intacta".
     */
    private fun impactSpeed(snapshot: ObdState, now: Long): Float? {
        snapshot.freshSpeed(now)?.let { return it }
        val at = lastSpeedAt ?: return null
        if (now < at) return null
        return lastSpeed.takeIf { now - at <= IMPACT_SPEED_MAX_AGE_MS }
    }

    /**
     * Reevalua la secuencia en un hito (5 s o 15 s) y lo registra con la cobertura
     * real de la ventana, para no llamar "ventana de 15 s" a una lectura de 2 s.
     * Si mientras tanto ha habido otro golpe, el hito se descarta.
     */
    private fun scheduleSequenceMilestone(hitAtMs: Long, speedBeforeKmh: Float?, windowMs: Long) {
        window.postDelayed({
            if (hitAtMs != sequenceHitAtMs) return@postDelayed
            val samples = ImpactSampleRecorder.snapshot()
            val covered = ImpactSequence.coveredMs(samples, hitAtMs, windowMs)
            if (covered <= 0L) return@postDelayed
            val obd = ObdLinkController.state.value
            val verdict = ImpactSequence.evaluate(
                samples = samples,
                hitAtMs = hitAtMs,
                thresholdG = detector.effectiveSensitivityG,
                speedBeforeKmh = speedBeforeKmh,
                speedAfterKmh = impactSpeed(obd, System.currentTimeMillis()),
                rpmAfter = obd.rpm,
                orientationConfidence = ImpactSequence.orientationConfidence(
                    calibrated = orientationCalibrated,
                    accuracyReliable = orientationAccuracyReliable
                ),
                gyroConfidence = gyroQualityNow()
            )
            val cobertura = if (covered >= windowMs) "completa" else "INCOMPLETA"
            SafetyStateStore.log(
                "Secuencia a los ${windowMs / 1000} s " +
                    "(ventana ${covered / 1000} s, $cobertura): " +
                    "${verdict.level.label} (${verdict.score}, ${verdict.phase})"
            )
        }, windowMs)
    }

    /**
     * B - revision externa: calidad del giro por su propia lectura (frescura y
     * huecos de entrega). No depende de que la orientacion este calibrada: la
     * magnitud en grados/s es valida sin saber como esta colocado el movil.
     */
    private fun gyroQualityNow(): Float = gyroHold.qualityAt(ImpactSampleRecorder.lastAtMs())

    /**
     * C - revision externa: contexto benigno para el ritmo de badenes. Solo si el
     * vehiculo siguio circulando con normalidad se puede restar sospecha; sin dato
     * de velocidad, o con parada/calado, no se resta nada.
     */
    private fun benignContext(
        speedBeforeKmh: Float?,
        speedAfterKmh: Float?,
        rpmAfter: Int?,
        verdict: ImpactSequenceVerdict
    ): Boolean {
        if (verdict.level == ImpactVerdict.CHOQUE) return false
        val before = speedBeforeKmh ?: return false
        val after = speedAfterKmh ?: return false
        if (before - after >= ImpactClassifier.SEVERE_SPEED_DROP_KMH) return false
        if (after <= ImpactClassifier.STOPPED_KMH) return false
        if (rpmAfter != null && rpmAfter == 0) return false
        return true
    }

    private fun hzFromInterval(intervalMs: Float): Int =
        if (intervalMs <= 0f) 0 else (1_000f / intervalMs).toInt()

    private fun onMotionSample(dynamicG: Float, timestamp: Long) {
        // El giro va con la muestra solo si es reciente; si no, la muestra vale con
        // giro 0 y la secuencia no puntua rotacion (mejor no puntuar que inventarla).
        ImpactSampleRecorder.record(timestamp, dynamicG, gyroHold.valueAt(timestamp))
        adaptive.record(dynamicG, timestamp)
        detector.setAdaptiveFloor(adaptive.effectiveThresholdG)
        maybeRebindMotionSensor(timestamp)
        maybeMergeProfile(timestamp)
        publishAdaptiveState(timestamp)
    }

    /**
     * Cambia la frecuencia del sensor de movimiento sin tocar el de gravedad: rebindear
     * solo este sensor conserva la actitud de inclinacion ya aprendida.
     */
    private fun maybeRebindMotionSensor(timestamp: Long) {
        val sensor = primaryMotionSensor ?: return
        if (!sensorsRegistered) return
        if (detector.currentPhase != SafetyPhase.MONITORING) return
        if (!adaptive.shouldRebind(timestamp)) return
        val tier = speedSamplingPolicy.cap(
            adaptive.desiredTier(timestamp),
            detector.currentPhase
        )
        sensorManager.unregisterListener(this, sensor)
        val registered = sensorManager.registerListener(
            this,
            sensor,
            tier.periodUs,
            SENSOR_BATCH_LATENCY_US
        )
        if (!registered) {
            // Nunca dejar el monitor sordo por no poder reajustar la frecuencia.
            val fallback = sensorManager.registerListener(
                this,
                sensor,
                SensorManager.SENSOR_DELAY_GAME,
                SENSOR_BATCH_LATENCY_US
            )
            if (!fallback) {
                sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
            }
            sensorAccuracyReliable = true
            SafetyStateStore.log("No se pudo cambiar el muestreo a ${tier.hz} Hz; se mantiene 50 Hz")
            return
        }
        adaptive.onTierApplied(timestamp, tier)
        SafetyStateStore.log("Muestreo del sensor: ${tier.hz} Hz (${tier.label})")
    }

    /** Vuelca la ventana aprendida en el perfil guardado, como mucho una vez por minuto. */
    private fun maybeMergeProfile(timestamp: Long) {
        if (lastAdaptiveMergeAt != 0L && timestamp - lastAdaptiveMergeAt < PROFILE_MERGE_INTERVAL_MS) return
        lastAdaptiveMergeAt = timestamp
        saveDeviceProfile(this, adaptive.mergeIntoProfile())
    }

    /**
     * Publica la ficha del movil y el umbral efectivo. Throttle de 1 s y solo cuando
     * algun valor cambia: es un StateFlow que observa Compose.
     */
    private fun publishAdaptiveState(timestamp: Long) {
        if (timestamp - lastAdaptivePublishAt < ADAPTIVE_PUBLISH_MS) return
        val adaptiveState = adaptive.snapshot()
        val hz = adaptiveState.deliveredHz.toInt().coerceIn(0, 999)
        val signature = (adaptiveState.effectiveThresholdG * 20f).toInt() * 1_000_000 +
            hz * 10_000 +
            (detector.ridePeakG * 10f).toInt().coerceIn(0, 9_999)
        if (signature == lastAdaptivePublishKey) return
        lastAdaptivePublishAt = timestamp
        lastAdaptivePublishKey = signature
        SafetyStateStore.update {
            it.copy(
                effectiveThresholdG = adaptiveState.effectiveThresholdG,
                ridePeakG = detector.ridePeakG,
                deviceNoiseG = adaptiveState.noiseG,
                deviceP99G = adaptiveState.p99G,
                samplingHz = hz.takeIf { it > 0 },
                adaptationWindowMinutes = adaptiveState.activeMinutes,
                adaptationWindowAuto = adaptiveState.auto,
                learningUsageMs = adaptiveState.usageMs
            )
        }
    }

    private fun formatG(value: Float): String = String.format(Locale.US, "%.1f", value)

    private fun updateMovementLevel(level: Float, dynamicG: Float) {        val now = SystemClock.elapsedRealtime()
        movementLevel = maxOf(level, movementLevel * MOVEMENT_DECAY)
        if (now - lastMovementUpdateAt < MOVEMENT_UPDATE_INTERVAL_MS) return
        // Standing still keeps producing the same rounded values; publishing them
        // would wake the UI five times per second for no visible change.
        val roundedLevel = (movementLevel * 100f).toInt()
        val roundedG = (dynamicG * 10f).toInt()
        if (roundedLevel == lastPublishedMovementLevel && roundedG == lastPublishedMovementG) return
        lastMovementUpdateAt = now
        lastPublishedMovementLevel = roundedLevel
        lastPublishedMovementG = roundedG
        SafetyStateStore.update {
            it.copy(movementLevel = movementLevel, movementG = dynamicG)
        }
    }

    private fun playCountdownBeepIfDue(now: Long, end: Long?) {
        if (end == null || now >= end) return
        val remaining = end - now
        val interval = countdownBeepIntervalMs(remaining)
        if (interval == null) {
            if (remaining > FIRST_BEEP_REMAINING_MS) nextBeepAt = end - FIRST_BEEP_REMAINING_MS
            return
        }
        val scheduled = nextBeepAt ?: now
        if (now >= scheduled) {
            val played = runCatching {
                toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_DURATION_MS)
            }.isSuccess
            if (!played) SafetyStateStore.log("No se pudo reproducir el pitido")
            nextBeepAt = now + interval
        }
    }

    private fun acquireCountdownWakeLock(durationMs: Long) {
        val boundedDuration = durationMs.coerceIn(WAKE_LOCK_GRACE_MS, COUNTDOWN_MS + WAKE_LOCK_GRACE_MS)
        if (countdownWakeLock.isHeld) countdownWakeLock.release()
        countdownWakeLock.acquire(boundedDuration)
    }

    private fun releaseCountdownWakeLock() {
        if (::countdownWakeLock.isInitialized && countdownWakeLock.isHeld) countdownWakeLock.release()
    }

    private fun startLocationForeground(text: String): Boolean = startForegroundSafely(
        mode = ForegroundMode.LOCATION,
        text = text,
        type = withConnectedDeviceType(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
    )

    private fun startSpecialForeground(text: String): Boolean = startForegroundSafely(
        mode = ForegroundMode.SPECIAL,
        text = text,
        type = withConnectedDeviceType(
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
    )

    /**
     * Android 14 exige declarar `connectedDevice` para un servicio en primer
     * plano que mantiene un enlace BLE. Solo se pide si el sensor de vuelco esta
     * activado y hay permiso de Bluetooth; si no, el monitor arranca igual.
     */
    private fun withConnectedDeviceType(base: Int): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return base
        if (vehicleProfile != VehicleProfile.MOTO) return base
        if (!Wt9011Settings.loadEnabled(this)) return base
        if (!Wt9011Controller.hasConnectPermission(this) &&
            !Wt9011Controller.hasScanPermission(this)
        ) {
            return base
        }
        return base or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    }

    private fun startEmergencyForeground(text: String): Boolean =
        if (monitoringEnabled && canUsePreciseLocation()) {
            // Fall back to specialUse when the OS rejects a background
            // location foreground service; the emergency protocol must not
            // die because live GPS is unavailable.
            startLocationForeground(text) || startSpecialForeground(text)
        } else {
            startSpecialForeground(text)
        }

    private fun restoredCountdownEnd(): Long? {
        val elapsedEnd = countdownEndsAt
        val wallEnd = countdownEndsAtWallTime ?: return elapsedEnd?.takeIf {
            it - SystemClock.elapsedRealtime() <= MAX_RESTORED_COUNTDOWN_FUTURE_MS
        }
        val remaining = wallEnd - System.currentTimeMillis()
        if (remaining < -MAX_RESTORED_COUNTDOWN_LATENESS_MS) return null
        if (remaining > MAX_RESTORED_COUNTDOWN_FUTURE_MS) return null
        return SystemClock.elapsedRealtime() + remaining.coerceAtLeast(0L)
    }

    private fun sosAlarmIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        SOS_ALARM_REQUEST_CODE,
        Intent(this, SosAlarmReceiver::class.java).setAction(SosAlarmReceiver.ACTION_COMPLETE_SOS),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun scheduleSosAlarm() {
        val triggerAt = countdownEndsAtWallTime ?: return
        if (!scheduleExactOrInexact(triggerAt, sosAlarmIntent(), "respaldo de cuenta atras")) {
            SafetyStateStore.log("No se pudo programar respaldo de cuenta atras")
        }
    }

    private fun cancelSosAlarm() {
        if (!::alarmManager.isInitialized) return
        runCatching { alarmManager.cancel(sosAlarmIntent()) }
    }

    private fun startForegroundSafely(
        mode: ForegroundMode,
        text: String,
        type: Int
    ): Boolean {
        val withMicrophone = withMicrophoneType(type)
        if (withMicrophone == type) return attemptStartForeground(mode, text, type, logFailure = true)
        if (attemptStartForeground(mode, text, withMicrophone, logFailure = false)) return true
        SafetyStateStore.log(
            "Android rechazo el tipo microfono; la activacion por voz puede quedar silenciada"
        )
        return attemptStartForeground(mode, text, type, logFailure = true)
    }

    /**
     * Android 14 y posteriores solo entregan audio a un servicio en primer plano
     * cuando declara el tipo `microphone`, y sin el las muestras llegan a cero: el
     * vigilante de voz escuchaba para siempre sin oir nada. El tipo se anade solo
     * cuando hace falta y se permite, porque pedirlo sin RECORD_AUDIO hace fallar
     * el propio `startForeground`.
     */
    private fun withMicrophoneType(base: Int): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return base
        if (!loadVoiceKeywordsGate(this)) return base
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) return base
        return base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    }

    /** Re-aplica el tipo de primer plano tras cambiar el interruptor de voz. */
    private fun refreshForegroundType() {
        val mode = foregroundMode
        if (mode == ForegroundMode.NONE) return
        val text = lastNotificationText ?: "Monitor de seguridad activo"
        when (mode) {
            ForegroundMode.LOCATION -> startLocationForeground(text)
            ForegroundMode.SPECIAL -> startSpecialForeground(text)
            ForegroundMode.NONE -> Unit
        }
    }

    private fun attemptStartForeground(
        mode: ForegroundMode,
        text: String,
        type: Int,
        logFailure: Boolean
    ): Boolean {
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(text), type)
            foregroundMode = mode
            true
        } catch (error: SecurityException) {
            if (logFailure) {
                SafetyStateStore.log("Inicio de servicio rechazado: ${error.message.orEmpty()}")
            }
            false
        } catch (error: IllegalArgumentException) {
            if (logFailure) {
                SafetyStateStore.log("Tipo de servicio no valido: ${error.message.orEmpty()}")
            }
            false
        } catch (error: RuntimeException) {
            if (logFailure) {
                SafetyStateStore.log("Android rechazo el servicio: ${error.message.orEmpty()}")
            }
            false
        }
    }

    private fun updateNotification(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotificationUpdateAt < NOTIFICATION_INTERVAL_MS) return
        val snapshot = SafetyStateStore.snapshot.value
        val text = when (snapshot.phase) {
            SafetyPhase.COUNTDOWN -> {
                val seconds = countdownEndsAt?.let { remainingSeconds(it, now) } ?: 0L
                "SOS en ${seconds}s; pulsa CANCELAR si estas bien"
            }
            SafetyPhase.VALIDATING -> "Validando posible impacto"
            SafetyPhase.FALL_CANDIDATE -> "POSIBLE CAIDA: verificando inclinacion"
            else -> if (RideRecorder.isRecording) {
                "Recorrido en curso; monitor de seguridad activo"
            } else {
                "Monitor de seguridad activo"
            }
        }
        if (!force && text == lastNotificationText) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
        lastNotificationText = text
        lastNotificationUpdateAt = now
    }

    private fun notification(text: String, onlyAlertOnce: Boolean = true): Notification {
        val emergency = countdownEndsAt != null
        val channelId = if (emergency) EMERGENCY_CHANNEL_ID else MONITOR_CHANNEL_ID
        val builder = NotificationCompat.Builder(this, channelId)
            .setContentTitle(if (emergency) "Segu-Luky: SOS ACTIVO" else "Segu-Luky")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setOngoing(true)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setCategory(if (emergency) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_SERVICE)
            .setPriority(if (emergency) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )

        if (emergency) {
            val cancelIntent = Intent(this, SafetyMonitorService::class.java).setAction(ACTION_CANCEL)
            val cancelPendingIntent = PendingIntent.getForegroundService(
                this,
                1,
                cancelIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "CANCELAR", cancelPendingIntent)
        }
        return builder.build()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                MONITOR_CHANNEL_ID,
                "Monitor de seguridad",
                NotificationManager.IMPORTANCE_LOW
            )
        )
        manager.createNotificationChannel(
            NotificationChannel(
                EMERGENCY_CHANNEL_ID,
                "Alertas SOS",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Cuenta atras y acciones de emergencia"
                enableVibration(true)
            }
        )
    }

    private fun failAndStop(message: String) {
        // Don't erase a persisted countdown - the SOS is still active
        if (countdownEndsAt != null) {
            SafetyStateStore.log("Error durante cuenta atras: $message")
            SafetyStateStore.update { it.copy(detail = message) }
            return
        }
        monitoringEnabled = false
        wasMonitoringBeforeEmergency = false
        runtimeRepository.clearActiveState()
        SafetyStateStore.update {
            it.copy(
                phase = SafetyPhase.STOPPED,
                detail = message,
                validationStartedAt = null,
                immobileSince = null,
                countdownEndsAt = null
            )
        }
        SafetyStateStore.log(message)
        if (foregroundMode != ForegroundMode.NONE) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private val window by lazy { android.os.Handler(Looper.getMainLooper()) }

    private enum class ForegroundMode { NONE, LOCATION, SPECIAL }

    companion object {
        private const val MONITOR_CHANNEL_ID = "interseg_monitor"
        internal const val EMERGENCY_CHANNEL_ID = "interseg_emergency_v2"
        private const val NOTIFICATION_ID = 1001
        private const val EMERGENCY_ALERT_NOTIFICATION_ID = 1002
        private const val COUNTDOWN_MS = 30_000L
        /** Tras lanzar el SOS se deja grabar 30 s mas y se cierra el recorrido. */
        private const val RIDE_STOP_AFTER_SOS_MS = 30_000L
        private const val FIRST_BEEP_REMAINING_MS = 20_000L
        private const val WAKE_LOCK_GRACE_MS = 5_000L
        private const val TICK_COUNTDOWN_INTERVAL_MS = 100L
        private const val TICK_MONITOR_INTERVAL_MS = 5_000L
        private const val SNAPSHOT_INTERVAL_MS = 1_000L
        private const val NOTIFICATION_INTERVAL_MS = 1_000L
        private const val MOVEMENT_UPDATE_INTERVAL_MS = 200L
    private const val RUNTIME_SYNC_INTERVAL_MS = 250L
        private const val MOVEMENT_DECAY = 0.78f
        private const val BEEP_DURATION_MS = 120
        private const val LOCATION_INTERVAL_INITIAL_MS = 2_000L
        private const val LOCATION_INTERVAL_ROUTINE_MS = 20_000L
        private const val LOCATION_INTERVAL_VALIDATION_MS = 2_000L
        private const val LOCATION_INTERVAL_RIDE_MS = 1_000L
        private const val MAX_RIDE_LOCATION_GAP_MS = 30_000L
        private const val RIDE_START_LOCATION_MAX_AGE_MS = 5_000L
        private const val SPEED_POLICY_MAX_AGE_MS = 30_000L
        /**
         * Edad maxima de la ultima velocidad conocida para clasificar un golpe.
         * Con GPS a 1 Hz, cinco segundos ya no describen la maniobra.
         */
        private const val IMPACT_SPEED_MAX_AGE_MS = 5_000L
        private const val LOCATION_MIN_DISTANCE_ROUTINE_M = 25f
        /** Keeps a stationary last fix usable for the map link after routine GPS slows down. */
        private const val MAP_LINK_LOCATION_WINDOW_MS = 5 * 60_000L
        private const val LOCATION_WALL_TIME_PERSIST_INTERVAL_MS = 15_000L
        private const val SENSOR_BATCH_LATENCY_US = 250_000
    // La gravedad solo confirma una inclinacion sostenida: 5 Hz sobran.
    private const val GRAVITY_PERIOD_US = 200_000
        private const val ADAPTIVE_PUBLISH_MS = 1_000L
        private const val PROFILE_MERGE_INTERVAL_MS = 60_000L
        private const val FALL_SUSTAINED_TILT_MS = 4_000L
        private const val FALL_CALIBRATION_MS = 2_000L
        /** Keeps the screen awake while a fall candidate may still be confirmed. */
        private const val CANDIDATE_SCREEN_WAKE_MS = 20_000L
        private const val WHATSAPP_SCREEN_WAKE_MS = 40_000L
        private const val TELEGRAM_BOT_WAKE_LOCK_MS = 120_000L
        private const val UPRIGHT_ABORT_SAMPLES = 12
        private const val SENSOR_STALE_MS = 5_000L
        private const val MAX_RESTORED_COUNTDOWN_LATENESS_MS = 2 * 60_000L
        private const val MAX_RESTORED_COUNTDOWN_FUTURE_MS = 60_000L
        private const val SOS_ALARM_REQUEST_CODE = 2001
        private const val MANUAL_WHATSAPP_REQUEST_CODE = 2002
        private const val MANUAL_WHATSAPP_NOTIFICATION_ID = 1003
        private const val MANUAL_TELEGRAM_REQUEST_CODE = 2012
        private const val MANUAL_TELEGRAM_NOTIFICATION_ID = 1013
        private const val MAX_MANUAL_WHATSAPP_NOTIFICATIONS = 5
        // Avisos manuales del reenvio de ubicacion: ids propios para no pisar los
        // del SOS original.
        private const val FOLLOW_UP_WHATSAPP_REQUEST_CODE = 2100
        private const val FOLLOW_UP_WHATSAPP_NOTIFICATION_ID = 1100
        private const val FOLLOW_UP_TELEGRAM_REQUEST_CODE = 2120
        private const val FOLLOW_UP_TELEGRAM_NOTIFICATION_ID = 1120
        private const val ESCALATION_ALARM_REQUEST_CODE = 2003
        private const val CALL_ESCALATION_TIMEOUT_MS = 60_000L
        private const val DISPATCH_WATCHDOG_REQUEST_CODE = 2004
        private const val DISPATCH_WATCHDOG_INITIAL_MS = 10_000L
        private const val DISPATCH_WATCHDOG_RETRY_MS = 10_000L
        private const val DISPATCH_WATCHDOG_MAX_AGE_MS = 10 * 60_000L
        private const val MAX_QUALIFIED_GPS_ACCURACY_METERS = 100f
        private const val MAX_SPEED_ACCURACY_MS = 5f
        private const val ACTION_START = "com.intercom.segluky.START"
        private const val ACTION_START_RIDE = "com.intercom.segluky.START_RIDE"
        private const val ACTION_STOP_RIDE = "com.intercom.segluky.STOP_RIDE"
        internal const val ACTION_ALARM_COMPLETE = "com.intercom.segluky.ALARM_COMPLETE"
        internal const val ACTION_WHATSAPP_ADVANCE = "com.intercom.segluky.WHATSAPP_ADVANCE"
        internal const val ACTION_RELOAD_CONFIG = "com.intercom.segluky.RELOAD_CONFIG"
        internal const val ACTION_ESCALATE = "com.intercom.segluky.ESCALATE"
        internal const val ACTION_DISPATCH_WATCHDOG = "com.intercom.segluky.DISPATCH_WATCHDOG"
        private const val ACTION_CONFIRM = "com.intercom.segluky.CONFIRM"
        private const val ACTION_CANCEL = "com.intercom.segluky.CANCEL"
        private const val ACTION_STOP = "com.intercom.segluky.STOP"
        private const val ACTION_SET_SENSITIVITY = "com.intercom.segluky.SET_SENSITIVITY"
        private const val EXTRA_SENSITIVITY_G = "sensitivity_g"
        private const val PREFERENCES = "segu_prefs"
        private const val KEY_SENSITIVITY_G = "sensitivity_g"
        private const val KEY_ADAPTATION_WINDOW_MODE = "adaptation_window_mode"
        private const val KEY_MOUNT_PROFILE = "mount_profile"
        private const val KEY_VEHICLE_PROFILE = "vehicle_profile"
        private const val KEY_DEVICE_NOISE_G = "device_noise_g"
        private const val KEY_DEVICE_P99_G = "device_p99_g"
        private const val KEY_DEVICE_HZ = "device_hz"
        private const val KEY_DEVICE_USAGE_MS = "device_usage_ms"
        private const val KEY_RIDE_PEAK_G = "ride_peak_g"
        private const val KEY_RIDE_PEAK_AT = "ride_peak_at"
        private const val KEY_FALL_ORIENTATION_GATE = "fall_orientation_gate"
        private const val KEY_VOICE_KEYWORDS_GATE = "voice_keywords_gate"
        private const val KEY_SMS_AUTO = "sms_sos_auto"

        fun start(context: Context) {
            send(context, ACTION_START)
        }

        /**
         * Arranca una grabacion solo si el vehiculo es MOTO y el WT9011 esta
         * conectado y calibrado. Devuelve false sin arrancar el servicio si no
         * se cumple; la pantalla usa ese false para explicar el motivo.
         */
        fun startRide(context: Context): Boolean {
            if (loadVehicleProfile(context) != VehicleProfile.MOTO) return false
            if (!Wt9011Controller.state.value.functional) return false
            send(context, ACTION_START_RIDE)
            return true
        }

        fun stopRide(context: Context) {
            send(context, ACTION_STOP_RIDE)
        }

        fun stop(context: Context) {
            SafetyRuntimeRepository(context).apply {
                setMonitoringRequested(false)
                clearActiveState()
            }
            WhatsAppAutoSend.disarmAll(context)
            TelegramBotOutbox(context).clear()
            EmergencyDispatchRepository(context).clear()
            context.stopService(Intent(context, SafetyMonitorService::class.java))
            SafetyStateStore.reset()
        }

        fun confirm(context: Context) = send(context, ACTION_CONFIRM)
        fun cancel(context: Context) = send(context, ACTION_CANCEL)
        fun notifyConfigChanged(context: Context) {
            // With the monitor stopped there is no live configuration to reload.
            // Starting the service only to stop it again runs onDestroy(), which
            // resets SafetyStateStore and can undo the vehicle/profile just saved.
            if (SafetyStateStore.snapshot.value.phase == SafetyPhase.STOPPED) return
            send(context, ACTION_RELOAD_CONFIG)
        }

        fun saveSensitivity(context: Context, g: Float) {
            val value = g.coerceIn(AccidentDetector.MIN_SENSITIVITY_G, AccidentDetector.MAX_SENSITIVITY_G)
            val vehicle = loadVehicleProfile(context)
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putFloat(vehicle.key(KEY_SENSITIVITY_G), value).apply()
        }

        fun setSensitivity(context: Context, g: Float) {
            saveSensitivity(context, g)
        }

        fun loadSensitivity(context: Context): Float {
            val vehicle = loadVehicleProfile(context)
            return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getFloat(vehicle.key(KEY_SENSITIVITY_G), vehicle.defaultSensitivityG)
                .coerceIn(AccidentDetector.MIN_SENSITIVITY_G, AccidentDetector.MAX_SENSITIVITY_G)
        }

        /** Guarda la ventana de aprendizaje y recarga la configuracion si el monitor vive. */
        internal fun setAdaptationWindow(context: Context, mode: AdaptationWindowMode) {
            saveAdaptationWindowMode(context, mode)
            SafetyStateStore.update {
                it.copy(
                    adaptationWindowAuto = mode.isAuto,
                    adaptationWindowMinutes = if (mode.isAuto) it.adaptationWindowMinutes else mode.minutes
                )
            }
            SafetyStateStore.log("Ventana de adaptacion: ${adaptationWindowLabel(mode)}")
            if (SafetyStateStore.snapshot.value.phase != SafetyPhase.STOPPED) {
                notifyConfigChanged(context)
            }
        }

        internal fun adaptationWindowLabel(mode: AdaptationWindowMode): String =
            if (mode.isAuto) "automatica" else "${mode.minutes} min"

        internal fun loadAdaptationWindowMode(context: Context): AdaptationWindowMode =
            AdaptationWindowMode.fromId(
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                    .getString(
                        loadVehicleProfile(context).key(KEY_ADAPTATION_WINDOW_MODE),
                        AdaptationWindowMode.AUTO.id
                    )
            )

        private fun saveAdaptationWindowMode(context: Context, mode: AdaptationWindowMode) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putString(
                    loadVehicleProfile(context).key(KEY_ADAPTATION_WINDOW_MODE),
                    mode.id
                ).apply()
        }

        /** Perfil de vehiculo activo: Movil, Coche o Moto. */
        internal fun loadVehicleProfile(context: Context): VehicleProfile =
            VehicleProfile.fromId(
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                    .getString(KEY_VEHICLE_PROFILE, VehicleProfile.PHONE.id)
            )

        /**
         * Cambia el perfil mientras el monitor esta detenido. El primer uso de un
         * perfil arranca con el nivel y los interruptores que pide ese vehiculo
         * (el coche con mas nivel que la moto) y hereda la ventana ADAPT. actual.
         */
        internal fun setVehicleProfile(context: Context, vehicle: VehicleProfile): Boolean {
            if (SafetyStateStore.snapshot.value.phase != SafetyPhase.STOPPED) return false
            val previous = loadVehicleProfile(context)
            if (previous == vehicle) return true
            val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            if (vehicle != VehicleProfile.PHONE && !hasVehicleSettings(context, vehicle)) {
                preferences.edit()
                    .putFloat(
                        vehicle.key(KEY_SENSITIVITY_G),
                        vehicle.defaultSensitivityG
                    )
                    .putString(
                        vehicle.key(KEY_ADAPTATION_WINDOW_MODE),
                        preferences.getString(
                            VehicleProfile.PHONE.key(KEY_ADAPTATION_WINDOW_MODE),
                            AdaptationWindowMode.AUTO.id
                        ) ?: AdaptationWindowMode.AUTO.id
                    )
                    .putBoolean(
                        vehicle.key(KEY_VOICE_KEYWORDS_GATE),
                        vehicle.defaultVoiceGate
                    )
                    .putBoolean(
                        vehicle.key(KEY_FALL_ORIENTATION_GATE),
                        vehicle.defaultFallGate
                    )
                    .apply()
            }
            // Si el soporte elegido no existe en este vehiculo (deposito en coche), se pasa
            // al que corresponde para no dejar una combinacion imposible.
            if (loadMountProfile(context) !in vehicle.allowedMounts) {
                setMountProfile(context, vehicle.defaultMount)
            }
            preferences.edit().putString(KEY_VEHICLE_PROFILE, vehicle.id).apply()
            // El sensor externo de vuelco es exclusivo de MOTO.
            if (vehicle != VehicleProfile.MOTO) {
                Wt9011Controller.setPreview(context, false)
                Wt9011Controller.setMonitoring(context, false)
            }
            SafetyStateStore.log("Vehiculo: ${vehicle.label}")
            return true
        }

        /** true cuando ese perfil ya tiene ajustes propios guardados. */
        internal fun hasVehicleSettings(context: Context, vehicle: VehicleProfile): Boolean =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .contains(vehicle.key(KEY_SENSITIVITY_G))

        internal fun loadMountProfile(context: Context): MountProfile =
            MountProfile.fromId(
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                    .getString(KEY_MOUNT_PROFILE, MountProfile.UNDEFINED.id)
            )

        /**
         * Cambia el soporte mientras el monitor esta detenido. El primer soporte
         * definido hereda el perfil global existente; los siguientes empiezan de
         * cero para no mezclar ruido de montajes distintos.
         */
        internal fun setMountProfile(context: Context, mount: MountProfile): Boolean {
            if (SafetyStateStore.snapshot.value.phase != SafetyPhase.STOPPED) return false
            val previous = loadMountProfile(context)
            if (previous == mount) return true
            if (mount.isDefined &&
                previous == MountProfile.UNDEFINED &&
                !hasDeviceProfile(context, mount)
            ) {
                saveDeviceProfileFor(context, mount, loadDeviceProfileFor(context, MountProfile.UNDEFINED))
            }
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putString(KEY_MOUNT_PROFILE, mount.id).apply()
            SafetyStateStore.log("Soporte del movil: ${mount.label}")
            return true
        }

        internal fun loadDeviceProfile(context: Context): DeviceProfile =
            loadDeviceProfileFor(context, loadMountProfile(context))

        internal fun saveDeviceProfile(context: Context, profile: DeviceProfile) {
            saveDeviceProfileFor(context, loadMountProfile(context), profile)
        }

        /** Olvida el perfil aprendido del soporte actual; el movil vuelve a empezar. */
        internal fun resetDeviceProfile(context: Context) {
            saveDeviceProfile(context, DeviceProfile())
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_RIDE_PEAK_G)
                .remove(KEY_RIDE_PEAK_AT)
                .apply()
        }

        private fun loadDeviceProfileFor(context: Context, mount: MountProfile): DeviceProfile {
            val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            return DeviceProfile(
                noiseG = preferences.getFloat(deviceKey(KEY_DEVICE_NOISE_G, mount), 0f),
                p99G = preferences.getFloat(deviceKey(KEY_DEVICE_P99_G, mount), 0f),
                deliveredHz = preferences.getFloat(deviceKey(KEY_DEVICE_HZ, mount), 0f),
                usageMs = preferences.getLong(deviceKey(KEY_DEVICE_USAGE_MS, mount), 0L)
            )
        }

        private fun saveDeviceProfileFor(context: Context, mount: MountProfile, profile: DeviceProfile) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putFloat(deviceKey(KEY_DEVICE_NOISE_G, mount), profile.noiseG)
                .putFloat(deviceKey(KEY_DEVICE_P99_G, mount), profile.p99G)
                .putFloat(deviceKey(KEY_DEVICE_HZ, mount), profile.deliveredHz)
                .putLong(deviceKey(KEY_DEVICE_USAGE_MS, mount), profile.usageMs)
                .apply()
        }

        private fun hasDeviceProfile(context: Context, mount: MountProfile): Boolean =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .contains(deviceKey(KEY_DEVICE_USAGE_MS, mount))

        private fun deviceKey(base: String, mount: MountProfile): String =
            if (mount.isDefined) "${base}_${mount.id}" else base

        internal fun loadRidePeak(context: Context): Float =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getFloat(KEY_RIDE_PEAK_G, 0f)

        internal fun loadRidePeakAt(context: Context): Long =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getLong(KEY_RIDE_PEAK_AT, 0L)

        private fun saveRidePeak(context: Context, g: Float) {
            val value = if (g.isFinite()) g.coerceAtLeast(0f) else 0f
            // Por debajo del minimo interesante no se guarda nada: un pico de 0,03 g
            // por llevar el movil en la mano solo ensuciaba la pantalla con "0.0 g".
            if (value < SensitivityAdvisor.MIN_PEAK_G) {
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                    .edit().remove(KEY_RIDE_PEAK_G).remove(KEY_RIDE_PEAK_AT).apply()
                return
            }
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putFloat(KEY_RIDE_PEAK_G, value)
                .putLong(KEY_RIDE_PEAK_AT, System.currentTimeMillis())
                .apply()
        }

        fun canScheduleExactAlarms(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                (context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() ?: false)

        fun loadFallOrientationGate(context: Context): Boolean {
            val vehicle = loadVehicleProfile(context)
            return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(vehicle.key(KEY_FALL_ORIENTATION_GATE), vehicle.defaultFallGate)
        }

        fun saveFallOrientationGate(context: Context, enabled: Boolean) {
            val vehicle = loadVehicleProfile(context)
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(vehicle.key(KEY_FALL_ORIENTATION_GATE), enabled).apply()
        }

        fun loadVoiceKeywordsGate(context: Context): Boolean {
            val vehicle = loadVehicleProfile(context)
            return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(vehicle.key(KEY_VOICE_KEYWORDS_GATE), vehicle.defaultVoiceGate)
        }

        fun loadSmsAuto(context: Context): Boolean =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_SMS_AUTO, false)

        fun saveSmsAuto(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SMS_AUTO, enabled).apply()
        }

        fun saveVoiceKeywordsGate(context: Context, enabled: Boolean) {
            val vehicle = loadVehicleProfile(context)
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(vehicle.key(KEY_VOICE_KEYWORDS_GATE), enabled).apply()
        }

        fun hasPreciseLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        fun isGpsProviderEnabled(context: Context): Boolean = runCatching {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        }.getOrDefault(false)

        private fun remainingSeconds(end: Long, now: Long): Long =
            ((end - now).coerceAtLeast(0L) + 999L) / 1_000L

        private fun send(context: Context, action: String) {
            val intent = Intent(context, SafetyMonitorService::class.java).setAction(action)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: RuntimeException) {
                SafetyStateStore.update {
                    it.copy(
                        phase = SafetyPhase.STOPPED,
                        detail = "Android rechazo el inicio: ${error.message.orEmpty()}"
                    )
                }
            }
        }
    }
}
