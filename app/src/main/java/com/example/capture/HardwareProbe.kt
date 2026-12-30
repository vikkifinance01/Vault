package com.example.capture

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.example.data.model.HardwareCapabilities
import com.example.data.model.MicDeviceInfo

object HardwareProbe {

    fun probe(context: Context): HardwareCapabilities {
        val pm = context.packageManager
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        var hasRear = false
        var hasFront = false
        var supportsConcurrent = false

        if (cameraManager != null) {
            try {
                val facingById = mutableMapOf<String, Int>()
                for (id in cameraManager.cameraIdList) {
                    val facing = cameraManager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING) ?: continue
                    facingById[id] = facing
                    if (facing == CameraCharacteristics.LENS_FACING_BACK) hasRear = true
                    if (facing == CameraCharacteristics.LENS_FACING_FRONT) hasFront = true
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // Only report dual support when a single concurrent set includes BOTH rear and front lenses.
                    supportsConcurrent = cameraManager.concurrentCameraIds.any { idSet ->
                        val hasBackInSet = idSet.any { facingById[it] == CameraCharacteristics.LENS_FACING_BACK }
                        val hasFrontInSet = idSet.any { facingById[it] == CameraCharacteristics.LENS_FACING_FRONT }
                        hasBackInSet && hasFrontInSet
                    }
                } else {
                    supportsConcurrent = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_CONCURRENT)
                }
            } catch (_: Exception) {
                // Camera service unavailable in restricted/virtual environments.
            }
        }

        val micDevices = mutableListOf<MicDeviceInfo>()
        if (audioManager != null) {
            try {
                val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                inputs.forEachIndexed { idx, device ->
                    val typeLabel = audioDeviceTypeLabel(device.type)
                    val product = device.productName?.toString()?.takeIf { it.isNotBlank() }
                    val addressSuffix = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        device.address.isNotBlank() &&
                        device.address != "0"
                    ) {
                        " (${device.address})"
                    } else {
                        ""
                    }
                    val displayLabel = when {
                        product != null && !product.equals(Build.MODEL, ignoreCase = true) ->
                            "$typeLabel · $product"
                        else -> "$typeLabel #${idx + 1}$addressSuffix"
                    }
                    val isInternal = device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
                    micDevices.add(
                        MicDeviceInfo(
                            id = device.id,
                            label = displayLabel,
                            typeName = typeLabel,
                            isInternal = isInternal
                        )
                    )
                }
            } catch (_: Exception) {
                // Ignore AudioManager query failures cleanly.
            }
        }

        val hasMic = pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) || micDevices.isNotEmpty()
        val summary = buildString {
            when {
                supportsConcurrent && hasRear && hasFront -> append("Dual concurrent cameras ready")
                hasRear && hasFront -> append("Rear + front detected (sequential only)")
                hasRear -> append("Rear camera only")
                hasFront -> append("Front camera only")
                else -> append("No camera hardware detected")
            }
            append(" · ")
            if (micDevices.isNotEmpty()) {
                append("${micDevices.size} mic input${if (micDevices.size == 1) "" else "s"}")
            } else if (hasMic) {
                append("Default mic ready")
            } else {
                append("No mic detected")
            }
        }

        return HardwareCapabilities(
            hasRearCamera = hasRear,
            hasFrontCamera = hasFront,
            supportsConcurrentDualCamera = supportsConcurrent && hasRear && hasFront,
            hasMicrophone = hasMic,
            microphones = micDevices,
            summaryNote = summary
        )
    }

    fun findAudioDeviceById(context: Context, deviceId: Int): AudioDeviceInfo? {
        if (deviceId < 0) return null
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == deviceId }
        } catch (_: Exception) {
            null
        }
    }

    private fun audioDeviceTypeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Mic"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset Mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Mic"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Mic"
        AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony Input"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "LE Audio Mic"
        else -> "Audio Input"
    }
}
