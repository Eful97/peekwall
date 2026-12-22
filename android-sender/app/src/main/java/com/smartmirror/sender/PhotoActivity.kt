package com.smartmirror.sender

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.smartmirror.sender.rtc.PhotoChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The chosen photos, full screen. The TV shows the one on this screen, from the original
 * file, and follows every swipe and zoom. Closing it takes the photo off the TV.
 */
class PhotoActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loader by lazy { PhotoLoader(contentResolver, scope) }
    private lateinit var photos: List<Uri>
    private lateinit var pager: ViewPager2
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private var ready = false
    private var lastShown = 0
    private val onStep = { by: Int -> pager.currentItem += by }

    /** Sharing again opens a newer viewer: this one must then leave the TV alone. */
    private val inCharge get() = SenderController.onPhotoStep === onStep

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        photos = IntentCompat.getParcelableArrayListExtra(intent, EXTRA_PHOTOS, Uri::class.java).orEmpty()
        if (photos.isEmpty()) return finish()
        buildUi()
        SenderController.onPhotoStep = onStep
        scope.launch { SenderController.state.collect(::render) }
    }

    override fun onDestroy() {
        scope.cancel()
        if (isFinishing && inCharge) {
            SenderController.onPhotoStep = null
            SenderController.hidePhoto()
        }
        super.onDestroy()
    }

    private fun render(state: SenderUiState) {
        // MainActivity, right behind, says why the session ended.
        if (state.phase == Phase.IDLE) return finish()
        statusView.text = when {
            state.phase == Phase.RECONNECTING -> getString(R.string.phase_reconnecting)
            else -> getString(R.string.photo_on, state.screenName ?: getString(R.string.screen_generic))
        }
        // Also after a reconnection: the TV starts again from nothing.
        val appeared = state.photosReady && !ready
        ready = state.photosReady
        if (appeared) send()
    }

    private fun send() {
        if (!ready || !inCharge) return
        val current = pager.currentItem
        // The direction of travel first.
        val ahead = if (current < lastShown) -1 else 1
        lastShown = current
        val upcoming = listOf(current, current + ahead, current - ahead).filter { it in photos.indices }
        SenderController.showPhotos(
            upcoming.map { photos[it] }.distinct().map { uri -> PhotoChannel.Photo(uri) { loader.jpeg(uri, it) } },
        )
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        pager = ViewPager2(this).apply {
            adapter = Pages()
            offscreenPageLimit = 1 // The next photo is decoded before it is asked for.
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    titleView.text = getString(R.string.photo_count, position + 1, photos.size)
                    send()
                    // Leaves the page behind at its full size.
                    adapter?.notifyItemRangeChanged(0, photos.size, RESET)
                }
            })
        }
        root.addView(pager, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        titleView = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
        }
        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.LTGRAY)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), 0, 0, 0)
            addView(titleView)
            addView(statusView)
        }
        val close = ImageButton(this).apply {
            setImageResource(R.drawable.ic_close)
            background = null
            contentDescription = getString(R.string.photo_close)
            setOnClickListener { finish() }
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            addView(close, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(texts)
        }
        ViewCompat.setOnApplyWindowInsetsListener(bar) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = safe.left, top = safe.top, right = safe.right)
            insets
        }
        root.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        setContentView(root)
    }

    private inner class Page(val image: ZoomPhotoView, val error: TextView, root: View) : RecyclerView.ViewHolder(root) {
        var loading: Job? = null
    }

    private inner class Pages : RecyclerView.Adapter<Page>() {
        override fun getItemCount() = photos.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Page {
            val image = ZoomPhotoView(parent.context)
            val error = TextView(parent.context).apply {
                setText(R.string.error_photo)
                textSize = 16f
                setTextColor(Color.LTGRAY)
                gravity = Gravity.CENTER
            }
            val root = FrameLayout(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(error, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            return Page(image, error, root).also { page ->
                image.onViewport = {
                    if (page.layoutPosition == pager.currentItem) SenderController.setPhotoViewport(it)
                }
            }
        }

        override fun onBindViewHolder(holder: Page, position: Int) {
            holder.loading?.cancel()
            holder.image.photo = null
            holder.image.contentDescription = getString(R.string.photo_count, position + 1, photos.size)
            holder.error.visibility = View.GONE
            holder.loading = scope.launch {
                holder.image.photo = loader.bitmap(photos[position])
                if (holder.image.photo == null) holder.error.visibility = View.VISIBLE
            }
        }

        override fun onBindViewHolder(holder: Page, position: Int, payloads: List<Any>) {
            if (RESET !in payloads) return onBindViewHolder(holder, position)
            if (position != pager.currentItem) holder.image.resetZoom()
        }

        override fun onViewRecycled(holder: Page) {
            holder.loading?.cancel()
            holder.image.photo = null
        }
    }

    companion object {
        private const val EXTRA_PHOTOS = "photos"
        private val RESET = Any()

        fun intent(context: Context, photos: List<Uri>): Intent =
            Intent(context, PhotoActivity::class.java).putParcelableArrayListExtra(EXTRA_PHOTOS, ArrayList(photos))
    }
}
