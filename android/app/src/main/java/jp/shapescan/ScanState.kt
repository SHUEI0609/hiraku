package jp.shapescan

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class Page { CAMERA, ANALYZING, SHOT, RESULT }

const val SLOTS = 12

/** [ScanState.viewSlot] for the photo taken after the analysis. */
const val SHOT = -1

/** The photo taken after the analysis, with the camera the Mac found for it. */
class Shot(val jpeg: ByteArray, val camera: CameraView, val score: Double)

/** Everything on screen: the orbit's photos, the Mac's answer and the shape being unfolded. */
class ScanState : ViewModel() {
    var page by mutableStateOf(Page.CAMERA)
    var host by mutableStateOf("")

    /** Photo and camera tilt (degrees below horizontal) per 30-degree slot around the object. */
    val photos = mutableStateListOf<ByteArray?>().apply { repeat(SLOTS) { add(null) } }
    val tilts = mutableStateListOf<Double?>().apply { repeat(SLOTS) { add(null) } }
    var startHeading: Double? = null
    val count get() = photos.count { it != null }

    var reconstruction by mutableStateOf<Reconstruction?>(null)
    var project by mutableStateOf<Project?>(null)
    var opening by mutableFloatStateOf(0f)

    var shot by mutableStateOf<Shot?>(null)
    var locating by mutableStateOf(false)

    /** Unfold on its own once the result shows (after the solid is set on a new photo). */
    var autoplay by mutableStateOf(false)

    /** Photo to draw on (slot, or [SHOT]), or null for the turnable 3D view. */
    var viewSlot by mutableStateOf<Int?>(null)
    var error by mutableStateOf<String?>(null)
    private var analysis: Job? = null

    fun take(slot: Int, jpeg: ByteArray, tilt: Double) {
        photos[slot] = jpeg
        tilts[slot] = tilt
    }

    fun send() {
        analysis?.cancel()
        error = null
        page = Page.ANALYZING
        analysis = viewModelScope.launch {
            try {
                val result = MacApi.reconstruct(host, photos.toList(), tilts.toList())
                reconstruction = result
                project = Project(result.shapes.getValue(result.kind), estimated = true)
                viewSlot = result.views.firstOrNull { it.used }?.slot
                shot = null
                opening = 0f
                // Next: a photo of the object to stand the solid on; a Mac without /api/v3/locate gives no scene.
                page = if (result.scene != null) Page.SHOT else Page.RESULT
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = describe(e)
            }
        }
    }

    /** A photo of the scanned object: the Mac finds its camera, then the solid stands on it and unfolds. */
    fun locate(jpeg: ByteArray, tilt: Double, heading: Double?) {
        val scene = reconstruction?.scene ?: return
        analysis?.cancel()
        error = null
        locating = true
        analysis = viewModelScope.launch {
            try {
                val found = MacApi.locate(host, scene, jpeg, tilt, heading)
                shot = Shot(jpeg, found.camera, found.score)
                viewSlot = SHOT
                opening = 0f
                autoplay = true
                page = Page.RESULT
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = describe(e)
            } finally {
                locating = false
            }
        }
    }

    /** Skip or leave the new photo: the result on the orbit's photos. */
    fun showResult() {
        analysis?.cancel()
        error = null
        page = Page.RESULT
    }

    /** Back to the camera, keeping the photos (to fill missing directions or retake some). */
    fun backToCamera() {
        analysis?.cancel()
        error = null
        page = Page.CAMERA
    }

    fun restart() {
        backToCamera()
        for (i in 0 until SLOTS) {
            photos[i] = null
            tilts[i] = null
        }
        startHeading = null
        reconstruction = null
        project = null
        shot = null
        opening = 0f
    }

    fun open(value: Project) {
        backToCamera()
        reconstruction = null
        shot = null
        viewSlot = null
        project = value
        opening = 0f
        page = Page.RESULT
    }

    fun correct(value: ShapeParameters) {
        project = Project(value, estimated = false)
        opening = 0f
    }
}
