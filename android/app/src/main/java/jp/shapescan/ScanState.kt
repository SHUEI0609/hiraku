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

enum class Page { CAMERA, ANALYZING, RESULT }

const val SLOTS = 12

/** Everything on screen: the orbit's photos, the Mac's answer and the shape being unfolded. */
class ScanState : ViewModel() {
    var page by mutableStateOf(Page.CAMERA)
    var host by mutableStateOf("")

    /** Photo and camera tilt (degrees below horizontal) per 30-degree slot around the object. */
    val photos = mutableStateListOf<ByteArray?>().apply { repeat(SLOTS) { add(null) } }
    val tilts = mutableStateListOf<Double?>().apply { repeat(SLOTS) { add(null) } }

    /** The phone stays put and the object is turned by hand, 30 degrees a photo, instead of walking round it. */
    var turntable by mutableStateOf(false)
    var startHeading: Double? = null
    val count get() = photos.count { it != null }

    var reconstruction by mutableStateOf<Reconstruction?>(null)
    var project by mutableStateOf<Project?>(null)
    var opening by mutableFloatStateOf(0f)

    /** Open by itself once the result shows (straight after the quiz). */
    var autoplay by mutableStateOf(false)

    /** 「この りったいの なまえは？」 is asked before the result opens (straight after an analysis). */
    var quizzing by mutableStateOf(false)

    /** Photo to draw on (slot), or null for the turnable 3D view. */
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
                // The front: the first photo, where the orbit began, if the Mac could use it.
                viewSlot = result.views.firstOrNull { it.used && it.slot == 0 }?.slot ?: result.views.firstOrNull { it.used }?.slot
                opening = 0f
                quizzing = true
                page = Page.RESULT
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = describe(e)
            }
        }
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
        opening = 0f
    }

    fun open(value: Project) {
        backToCamera()
        quizzing = false
        reconstruction = null
        viewSlot = null
        project = value
        opening = 0f
        page = Page.RESULT
    }

    fun correct(value: ShapeParameters) {
        quizzing = false
        project = Project(value, estimated = false)
        opening = 0f
    }
}
