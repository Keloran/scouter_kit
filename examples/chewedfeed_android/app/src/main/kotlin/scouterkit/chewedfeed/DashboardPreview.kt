package scouterkit.chewedfeed

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import scouterkit.chewedfeed.api.ApiConfig
import scouterkit.chewedfeed.api.ApiRepository
import scouterkit.chewedfeed.api.ApiSnapshot
import scouterkit.chewedfeed.api.SitesCache
import scouterkit.chewedfeed.api.androidSessionCredentials
import scouterkit.chewedfeed.bluetooth.Cancellable
import scouterkit.chewedfeed.bluetooth.Scheduler
import scouterkit.chewedfeed.dashboard.Screen
import scouterkit.chewedfeed.providers.PhoneBattery
import scouterkit.chewedfeed.render.DisplayImage
import scouterkit.chewedfeed.render.FontScale
import scouterkit.chewedfeed.render.Layout
import scouterkit.chewedfeed.render.PixelSurface
import scouterkit.chewedfeed.render.Renderer
import scouterkit.chewedfeed.runtime.DashboardRuntime
import scouterkit.chewedfeed.runtime.SitesSource
import scouterkit.chewedfeed.runtime.TextArea
import scouterkit.chewedfeed.settings.AppSettings
import scouterkit.chewedfeed.settings.Prefs
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

// Foreground only: uses the normal dashboard and API, without Bluetooth, a service, or glasses ownership.
class DashboardPreview(context: Context, private val show: (DisplayImage) -> Unit) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val api = ApiRepository(androidSessionCredentials(context), cache = SitesCache.forApp(context))
    private val waiter = Executors.newSingleThreadExecutor()
    private val phone = PhoneBattery(context, main)
    private val display = DisplaySettings.load(context)
    private val surface = PixelSurface(FontScale.scale(Native.departureMono(), display.scale))
    private val layout = Layout(640 + abs(display.dx), 480 - abs(display.dy), display.dx, display.scale,
        surface.metrics, surface::measure)
    private val renderer = Renderer(surface, layout)
    private val scheduler = object : Scheduler {
        override fun post(task: () -> Unit) { main.post(task) }
        override fun postDelayed(ms: Long, task: () -> Unit): Cancellable {
            val r = Runnable(task)
            main.postDelayed(r, ms)
            return object : Cancellable { override fun cancel() = main.removeCallbacks(r) }
        }
    }
    private val sites = object : SitesSource {
        override fun cached(config: ApiConfig) = api.cached(config)
        override fun refresh(config: ApiConfig, done: (ApiSnapshot?) -> Unit): Cancellable {
            val request = api.refresh(config)
            val waiting = waiter.submit {
                val snapshot = runCatching { request.await(config.refreshTimeoutMs + 5_000L, TimeUnit.MILLISECONDS) }.getOrNull()
                main.post { done(snapshot) }
            }
            return object : Cancellable {
                override fun cancel() { request.cancel(); waiting.cancel(true) }
            }
        }
    }
    private val runtime = DashboardRuntime(display, AppSettings.load(Prefs(context, "app")),
        TextArea(layout.textW, layout.rows, renderer.footerWidth(), surface::measure), scheduler,
        SystemClock::elapsedRealtime, System::currentTimeMillis, sites, ::draw)
    private val tick = object : Runnable {
        override fun run() {
            // Unknown pitch keeps the preview visible. Unknown arms stay unknown in its battery panel.
            runtime.sampled(GlassesStatus(640 + abs(display.dx), 480 - abs(display.dy), null, null, null,
                ArmStatus(false, false, null, null), ArmStatus(false, false, null, null)), phone.percent, phone.charging)
            main.postDelayed(this, 500)
        }
    }

    init {
        surface.canvas(layout.w, layout.h)
        phone.start()
        runtime.start(1)
        main.post(tick)
    }

    private fun draw(screen: Screen) {
        if (screen !is Screen.Shown) return
        renderer.render(screen.page, screen.index, screen.total, screen.paused, screen.popup, runtime.batteries, runtime::footer)
        show(surface.image())
    }

    fun touch(arm: Int, taps: Int) = runtime.touch(arm, taps)

    override fun close() {
        main.removeCallbacks(tick)
        runtime.stop()
        phone.stop()
        api.close()
        waiter.shutdownNow()
    }
}
