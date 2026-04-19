package dev.robin.flip_2_dnd.services

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import dev.robin.flip_2_dnd.domain.repository.SettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs


private const val TAG = "SensorService"

class SensorService(
	context: Context,
	private val settingsRepository: SettingsRepository
) {

	private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
	private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
	private val gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
	private val proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
	private val lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)

	private val _orientation = MutableStateFlow("Face up")
	val orientation: StateFlow<String> = _orientation

	private var lastAccelReading = FloatArray(3)
	private var lastGyroReading = FloatArray(3)
	private var lastProximity = Float.MAX_VALUE
	private var lastLight = Float.MAX_VALUE

	private var isProcessing = false
	private var isRegistered = false

	// Settings
	private var sensitivity = 0.5f
	private var highSensitivityMode = false
	private var pocketDetectionEnabled = true
	private var lightThreshold = 5f

	// SERVICE COROUTINE SCOPE
	private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

	// LOW‑PASS FILTER FOR LIGHT
	private var filteredLight = Float.MAX_VALUE
	private val lightAlpha = 0.8f

	// FILTERED PROXIMITY (2 frames)
	private var filteredNear = false
	private var nearCount = 0

	// ANTI‑REBOND STABILITY (200 ms)
	private var stableSince = 0L
	private val stableDelay = 200L

	init {
		// === SETTINGS LISTENERS (single scope) ===

		serviceScope.launch {
			settingsRepository.getFlipSensitivity().collectLatest {
				sensitivity = it
				Log.d(TAG, "Sensitivity = $sensitivity")
			}
		}

		serviceScope.launch {
			settingsRepository.getHighSensitivityModeEnabled().collectLatest {
				highSensitivityMode = it
				Log.d(TAG, "HighSensitivity = $highSensitivityMode")
			}
		}

		serviceScope.launch {
			settingsRepository.getPocketDetectionEnabled().collectLatest {
				pocketDetectionEnabled = it
				Log.d(TAG, "PocketDetection = $pocketDetectionEnabled")
			}
		}

		serviceScope.launch {
			settingsRepository.getLightThreshold().collectLatest {
				lightThreshold = it
				Log.d(TAG, "LightThreshold = $lightThreshold")
			}
		}
	}

	private val sensorListener = object : SensorEventListener {
		override fun onSensorChanged(event: SensorEvent) {
			when (event.sensor.type) {

				Sensor.TYPE_ACCELEROMETER -> {
					lastAccelReading = event.values.clone()
					processOrientation()
				}

				Sensor.TYPE_GYROSCOPE -> {
					lastGyroReading = event.values.clone()
				}

				Sensor.TYPE_PROXIMITY -> {
					val nearRaw = (event.values[0] == 0f)

					if (nearRaw) nearCount++ else nearCount = 0

					filteredNear = nearCount >= 2
					lastProximity = if (filteredNear) 0f else Float.MAX_VALUE
				}

				Sensor.TYPE_LIGHT -> {
					val raw = event.values[0]

					filteredLight =
						if (filteredLight == Float.MAX_VALUE) raw
						else lightAlpha * filteredLight + (1 - lightAlpha) * raw

					lastLight = filteredLight
				}
			}
		}

		override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
	}

	fun startMonitoring() {
		if (isRegistered) return

		if (accelerometer == null || gyroscope == null) {
			Log.e(TAG, "Required sensors missing")
			return
		}

		val ok = sensorManager.registerListener(sensorListener, accelerometer, SensorManager.SENSOR_DELAY_UI) &&
				sensorManager.registerListener(sensorListener, gyroscope, SensorManager.SENSOR_DELAY_UI) &&
				sensorManager.registerListener(sensorListener, proximitySensor, SensorManager.SENSOR_DELAY_UI) &&
				sensorManager.registerListener(sensorListener, lightSensor, SensorManager.SENSOR_DELAY_UI)

		if (!ok) {
			Log.e(TAG, "Sensor registration failed")
			sensorManager.unregisterListener(sensorListener)
			return
		}

		isRegistered = true
	}

	fun stopMonitoring() {
		if (!isRegistered) return

		sensorManager.unregisterListener(sensorListener)
		serviceScope.coroutineContext.cancelChildren()
		isRegistered = false
	}

	private fun processOrientation() {
		if (isProcessing) return
		isProcessing = true

		val x = lastAccelReading[0]
		val y = lastAccelReading[1]
		val z = lastAccelReading[2]

		// === CALCUL ===

		val gyroThreshold = 0.1f - (sensitivity * 0.08f)
		val accelThreshold = 9f + ((1f - sensitivity) * 1f)

		val isStable =
			abs(lastGyroReading[0]) < gyroThreshold &&
			abs(lastGyroReading[1]) < gyroThreshold &&
			abs(lastGyroReading[2]) < gyroThreshold

		// Anti-rebond temps
		if (isStable) {
			if (stableSince == 0L) stableSince = System.currentTimeMillis()
		} else {
			stableSince = 0L
		}

		val isStableTimeOk =
			stableSince != 0L &&
			(System.currentTimeMillis() - stableSince >= stableDelay)

		val isHorizontal = abs(z) > 7 && abs(x) < 3 && abs(y) < 3
		val isNear = filteredNear
		val isDark = lastLight < lightThreshold

		val isInPocket =
			pocketDetectionEnabled &&
			isNear &&
			!isHorizontal &&
			isDark

		// === POCKET OVERRIDE ===
		if (isInPocket) {
			if (_orientation.value != "Face up") {
				_orientation.value = "Face up"
				Log.d(TAG, "Pocket detected → forcing Face up")
			}
			isProcessing = false
			return
		}

		// === ORIENTATION NORMAL ===

		val isFaceDown = z < 0 && abs(z) >= accelThreshold && isHorizontal
		val isFaceUp = z > 0 && abs(z) >= accelThreshold && isHorizontal

		val newOrientation = when {
			isFaceDown && isStableTimeOk -> "Face down"
			isFaceUp -> "Face up"
			highSensitivityMode -> "Face up"
			else -> _orientation.value
		}

		if (newOrientation != _orientation.value) {
			_orientation.value = newOrientation
		}

		isProcessing = false
	}
}
