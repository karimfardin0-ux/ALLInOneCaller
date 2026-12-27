package app.peacemode

import android.os.Build
import android.os.Handler
import android.os.OutcomeReceiver
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.util.Log

@Suppress("DEPRECATION")
internal class TelecomAudio(
    private val service: PeaceInCallService,
    private val handler: Handler,
    private val changed: () -> Unit,
    private val feedback: (String) -> Unit
) {
    private data class LegacyRoute(val mask: Int, val name: String)
    private data class Route(val output: CallOutput, val legacy: Int?, val endpoint: CallEndpoint? = null)

    private var legacyAudio: CallAudioState? = null
    private var muteState: Boolean? = null
    private var endpoints: List<CallEndpoint> = emptyList()
    private var currentEndpoint: CallEndpoint? = null
    private var previousPrivate: String? = null
    private var muteCheck: Runnable? = null
    private var outputCheck: Runnable? = null
    private var outputRequest = 0

    fun onLegacyState(state: CallAudioState) {
        legacyAudio = state
        muteState = state.isMuted
        changed()
    }

    fun onMuteChanged(muted: Boolean) {
        muteState = muted
        changed()
    }

    fun onEndpointChanged(endpoint: CallEndpoint) {
        currentEndpoint = endpoint
        changed()
    }

    fun onEndpointsChanged(available: List<CallEndpoint>) {
        endpoints = available
        changed()
    }

    fun snapshot(): CallAudio {
        val legacy = readLegacy()
        val routes = routes(legacy)
        val current = currentEndpoint ?: if (Build.VERSION.SDK_INT >= 34 && endpoints.isNotEmpty()) {
            platformOr("Cannot read the selected Telecom endpoint", null) { service.currentCallEndpoint }
        } else null
        val currentId = current?.identifier?.toString()
        val selected = routes.firstOrNull { it.output.id == currentId } ?: routes
            .filter { it.legacy != null && it.legacy == legacy?.route }.singleOrNull()
        if (selected != null && !selected.output.speaker) previousPrivate = selected.output.id
        return CallAudio(muteState ?: legacy?.isMuted ?: false,
            routes.map { it.output }, selected?.output?.id, previousPrivate)
    }

    fun mute(muted: Boolean) {
        service.setMuted(muted)
        muteCheck?.let(handler::removeCallbacks)
        val check = Runnable {
            muteCheck = null
            if (service.hasConnectedCall() && snapshot().muted != muted) {
                feedback("Android hasn’t confirmed the microphone change.")
            }
            changed()
        }
        muteCheck = check
        handler.postDelayed(check, 1_800L)
    }

    fun select(id: String) {
        val routes = routes(readLegacy())
        val route = routes.firstOrNull { it.output.id == id } ?: run {
            feedback("This audio output is no longer available.")
            changed()
            return
        }
        if (Build.VERSION.SDK_INT >= 34 && route.endpoint != null) {
            val request = ++outputRequest
            service.requestCallEndpointChange(route.endpoint, service.mainExecutor,
                object : OutcomeReceiver<Void, CallEndpointException> {
                    override fun onResult(result: Void?) {
                        if (request == outputRequest) checkOutput(route)
                    }

                    override fun onError(error: CallEndpointException) {
                        if (request != outputRequest || !service.hasConnectedCall()) return
                        Log.w(PeacePlatform.TAG, "Telecom endpoint request failed", error)
                        val mask = route.legacy
                        val supported = readLegacy()?.supportedRouteMask ?: 0
                        if (mask != null && supported and mask != 0 && routes.count { it.legacy == mask } == 1) {
                            val routed = platformOr("Cannot use the Telecom route fallback", false) {
                                service.setAudioRoute(mask)
                                true
                            }
                            if (routed) {
                                checkOutput(route)
                                return
                            }
                        }
                        feedback("Android couldn’t switch to this audio output.")
                        changed()
                    }
                })
        } else {
            outputRequest++
            service.setAudioRoute(requireNotNull(route.legacy))
            checkOutput(route)
        }
    }

    private fun checkOutput(route: Route) {
        outputCheck?.let(handler::removeCallbacks)
        val check = Runnable {
            outputCheck = null
            if (service.hasConnectedCall() && snapshot().selected != route.output.id) {
                feedback("Android hasn’t confirmed the audio switch.")
            }
            changed()
        }
        outputCheck = check
        handler.postDelayed(check, 1_800L)
    }

    private fun readLegacy(): CallAudioState? =
        platformOr("Cannot read Telecom audio status", null) { service.callAudioState } ?: legacyAudio

    private fun routes(legacy: CallAudioState?): List<Route> {
        if (Build.VERSION.SDK_INT >= 34 && endpoints.isNotEmpty()) {
            return endpoints.map { endpoint ->
                val fallback = when (endpoint.endpointType) {
                    CallEndpoint.TYPE_EARPIECE -> CallAudioState.ROUTE_EARPIECE
                    CallEndpoint.TYPE_WIRED_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
                    CallEndpoint.TYPE_SPEAKER -> CallAudioState.ROUTE_SPEAKER
                    CallEndpoint.TYPE_BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
                    else -> null
                }
                Route(CallOutput(endpoint.identifier.toString(), endpoint.endpointName.toString(),
                    endpoint.endpointType == CallEndpoint.TYPE_SPEAKER), fallback, endpoint)
            }
        }
        val supported = legacy?.supportedRouteMask ?: 0
        return listOf(
            LegacyRoute(CallAudioState.ROUTE_EARPIECE, "Phone earpiece"),
            LegacyRoute(CallAudioState.ROUTE_WIRED_HEADSET, "Wired headset"),
            LegacyRoute(CallAudioState.ROUTE_BLUETOOTH, "Bluetooth"),
            LegacyRoute(CallAudioState.ROUTE_SPEAKER, "Speaker")
        ).filter { supported and it.mask != 0 }.map {
            Route(CallOutput("route:${it.mask}", it.name, it.mask == CallAudioState.ROUTE_SPEAKER), it.mask)
        }
    }
}
