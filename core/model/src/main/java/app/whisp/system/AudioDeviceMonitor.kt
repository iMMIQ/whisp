// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioOutputKind(internal val priority: Int, internal val defaultLabel: String) {
    SPEAKER(0, "手机扬声器"),
    WIRED_HEADSET(2, "有线耳机"),
    BLUETOOTH(4, "蓝牙音频设备"),
    USB_AUDIO(3, "USB 耳机"),
    OTHER_EXTERNAL(1, "外部音频设备"),
}

data class AudioOutputSnapshot(
    val kind: AudioOutputKind = AudioOutputKind.SPEAKER,
    val label: String = "手机扬声器",
    val deviceKey: String = "speaker",
    val hasExternalOutput: Boolean = false,
) {
    val isBuiltInSpeakerOnly: Boolean
        get() = !hasExternalOutput
}

data class AudioDeviceDescriptor(val type: Int, val productName: String)

/** Read-only audio output route port for production monitoring and deterministic test fakes. */
interface AudioOutputPort {
    val output: StateFlow<AudioOutputSnapshot>

    fun refresh(): AudioOutputSnapshot
}

/**
 * Observes Android audio output routes via [AudioManager.registerAudioDeviceCallback] without
 * requiring Bluetooth runtime permissions, powering Speaker Guard and per-headphone DSP profiles.
 */
class AudioDeviceMonitor(context: Context) : AudioOutputPort {
    private val appContext = context.applicationContext ?: context
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val _output = MutableStateFlow(readCurrentSnapshot())
    override val output: StateFlow<AudioOutputSnapshot> = _output.asStateFlow()
    @Suppress("unused") private var routerCallbacks: Any? = null

