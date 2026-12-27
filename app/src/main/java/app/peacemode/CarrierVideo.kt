package app.peacemode

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.telecom.Call
import android.telecom.Connection
import android.telecom.InCallService.VideoCall
import android.telecom.VideoProfile
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout

internal data class CarrierVideoState(
    val available: Boolean = false, val requesting: Boolean = false,
    val provider: VideoCall? = null, val state: Int = VideoProfile.STATE_AUDIO_ONLY
)

// Scoped to one existing Telecom call. Never originate a separate call or choose a SIM.
internal class CarrierVideo(private val call: Call, private val handler: Handler,
                            private val refresh: () -> Unit, private val notice: (String) -> Unit) {
    private var pending: VideoCall? = null
    private var consent = false
    private val timeout = Runnable { fail("Video upgrade timed out.") }
    private val callback = object : VideoCall.Callback() {
        override fun onSessionModifyResponseReceived(status: Int, requested: VideoProfile?, response: VideoProfile?) {
            if (pending == null) return
            if (status != Connection.VideoProvider.SESSION_MODIFY_REQUEST_SUCCESS ||
                response != null && !VideoProfile.isVideo(response.videoState)) {
                fail("Video upgrade not accepted.")
            }
        }
        override fun onSessionModifyRequestReceived(profile: VideoProfile?) = Unit
        override fun onCallSessionEvent(event: Int) = Unit
        override fun onPeerDimensionsChanged(width: Int, height: Int) = Unit
        override fun onVideoQualityChanged(quality: Int) = Unit
        override fun onCallDataUsageChanged(bytes: Long) = Unit
        override fun onCameraCapabilitiesChanged(capabilities: VideoProfile.CameraCapabilities?) = Unit
    }

    fun snapshot(active: Boolean, conference: Boolean): CarrierVideoState {
        val details = call.details
        val video = call.videoCall
        val supported = canUpgradeVideo(active,
            details.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL),
            details.can(Call.Details.CAPABILITY_SUPPORTS_VT_REMOTE_BIDIRECTIONAL),
            video != null, details.videoState == VideoProfile.STATE_AUDIO_ONLY, conference)
        return CarrierVideoState(supported && pending == null, pending != null,
            video?.takeIf { active && consent && VideoProfile.isVideo(details.videoState) }, details.videoState)
    }

    fun request(active: Boolean, conference: Boolean) {
        val video = call.videoCall
        if (video == null || !snapshot(active, conference).available) {
            notice("Carrier video isn’t available on this call.")
            return
        }
        pending = video
        consent = true
        val sent = platformOr("Video upgrade unavailable", false) {
            video.registerCallback(callback, handler)
            video.sendSessionModifyRequest(VideoProfile(VideoProfile.STATE_BIDIRECTIONAL))
            true
        }
        if (!sent) return fail("Couldn’t request carrier video.")
        handler.postDelayed(timeout, 30_000L)
        refresh()
    }

    fun changed() {
        if (VideoProfile.isVideo(call.details.videoState)) clearRequest()
        else if (pending == null) consent = false
    }

    private fun fail(reason: String) {
        if (pending == null) return
        consent = false
        clearRequest()
        notice(reason)
        refresh()
    }

    fun clearRequest() {
        handler.removeCallbacks(timeout)
        val video = pending ?: return
        pending = null
        platformOr("Video callback unavailable", Unit) { video.unregisterCallback(callback) }
    }
}

// Only attach media to a visible, negotiated session following an explicit upgrade.
internal class CallVideoPanel(ui: PeaceUi, state: CarrierVideoState) : FrameLayout(ui.activity) {
    private val video = requireNotNull(state.provider)
    init {
        setBackgroundColor(Color.BLACK)
        if (VideoProfile.isReceptionEnabled(state.state)) {
            addView(stream(false), LayoutParams(-1, -1))
        }
        if (VideoProfile.isTransmissionEnabled(state.state) && !VideoProfile.isPaused(state.state)) {
            addView(stream(true), LayoutParams(ui.dp(78), ui.dp(104), Gravity.END or Gravity.BOTTOM))
        }
    }

    private fun stream(local: Boolean) = SurfaceView(context).apply {
        if (local) setZOrderMediaOverlay(true)
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val attached = platformOr("Cannot show carrier video", false) {
                    if (local) {
                        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                            return@platformOr false
                        val cameras = context.getSystemService(CameraManager::class.java) ?: return@platformOr false
                        val id = cameras.cameraIdList.firstOrNull {
                            cameras.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                                CameraCharacteristics.LENS_FACING_FRONT
                        } ?: return@platformOr false
                        video.setCamera(id)
                        video.setPreviewSurface(holder.surface)
                        video.setDeviceOrientation((display?.rotation ?: Surface.ROTATION_0) * 90)
                    } else video.setDisplaySurface(holder.surface)
                    true
                }
                if (!attached) android.widget.Toast.makeText(context, "Video surface unavailable.",
                    android.widget.Toast.LENGTH_SHORT).show()
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (local) {
                    platformOr("Cannot stop video camera", Unit) { video.setCamera(null) }
                    platformOr("Cannot detach video preview", Unit) { video.setPreviewSurface(null) }
                } else platformOr("Cannot detach remote video", Unit) { video.setDisplaySurface(null) }
            }
        })
    }
}
