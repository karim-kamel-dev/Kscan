package com.example.capture

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.example.model.CameraPose
import com.example.model.Vec3
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.cos
import kotlin.math.sin

/**
 * Tracks live 6-DoF-assisted device orientation & incremental motion using Android SensorManager
 * (TYPE_ROTATION_VECTOR + TYPE_LINEAR_ACCELERATION) for AR grid coverage and scan dome locking.
 */
class PoseTracker(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)

    private val _pose = MutableStateFlow(CameraPose())
    val pose: StateFlow<CameraPose> = _pose.asStateFlow()

    private val _sensorsAvailable = MutableStateFlow(rotationSensor != null)
    val sensorsAvailable: StateFlow<Boolean> = _sensorsAvailable.asStateFlow()

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var velocity = Vec3(0f, 0f, 0f)
    private var position = Vec3(0f, 1.4f, 0f)
    private var lastAccelNs = 0L
    private var yawOffsetDeg = 0f
    private var hasInitialYaw = false

    fun start() {
        rotationSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        accelSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
    }

    fun recenterOrigin() {
        yawOffsetDeg += _pose.value.yawDeg
        position = Vec3(0f, 1.4f, 0f)
        velocity = Vec3(0f, 0f, 0f)
        _pose.value = _pose.value.copy(position = position, yawDeg = 0f)
    }

    /**
     * Allows manual orbit/sweep adjustment in Sensorless/Emulator testing or fine calibration.
     */
    fun nudgePose(deltaYawDeg: Float, deltaPitchDeg: Float, forwardStepMeters: Float = 0f) {
        val current = _pose.value
        val newYaw = (current.yawDeg + deltaYawDeg + 360f) % 360f
        val newPitch = (current.pitchDeg + deltaPitchDeg).coerceIn(-75f, 75f)
        val yawRad = Math.toRadians(newYaw.toDouble()).toFloat()
        val nextPos = Vec3(
            (current.position.x + sin(yawRad) * forwardStepMeters).coerceIn(-6f, 6f),
            current.position.y,
            (current.position.z - cos(yawRad) * forwardStepMeters).coerceIn(-6f, 6f)
        )
        position = nextPos
        _pose.value = current.copy(
            position = nextPos,
            yawDeg = newYaw,
            pitchDeg = newPitch,
            timestampMs = System.currentTimeMillis()
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                val rawYaw = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
                if (!hasInitialYaw) {
                    yawOffsetDeg = rawYaw
                    hasInitialYaw = true
                }
                val yaw = ((rawYaw - yawOffsetDeg) + 360f) % 360f
                val pitch = Math.toDegrees(orientationAngles[1].toDouble()).toFloat().coerceIn(-85f, 85f)
                val roll = Math.toDegrees(orientationAngles[2].toDouble()).toFloat().coerceIn(-85f, 85f)
                _pose.value = _pose.value.copy(
                    position = position,
                    yawDeg = yaw,
                    pitchDeg = pitch,
                    rollDeg = roll,
                    timestampMs = System.currentTimeMillis()
                )
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (lastAccelNs != 0L) {
                    val dt = ((event.timestamp - lastAccelNs) * 1e-9f).coerceIn(0f, 0.08f)
                    val ax = if (kotlin.math.abs(event.values[0]) > 0.15f) event.values[0] else 0f
                    val az = if (kotlin.math.abs(event.values[2]) > 0.15f) event.values[2] else 0f
                    // Damped dead-reckoning for small local translation steps
                    velocity = Vec3(
                        (velocity.x + ax * dt) * 0.88f,
                        0f,
                        (velocity.z + az * dt) * 0.88f
                    )
                    position = Vec3(
                        (position.x + velocity.x * dt).coerceIn(-6f, 6f),
                        position.y,
                        (position.z + velocity.z * dt).coerceIn(-6f, 6f)
                    )
                }
                lastAccelNs = event.timestamp
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
