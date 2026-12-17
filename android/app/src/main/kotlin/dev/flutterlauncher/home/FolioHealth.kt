package dev.flutterlauncher.home

import android.app.Activity
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.health.connect.AggregateRecordsRequest
import android.health.connect.AggregateRecordsResponse
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.TimeInstantRangeFilter
import android.health.connect.datatypes.DistanceRecord
import android.health.connect.datatypes.StepsRecord
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.OutcomeReceiver
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.time.ZonedDateTime

/** Foreground-only snapshots for the built-in Today card. */
internal class FolioHealth(private val activity: Activity, messenger: BinaryMessenger) : SensorEventListener {
    private val channel = MethodChannel(messenger, "dev.flutterlauncher/folio-health")
    private val sensors = requireNotNull(activity.getSystemService(SensorManager::class.java))
    private val handler = Handler(Looper.getMainLooper())
    private var pending: MethodChannel.Result? = null
    private var permission: MethodChannel.Result? = null
    private var sensorActive = false
    private val timeout = Runnable { stop() }
    private val steps = "android.permission.health.READ_STEPS"
    private val distance = "android.permission.health.READ_DISTANCE"
    private val movement = "android.permission.ACTIVITY_RECOGNITION"
    private fun granted(name: String) = activity.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    private fun connected() = Build.VERSION.SDK_INT >= 34 && activity.getSystemService(HealthConnectManager::class.java) != null

    init {
        channel.setMethodCallHandler { call, result ->
            val hardware = call.arguments == true || !connected()
            when (call.method) {
                "request" -> {
                    if (permission != null || !activity.hasWindowFocus()) {
                        result.success(false)
                    } else {
                        permission = result
                        try {
                            activity.requestPermissions(if (hardware) arrayOf(movement) else arrayOf(steps, distance), 4812)
                        } catch (_: RuntimeException) {
                            permission = null
                            result.success(false)
                        }
                    }
                }
                "stop" -> { stop(); result.success(null) }
                "read" -> {
                    stop()
                    if (hardware && sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) == null) {
                        result.success(mapOf("state" to "unsupported"))
                    } else if (hardware && Build.VERSION.SDK_INT >= 29 && !granted(movement)) {
                        result.success(mapOf("state" to "motion"))
                    } else if (!hardware && !granted(steps) && !granted(distance)) {
                        result.success(mapOf("state" to "health"))
                    } else {
                        pending = result
                        handler.postDelayed(timeout, 6000)
                        try {
                            if (Build.VERSION.SDK_INT >= 34 && !hardware) {
                                daily(result)
                            } else {
                                sensorActive = sensors.registerListener(this, sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER), SensorManager.SENSOR_DELAY_NORMAL)
                                if (!sensorActive) stop()
                            }
                        } catch (_: RuntimeException) { stop() }
                    }
                }
                else -> result.notImplemented()
            }
        }
    }

    @androidx.annotation.RequiresApi(34)
    private fun daily(reply: MethodChannel.Result) {
        val now = ZonedDateTime.now()
        val range = TimeInstantRangeFilter.Builder()
            .setStartTime(now.toLocalDate().atStartOfDay(now.zone).toInstant())
            .setEndTime(now.toInstant()).build()
        val manager = requireNotNull(activity.getSystemService(HealthConnectManager::class.java))
        val data = mutableMapOf<String, Any>("state" to "day")
        var remaining = listOf(steps, distance).count { granted(it) }
        var failed = false
        fun complete() {
            if (--remaining == 0 && pending === reply) {
                if (failed && data.size == 1) stop() else finish(data)
            }
        }
        fun <T : Any> read(type: android.health.connect.datatypes.AggregationType<T>, put: (T) -> Unit) {
            val request = AggregateRecordsRequest.Builder<T>(range).addAggregationType(type).build()
            manager.aggregate(request, activity.mainExecutor,
                object : OutcomeReceiver<AggregateRecordsResponse<T>, HealthConnectException> {
                    override fun onResult(result: AggregateRecordsResponse<T>) {
                        if (pending !== reply) return
                        result.get(type)?.let(put)
                        complete()
                    }
                    override fun onError(error: HealthConnectException) {
                        failed = true
                        complete()
                    }
                })
        }
        if (granted(steps)) read(StepsRecord.STEPS_COUNT_TOTAL) { data["steps"] = it }
        if (granted(distance)) read(DistanceRecord.DISTANCE_TOTAL) { data["meters"] = it.inMeters }
    }

    fun permissionResult(request: Int) {
        if (request != 4812) return
        permission?.success(true)
        permission = null
    }
    override fun onSensorChanged(event: SensorEvent) {
        if (sensorActive && event.sensor.type == Sensor.TYPE_STEP_COUNTER && event.values.isNotEmpty()) {
            finish(mapOf("state" to "boot", "steps" to event.values[0].toLong()))
        }
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    private fun finish(data: Map<String, Any>) {
        handler.removeCallbacks(timeout)
        if (sensorActive) sensors.unregisterListener(this)
        sensorActive = false
        pending?.success(data)
        pending = null
    }
    fun stop() = finish(mapOf("state" to "unavailable"))
    fun close() {
        stop()
        permission?.success(false)
        permission = null
        channel.setMethodCallHandler(null)
    }
}


class HealthUsageActivity : Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        title = "健康数据使用说明"
        val pad = (24 * resources.displayMetrics.density).toInt()
        val body = android.widget.TextView(this).apply {
            setPadding(pad, pad * 3, pad, pad)
            textSize = 18f
            text = "Today · 运动健康\n\n健康小组件在前台读取 Health Connect 的今日步数和距离，仅用于在手机上展示。可选的系统计步器读取开机后的累计步数。\n\n小组件不会保存、上传或分享运动数据。可在系统设置的健康数据共享和应用权限中撤回授权。"
        }
        setContentView(android.widget.ScrollView(this).apply { addView(body) })
    }
}