    private val callback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                refresh()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                refresh()
            }
        }

    init {
        val mainHandler = Handler(Looper.getMainLooper())
        try {
            audioManager?.registerAudioDeviceCallback(callback, mainHandler)
        } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= 30) {
            routerCallbacks =
                runCatching {
                    Api30MediaRouterBridge.register(
                        context = appContext,
                        executor = Executor { mainHandler.post(it) },
                        onRouteChanged = ::refresh,
                    )
                }
                    .getOrNull()
        }
    }

    override fun refresh(): AudioOutputSnapshot {
        val next = readCurrentSnapshot()
        if (_output.value != next) _output.value = next
        return next
    }

    private fun readCurrentSnapshot(): AudioOutputSnapshot {
        val devices = runCatching {
            val routed =
                if (Build.VERSION.SDK_INT >= 33) {
                    audioManager
                        ?.getAudioDevicesForAttributes(MEDIA_ATTRIBUTES)
                        ?.takeIf { it.isNotEmpty() }
                        ?.map {
                            AudioDeviceDescriptor(it.type, it.productName?.toString().orEmpty())
                        }
                } else if (Build.VERSION.SDK_INT >= 30) {
                    val allOutputs =
                        audioManager
                            ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                            ?.toList()
                            .orEmpty()
                    Api30MediaRouterBridge.selectedDescriptors(
                            appContext,
                            audioManager,
                            allOutputs,
                        )
                        .takeIf { it.isNotEmpty() }
                } else null
            routed
                ?: audioManager
                    ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    ?.map { AudioDeviceDescriptor(it.type, it.productName?.toString().orEmpty()) }
                    .orEmpty()
        }
            .getOrDefault(emptyList())
        return resolveSnapshot(devices)
    }

    private object Api30MediaRouterBridge {
        private class Registration(
            @Suppress("unused") val routeCallback: Any,
            @Suppress("unused") val controllerCallback: Any,
            @Suppress("unused") val transferCallback: Any,
        )

        fun register(
            context: Context,
            executor: Executor,
            onRouteChanged: () -> Unit,
        ): Any? {
            if (Build.VERSION.SDK_INT < 30) return null
            val router = MediaRouter2.getInstance(context)
            val preference =
                RouteDiscoveryPreference.Builder(
                        listOf(MediaRoute2Info.FEATURE_LIVE_AUDIO),
                        false,
                    )
                    .build()
            val routeCallback =
                if (Build.VERSION.SDK_INT >= 34) {
                    object : MediaRouter2.RouteCallback() {
                        override fun onRoutesUpdated(routes: MutableList<MediaRoute2Info>) {
                            onRouteChanged()
                        }
                    }
                } else {
                    object : MediaRouter2.RouteCallback() {
                        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                        override fun onRoutesAdded(routes: MutableList<MediaRoute2Info>) {
                            onRouteChanged()
                        }

                        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                        override fun onRoutesRemoved(routes: MutableList<MediaRoute2Info>) {
                            onRouteChanged()
                        }

                        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                        override fun onRoutesChanged(routes: MutableList<MediaRoute2Info>) {
                            onRouteChanged()
                        }
                    }
                }
            val controllerCallback =
                object : MediaRouter2.ControllerCallback() {
                    override fun onControllerUpdated(controller: MediaRouter2.RoutingController) {
                        onRouteChanged()
                    }
                }
            val transferCallback =
                object : MediaRouter2.TransferCallback() {
                    override fun onTransfer(
                        oldController: MediaRouter2.RoutingController,
                        newController: MediaRouter2.RoutingController,
                    ) {
                        onRouteChanged()
                    }

                    override fun onStop(controller: MediaRouter2.RoutingController) {
                        onRouteChanged()
                    }
                }
            router.registerRouteCallback(executor, routeCallback, preference)
            router.registerControllerCallback(executor, controllerCallback)
            router.registerTransferCallback(executor, transferCallback)
            return Registration(routeCallback, controllerCallback, transferCallback)
        }

        fun selectedDescriptors(
            context: Context,
            audioManager: AudioManager?,
            allOutputs: List<AudioDeviceInfo>,
        ): List<AudioDeviceDescriptor> {
            if (Build.VERSION.SDK_INT < 30 || allOutputs.isEmpty()) return emptyList()
            val selected = runCatching {
                MediaRouter2.getInstance(context).systemController.selectedRoutes
            }
                .getOrNull()
                .orEmpty()
            if (selected.isEmpty()) return emptyList()
            val matched = mutableListOf<AudioDeviceDescriptor>()
            for (route in selected) {
                val routeId = route.id
                val routeName = route.name.toString().trim()
                val byAddress =
                    allOutputs
                        .filter { device ->
                            classifyExternalKind(device.type) != null &&
                                device.address.trim().let { addr ->
                                    addr.isNotEmpty() &&
                                        (routeId.equals(addr, ignoreCase = true) ||
                                            routeId.endsWith(":$addr", ignoreCase = true))
                                }
                        }
                        .maxByOrNull { classifyExternalKind(it.type)!!.priority }
                if (byAddress != null) {
                    matched +=
                        AudioDeviceDescriptor(
                            byAddress.type,
                            byAddress.productName?.toString().orEmpty(),
                        )
                    continue
                }
                val byName =
                    if (routeName.isNotEmpty()) {
                        allOutputs.firstOrNull { device ->
                            classifyExternalKind(device.type) != null &&
                                device.productName
                                    ?.toString()
                                    ?.trim()
                                    ?.equals(
                                        routeName,
                                        ignoreCase = true,
                                    ) == true
                        }
                    } else null
                if (byName != null) {
                    matched +=
                        AudioDeviceDescriptor(
                            byName.type,
                            byName.productName?.toString().orEmpty(),
                        )
                    continue
                }
                if (routeId == "DEFAULT_ROUTE" || routeId.endsWith(":DEFAULT_ROUTE")) {
                    // On API 30-32 without MODIFY_AUDIO_ROUTING, SystemMediaRoute2Provider folds
                    // Bluetooth routes into DEFAULT_ROUTE. When route.name differs from
                    // AudioDeviceInfo.productName (e.g. "<unknown>" vs Build.MODEL), only filter
                    // out Bluetooth A2DP if AudioManager confirms A2DP routing is actually
                    // inactive.
                    @Suppress("DEPRECATION")
                    val a2dpActive = audioManager?.isBluetoothA2dpOn == true
                    val hasNonA2dpBluetooth = allOutputs.any {
                        classifyExternalKind(it.type) == AudioOutputKind.BLUETOOTH &&
                            it.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    }
                    if (a2dpActive || hasNonA2dpBluetooth || audioManager == null) {
                        return emptyList()
                    }
                    allOutputs
                        .filter { classifyExternalKind(it.type) != AudioOutputKind.BLUETOOTH }
                        .forEach { device ->
                            matched +=
                                AudioDeviceDescriptor(
                                    device.type,
                                    device.productName?.toString().orEmpty(),
                                )
                        }
                }
            }
            return matched
        }
    }

    companion object {
        private val MEDIA_ATTRIBUTES: AudioAttributes by lazy {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }

        fun classifyExternalKind(type: Int): AudioOutputKind? =
            when (type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> AudioOutputKind.WIRED_HEADSET
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_HEARING_AID -> AudioOutputKind.BLUETOOTH
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY -> AudioOutputKind.USB_AUDIO
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_LINE_DIGITAL,
                AudioDeviceInfo.TYPE_AUX_LINE,
                AudioDeviceInfo.TYPE_HDMI,
                AudioDeviceInfo.TYPE_HDMI_ARC -> AudioOutputKind.OTHER_EXTERNAL
                else ->
                    if (
                        (Build.VERSION.SDK_INT >= 31 &&
                            (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) ||
                            (Build.VERSION.SDK_INT >= 33 &&
                                type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
                    ) {
                        AudioOutputKind.BLUETOOTH
                    } else null
            }

        fun resolveSnapshot(devices: List<AudioDeviceDescriptor>): AudioOutputSnapshot {
            val external =
                devices
                    .mapNotNull { d -> classifyExternalKind(d.type)?.let { d to it } }
                    .maxByOrNull { it.second.priority } ?: return AudioOutputSnapshot()
            val (descriptor, kind) = external
            val cleanedName = descriptor.productName.trim()
            val keyName = cleanedName.lowercase().ifEmpty { kind.name.lowercase() }
            return AudioOutputSnapshot(
                kind = kind,
                label = cleanedName.ifEmpty { kind.defaultLabel },
                deviceKey = "${kind.name.lowercase()}|$keyName",
                hasExternalOutput = true,
            )
        }
    }
}
