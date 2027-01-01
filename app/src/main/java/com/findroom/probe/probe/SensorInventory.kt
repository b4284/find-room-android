package com.findroom.probe.probe

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MicrophoneInfo
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Collects a complete hardware & OS capability inventory for the test device. */
object SensorInventory {
    data class Report(val summaryText: String, val json: JSONObject)

    fun collect(context: Context): Report {
        val pm = context.packageManager
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val json = JSONObject()
        val sb = StringBuilder()

        // Device & OS
        val deviceObj = JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("device", Build.DEVICE)
            put("androidRelease", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("buildDisplay", Build.DISPLAY)
            put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        }
        json.put("device", deviceObj)
        sb.appendLine("=== 裝置資訊 ===")
        sb.appendLine("${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")

        // Radio & AR features
        val hasUwb = Build.VERSION.SDK_INT >= 31 && pm.hasSystemFeature("android.hardware.uwb")
        val hasWifiRtt = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)
        val hasWifiAware = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
        val hasBle = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

        val featuresObj = JSONObject().apply {
            put("uwb", hasUwb)
            put("wifiRtt", hasWifiRtt)
            put("wifiAware", hasWifiAware)
            put("ble", hasBle)
        }
        json.put("features", featuresObj)
        sb.appendLine("\n=== 無線電能力 ===")
        sb.appendLine("UWB: $hasUwb | Wi-Fi RTT: $hasWifiRtt | Wi-Fi Aware: $hasWifiAware | BLE: $hasBle")

        // Motion & environment sensors
        val sensorSpecs = listOf(
            "barometer" to Sensor.TYPE_PRESSURE,
            "gameRotationVector" to Sensor.TYPE_GAME_ROTATION_VECTOR,
            "rotationVector" to Sensor.TYPE_ROTATION_VECTOR,
            "gyroUncalibrated" to Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
            "linearAcceleration" to Sensor.TYPE_LINEAR_ACCELERATION,
            "magneticField" to Sensor.TYPE_MAGNETIC_FIELD,
        )
        val sensorsJson = JSONObject()
        sb.appendLine("\n=== 慣性與環境感測器 ===")
        for ((key, type) in sensorSpecs) {
            val s = sm.getDefaultSensor(type)
            if (s == null) {
                sensorsJson.put(key, JSONObject.NULL)
                sb.appendLine("- $key: 無")
            } else {
                val maxHz = if (s.minDelay > 0) 1_000_000.0 / s.minDelay else 0.0
                sensorsJson.put(
                    key,
                    JSONObject().apply {
                        put("name", s.name)
                        put("vendor", s.vendor)
                        put("maxHz", maxHz.toInt())
                    },
                )
                sb.appendLine("- $key: ${s.name} (最高 ~${maxHz.toInt()} Hz)")
            }
        }
        json.put("sensors", sensorsJson)

        // Audio HAL capabilities & built-in microphones
        val supportUnprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
        val nativeRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        val framesPerBuf = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
        val audioJson = JSONObject().apply {
            put("supportUnprocessed", supportUnprocessed)
            put("nativeOutputRate", nativeRate)
            put("outputFramesPerBuffer", framesPerBuf)
        }
        sb.appendLine("\n=== 音訊 HAL 與麥克風陣列 ===")
        sb.appendLine("UNPROCESSED 支援: $supportUnprocessed | 原生取樣率: $nativeRate Hz | buffer: $framesPerBuf frames")

        val micsArray = JSONArray()
        val mics = runCatching { am.microphones }.getOrDefault(emptyList())
        if (mics.isEmpty()) {
            sb.appendLine("AudioManager.getMicrophones(): 無回報（部分機型需錄音中呼叫 getActiveMicrophones）")
        } else {
            for (m in mics) {
                val loc = locationName(m.location)
                val dir = directionalityName(m.directionality)
                val pos = m.position
                val posStr = if (pos != MicrophoneInfo.POSITION_UNKNOWN) {
                    String.format(Locale.US, "(%.3f, %.3f, %.3f)m", pos.x, pos.y, pos.z)
                } else {
                    "unknown"
                }
                micsArray.put(
                    JSONObject().apply {
                        put("id", m.id)
                        put("description", m.description)
                        put("location", loc)
                        put("directionality", dir)
                        put("address", m.address)
                        put("position", posStr)
                    },
                )
                sb.appendLine("- Mic#${m.id} [$loc/$dir] addr='${m.address}' pos=$posStr (${m.description})")
            }
        }
        audioJson.put("microphones", micsArray)

        val inputsArray = JSONArray()
        for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (d.type != AudioDeviceInfo.TYPE_BUILTIN_MIC) continue
            val rates = d.sampleRates.joinToString(",")
            val chCounts = d.channelCounts.joinToString(",")
            inputsArray.put(
                JSONObject().apply {
                    put("id", d.id)
                    put("address", d.address)
                    put("sampleRates", rates)
                    put("channelCounts", chCounts)
                },
            )
            sb.appendLine("- InputDevice#${d.id} BUILTIN_MIC addr='${d.address}' ch=[$chCounts] rates=[$rates]")
        }
        audioJson.put("builtinMicDevices", inputsArray)
        json.put("audio", audioJson)

        return Report(sb.toString().trimEnd(), json)
    }

    private fun locationName(loc: Int): String = when (loc) {
        MicrophoneInfo.LOCATION_MAINBODY -> "MAINBODY"
        MicrophoneInfo.LOCATION_MAINBODY_MOVABLE -> "MOVABLE"
        MicrophoneInfo.LOCATION_PERIPHERAL -> "PERIPHERAL"
        else -> "UNKNOWN($loc)"
    }

    private fun directionalityName(dir: Int): String = when (dir) {
        MicrophoneInfo.DIRECTIONALITY_OMNI -> "OMNI"
        MicrophoneInfo.DIRECTIONALITY_BI_DIRECTIONAL -> "BI"
        MicrophoneInfo.DIRECTIONALITY_CARDIOID -> "CARDIOID"
        MicrophoneInfo.DIRECTIONALITY_HYPER_CARDIOID -> "HYPER"
        MicrophoneInfo.DIRECTIONALITY_SUPER_CARDIOID -> "SUPER"
        else -> "UNKNOWN($dir)"
    }
}
