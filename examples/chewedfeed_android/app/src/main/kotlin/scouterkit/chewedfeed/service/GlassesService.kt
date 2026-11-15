package scouterkit.chewedfeed.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import scouterkit.chewedfeed.settings.OwnerMode
import scouterkit.chewedfeed.handover.SnapshotBridge
import scouterkit.chewedfeed.handover.RemoteTelemetry
import scouterkit.chewedfeed.handover.PeerConn
import scouterkit.chewedfeed.handover.OwnershipNative
import scouterkit.chewedfeed.handover.Message
import scouterkit.chewedfeed.handover.Coordinator
import scouterkit.chewedfeed.handover.ConnLink
import scouterkit.chewedfeed.handover.AndroidPeers
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import scouterkit.chewedfeed.settings.Prefs
import scouterkit.chewedfeed.settings.AppSettings
import scouterkit.chewedfeed.runtime.TextArea
import scouterkit.chewedfeed.runtime.SitesSource
import scouterkit.chewedfeed.runtime.DashboardRuntime
import scouterkit.chewedfeed.bluetooth.Scheduler
import scouterkit.chewedfeed.bluetooth.Cancellable
import scouterkit.chewedfeed.api.androidSessionCredentials
import scouterkit.chewedfeed.api.ApiRepository
import scouterkit.chewedfeed.api.ApiSnapshot
import scouterkit.chewedfeed.api.ApiConfig
import scouterkit.chewedfeed.api.SitesCache
import scouterkit.chewedfeed.notifications.PhoneNotifications
import scouterkit.chewedfeed.providers.PhoneBattery
import scouterkit.chewedfeed.providers.PhoneMedia
import scouterkit.chewedfeed.providers.LastCase
import android.os.IBinder
import android.os.Looper
import scouterkit.chewedfeed.dashboard.Screen
import scouterkit.chewedfeed.GlassesStatus
import scouterkit.chewedfeed.GlassesEvent
import android.os.SystemClock
import scouterkit.chewedfeed.DisplaySettings
import scouterkit.chewedfeed.GlassesSession
import scouterkit.chewedfeed.MainActivity
import scouterkit.chewedfeed.Native
import scouterkit.chewedfeed.R
import scouterkit.chewedfeed.StartConfig
import scouterkit.chewedfeed.StartOutcome
import scouterkit.chewedfeed.bluetooth.AndroidBleAdapter
import scouterkit.chewedfeed.bluetooth.ArmsLink
import scouterkit.chewedfeed.bluetooth.BluetoothWatch
import scouterkit.chewedfeed.bluetooth.HandlerScheduler
import scouterkit.chewedfeed.bluetooth.LinkStatus
import scouterkit.chewedfeed.bluetooth.NativeEvents
import scouterkit.chewedfeed.notifications.Hub
import scouterkit.chewedfeed.render.GlassesScreen

// Keeps the glasses session going with the screen off: a connectedDevice foreground service with a status
// notification and a Stop action. Started explicitly from the app; a sticky restart after process death comes
// back only if the user had not stopped it, and then waits for ownership to be confirmed before connecting.
// Android may still stop it (Doze, vendor battery limits, force-stop): the app shows the battery setting.
// No wake lock: the BLE callbacks wake the process and nothing here polls on its own.
// All Lifecycle calls run on the main thread.
@SuppressLint("MissingPermission")
class GlassesService : Service(), LifecycleActions {
    private val main = Handler(Looper.getMainLooper())
    private val lifecycle = Lifecycle(this)
    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private var retry: Runnable? = null
    private var conn: Connection? = null
    private var foreground = false
    // Ownership with the laptop (handover): the coordinator decides; acquire and release go through Lifecycle.
    private val hub by lazy { AndroidPeers.hub(this) }
    private val snapshots = SnapshotBridge { main.post { conn?.restoreSnapshot() } }
    // The laptop's shared AI usage and stats: kept while the laptop holds the glasses, shown when the phone does.
    private val remote = RemoteTelemetry(SystemClock::elapsedRealtime)
    private var coordinator: Coordinator? = null
    private val links = java.util.concurrent.ConcurrentHashMap<PeerConn, ConnLink>()
    private var acquireDone: ((Boolean) -> Unit)? = null
    private var releaseDone: (() -> Unit)? = null
    private var eligibleSent: Boolean? = null
    private var listening = false

    // The glasses as the coordinator drives them. Acquire ends when the dashboard drew its first full frame
    // (Connection.opened); release ends when the session stopped (blank, deinit, GATT closed).
    private val glasses = object : OwnershipNative {
        override fun acquire(done: (Boolean) -> Unit) {
            acquireDone = done
            lifecycle.ownership(true)
        }

        override fun release(done: () -> Unit) {
            acquireDone?.let { acquireDone = null; it(false) }
            releaseDone = done
            lifecycle.ownership(false)
            if (conn == null) finishRelease()
        }

        override fun abort() {
            conn?.stop {}
            conn = null
            finishRelease()
        }
    }

    private fun finishRelease() {
        releaseDone?.let { releaseDone = null; it() }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = refresh()
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { State.online = true; State.changed(); main.post { conn?.network(true) } }
        override fun onLost(n: Network) { State.online = false; State.changed(); main.post { conn?.network(false) } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.service_channel), NotificationManager.IMPORTANCE_LOW))
        registerReceiver(bluetoothReceiver, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        })
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                coordinator?.stop() // releases and tells the laptop
                lifecycle.userStop()
            }
            ACTION_RELOAD -> if (foreground) reloaded()
            ACTION_PRESENT -> if (enterForeground()) { // the glasses came into range (GlassesPresence)
                if (lifecycle.phase == Phase.STOPPED) lifecycle.restored(prefs().getBoolean("wanted", false))
                refresh()
                reconcile()
                main.post { lifecycle.present() }
            } else {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> if (enterForeground()) {
                lifecycle.userStart()
                refresh()
                reconcile()
            } else if (!foreground) {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> { // a sticky restart: only what was saved
                val wanted = prefs().getBoolean("wanted", false)
                if (!wanted || !enterForeground()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                lifecycle.restored(true)
                refresh()
                reconcile()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        coordinator?.close()
        coordinator = null
        unlisten()
        disconnect()
        cancelRetry()
        runCatching { unregisterReceiver(bluetoothReceiver) }
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) }
        runCatching { api.close() }
        runCatching { waiter.shutdownNow() }
        State.phase = Phase.STOPPED; State.detail = ""; State.changed()
        super.onDestroy()
    }

    // The Nearby devices permission is what lets a connectedDevice service start (Android 14); without it, or
    // when Android refuses a start from the background, the service does not run and says why.
    private fun enterForeground(): Boolean {
        if (foreground) return true
        if (!permitted()) {
            State.phase = Phase.NEEDS_PERMISSION; State.changed()
            return false
        }
        return try {
            startForeground(NOTIFICATION, notification(Phase.STOPPED.text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            foreground = true
            true
        } catch (e: ForegroundServiceStartNotAllowedException) {
            State.phase = Phase.STOPPED; State.detail = "Android did not allow a start in the background: open the app"; State.changed()
            false
        }
    }

    // Starts the ownership coordinator (once per service): standalone without a paired laptop; with one, it
    // listens for the laptop and learns its state before touching the glasses (a cold start or process death
    // reconciles with the peer first).
    private fun reconcile() {
        if (coordinator != null) return syncAvailability()
        val enrolled = hub.laptopEnrolled()
        val app = AppSettings.load(Prefs(this, "app"))
        remote.enable(app.ai, app.stats) // a source switched off in Settings is cleared and ignored
        val c = Coordinator(enrolled, glasses, mainScheduler, SystemClock::elapsedRealtime, snapshots, { st ->
            State.owner = st.owner; State.laptop = if (!st.enrolled) "none" else if (st.laptopConnected) "connected" else "unreachable"
            State.changed()
        }, remote = remote, onTelemetry = { conn?.remoteChanged() })
        coordinator = c
        if (enrolled) listen()
        eligibleSent = lifecycle.eligible
        c.start(lifecycle.eligible, AppSettings.load(Prefs(this, "app")).owner == OwnerMode.KEEP_ON_PHONE)
    }

    // The laptop's connections reach the coordinator on the main thread.
    private fun listen() {
        hub.heartbeat = { coordinator?.heartbeat() ?: linkedMapOf("phase" to "idle", "ready_epoch" to 0) }
        hub.onConn = { pc ->
            val link = ConnLink(pc)
            links[pc] = link
            main.post { coordinator?.linkUp(link) ?: link.close() }
            val handler: (Message) -> Unit = { m -> main.post { coordinator?.message(link, m) } }
            handler
        }
        hub.onClosed = { pc -> links.remove(pc)?.let { link -> main.post { coordinator?.linkDown(link) } } }
        listening = runCatching { hub.open("service") }.isSuccess
    }

    private fun unlisten() {
        if (!listening) return
        listening = false
        hub.onConn = null
        hub.onClosed = null
        hub.close("service")
        links.keys.forEach { it.close() }
        links.clear()
    }

    // The phone's own conditions, as availability for the coordinator (only when they change).
    private fun syncAvailability(why: String = "resume") {
        val e = lifecycle.eligible
        if (e == eligibleSent) return
        eligibleSent = e
        coordinator?.availability(e, why)
    }

    // Pairing or the owner mode changed (Setup, the main screen).
    private fun reloaded() {
        val c = coordinator ?: return
        if (c.state.enrolled != hub.laptopEnrolled()) {
            // A laptop was paired or forgotten: start over with the glasses released.
            c.close()
            coordinator = null
            unlisten()
            acquireDone = null
            lifecycle.ownership(false)
            finishRelease()
            eligibleSent = null
            reconcile()
        } else {
            val app = AppSettings.load(Prefs(this, "app"))
            c.pin(app.owner == OwnerMode.KEEP_ON_PHONE)
            remote.enable(app.ai, app.stats)
            conn?.remoteChanged()
        }
    }

    private fun permitted() = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun saved(): Pair<String, String>? {
        val p = getSharedPreferences("glasses", Context.MODE_PRIVATE)
        val left = p.getString("left", null) ?: return null
        val right = p.getString("right", null) ?: return null
        if (!permitted()) return null
        val bonded = adapter.bondedDevices.map { it.address }.toSet()
        return if (left in bonded && right in bonded) left to right else null
    }

    private fun refresh() {
        main.post {
            lifecycle.conditions(adapter?.isEnabled == true, permitted(), saved() != null)
            syncAvailability()
        }
    }

    private fun prefs() = getSharedPreferences("service", Context.MODE_PRIVATE)

    // LifecycleActions, on the main thread.

    override fun connect(attempt: Long) {
        val (left, right) = saved() ?: return lifecycle.failed(attempt, setup = true)
        conn = Connection(attempt, left, right).also { it.start() }
    }

    override fun disconnect() {
        val c = conn ?: return finishRelease()
        conn = null
        c.stop { main.post(::finishRelease) } // released only once the session is fully down
    }

    override fun schedule(ms: Long, attempt: Long) {
        cancelRetry()
        retry = Runnable { lifecycle.retryDue(attempt) }.also { main.postDelayed(it, ms) }
    }

    override fun cancelRetry() {
        retry?.let(main::removeCallbacks)
        retry = null
    }

    override fun phase(p: Phase, detail: String) {
        val was = State.phase
        State.phase = p; State.detail = detail; State.changed()
        if (p in setOf(Phase.RETRY_WAIT, Phase.FAILED, Phase.NEEDS_SETUP, Phase.WAITING_BLUETOOTH, Phase.NEEDS_PERMISSION)) {
            // The coordinator decides about retries: an acquire that failed, or a held session that was lost.
            val pending = acquireDone
            acquireDone = null
            if (pending != null) pending(false) else if (was == Phase.ACTIVE) coordinator?.lost()
        }
        if (foreground) getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(p.text))
    }

    override fun stopService() {
        foreground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun saveWanted(wanted: Boolean) {
        prefs().edit().putBoolean("wanted", wanted).apply()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, GlassesService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.icon)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
    }

    // One attempt's session: the two-arm link, the native session and the dashboard runtime (Sites from the API,
    // notifications, music and batteries, shown or hidden by head tilt, the case and touches). Everything it
    // started stops with it; nothing from a stopped connection draws.
    private inner class Connection(val attempt: Long, private val left: String, private val right: String) {
        private val sched = HandlerScheduler()
        private val link = ArmsLink(AndroidBleAdapter(this@GlassesService, adapter, sched.looperHandler), arrayOf(left, right), NativeEvents, sched) { s, why ->
            when (s) {
                LinkStatus.SETUP_NEEDED, LinkStatus.ENCRYPTION_FAILED, LinkStatus.WRONG_FIRMWARE -> main.post { lifecycle.failed(attempt, setup = true, why = why) }
                LinkStatus.FAILED, LinkStatus.PERMISSION_NEEDED -> main.post { lifecycle.failed(attempt, why = why) }
                else -> {}
            }
        }
        private val watch = BluetoothWatch(this@GlassesService, link)
        private val session = GlassesSession(callbacks = { main.post(it) }, onEvents = { _, events -> events(events) })
        private val settings = DisplaySettings.load(this@GlassesService)
        private var screen: GlassesScreen? = null
        private var runtime: DashboardRuntime? = null
        private val phone = PhoneBattery(this@GlassesService, main)
        private val media = PhoneMedia(this@GlassesService, PhoneNotifications.component(this@GlassesService), main) { title ->
            if (conn === this) runtime?.title(title)
        }
        private val tick = object : Runnable {
            override fun run() {
                if (conn !== this@Connection) return
                sample()
                main.postDelayed(this, TICK_MS)
            }
        }

        fun start() {
            watch.start()
            session.start(StartConfig(left, right, settings.dx, settings.dy), link) { outcome ->
                if (conn !== this) return@start
                when (outcome) {
                    is StartOutcome.Failed -> lifecycle.failed(attempt, why = outcome.message)
                    is StartOutcome.Ready -> ready(outcome.generation, outcome.status)
                }
            }
        }

        private fun ready(gen: Long, st: GlassesStatus) {
            session.draw { f ->
                val g = GlassesScreen.open(f, st.width, st.height, settings.dx, settings.scale, Native::departureMono)
                main.post { if (conn === this) opened(gen, g) }
            }
        }

        private fun opened(gen: Long, g: GlassesScreen?) {
            if (g == null) return lifecycle.failed(attempt, why = "no font or canvas")
            scouterkit.chewedfeed.render.DashboardMirror.image = null
            screen = g
            val l = g.renderer.layout
            // Measuring uses the session font from the main thread: native calls take the session lock.
            val area = TextArea(l.textW, l.rows, g.renderer.footerWidth()) { t -> g.measure(t) }
            val r = DashboardRuntime(settings, AppSettings.load(Prefs(this@GlassesService, "app")), area, mainScheduler,
                SystemClock::elapsedRealtime, System::currentTimeMillis, sites, ::draw, bridge = snapshots, remote = remote)
            runtime = r
            State.onTouch = { arm, taps -> if (conn === this) runtime?.touch(arm, taps) }
            lifecycle.connected(attempt)
            r.network(State.online)
            r.start(gen)
            acquireDone?.let { acquireDone = null; it(true) } // both arms up and the first frame drawn
            Hub.attach(mainExecutor) { e -> if (conn === this) runtime?.notification(e) }
            phone.start()
            media.start()
            sample()
            main.postDelayed(tick, TICK_MS)
        }

        fun network(online: Boolean) = runtime?.network(online)

        fun restoreSnapshot() = runtime?.restoreSnapshot()

        fun remoteChanged() = runtime?.remoteChanged()

        // Head angle, case and batteries, read on the session thread; then what to show.
        private fun sample() {
            session.draw { f ->
                val st = f.status() ?: return@draw
                main.post { if (conn === this) runtime?.sampled(st, phone.percent, phone.charging) }
            }
        }

        private fun events(events: List<GlassesEvent>) {
            if (conn !== this) return
            for (e in events) when {
                e.type == GlassesEvent.INPUT && e.trigger == GlassesEvent.TRIGGER_TOUCH -> runtime?.touch(e.arm, e.a)
                e.type == GlassesEvent.INPUT && e.trigger == GlassesEvent.TRIGGER_CASE -> LastCase.event(e.a) // shown at the next sample
            }
        }

        // The page or a popup, or black and off.
        private fun draw(s: Screen) {
            val g = screen ?: return
            val r = runtime ?: return
            when (s) {
                Screen.Hidden -> session.draw { g.hide() }
                is Screen.Shown -> {
                    val b = r.batteries
                    session.draw { g.show(s.page, s.index, s.total, s.paused, s.popup, b) { w -> r.footer(w) } }
                }
            }
        }

        // Blank, deinitialize (closes GATT, ends reconnects), then free the link's thread; done after all of it.
        fun stop(done: () -> Unit) {
            State.onTouch = null
            Hub.detach()
            main.removeCallbacks(tick)
            media.stop()
            phone.stop()
            runtime?.stop()
            runtime = null
            session.stop {
                scouterkit.chewedfeed.render.DashboardMirror.image = null
                watch.stop()
                sched.quit()
                session.close()
                done()
            }
        }
    }

    // The Chewedfeed API for the runtime: the repository fetches on its executor; the wait for the result runs
    // here, the answer on the main thread.
    private val api by lazy { ApiRepository(androidSessionCredentials(this), cache = SitesCache.forApp(this)) }
    private val waiter by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "api-wait").apply { isDaemon = true } } }
    private val sites = object : SitesSource {
        override fun refresh(config: ApiConfig, done: (ApiSnapshot?) -> Unit): Cancellable {
            val r = api.refresh(config)
            val f = waiter.submit {
                val snapshot = runCatching { r.await(config.refreshTimeoutMs + 5_000L, TimeUnit.MILLISECONDS) }.getOrNull()
                main.post { done(snapshot) }
            }
            return object : Cancellable {
                override fun cancel() { r.cancel(); f.cancel(true) }
            }
        }

        // ponytail: a small file read on the main thread at start; move it to the waiter if it ever shows up in traces.
        override fun cached(config: ApiConfig) = api.cached(config)
    }
    private val mainScheduler = object : Scheduler {
        override fun post(task: () -> Unit) { main.post(task) }
        override fun postDelayed(ms: Long, task: () -> Unit): Cancellable {
            val r = Runnable(task)
            main.postDelayed(r, ms)
            return object : Cancellable { override fun cancel() = main.removeCallbacks(r) }
        }
    }

    // What the app shows; changed on the main thread.
    object State {
        @Volatile var phase = Phase.STOPPED
        @Volatile var detail = ""
        @Volatile var online = false
        @Volatile var owner = "none"    // the coordinator's view: this, peer, unknown, none
        @Volatile var laptop = "none"   // none (not paired), connected, unreachable
        internal var onTouch: ((Int, Int) -> Unit)? = null
        fun touch(arm: Int, taps: Int) {
            if (phase == Phase.ACTIVE && arm in 0..1 && taps in 1..3) onTouch?.invoke(arm, taps)
        }
        var listener: (() -> Unit)? = null
        fun changed() { listener?.let { Handler(Looper.getMainLooper()).post(it) } }
    }

    companion object {
        const val ACTION_START = "scouterkit.chewedfeed.START"
        const val ACTION_STOP = "scouterkit.chewedfeed.STOP"
        const val ACTION_PRESENT = "scouterkit.chewedfeed.PRESENT"
        const val ACTION_RELOAD = "scouterkit.chewedfeed.RELOAD"
        private const val CHANNEL = "glasses"
        private const val NOTIFICATION = 1
        private const val TICK_MS = 500L // the desktop's head-angle interval

        fun start(c: Context) = c.startForegroundService(Intent(c, GlassesService::class.java).setAction(ACTION_START))
        fun present(c: Context) = c.startForegroundService(Intent(c, GlassesService::class.java).setAction(ACTION_PRESENT))
        // Pairing or the owner mode changed: picked up if the service runs (otherwise at its next start).
        fun reload(c: Context) {
            if (State.phase != Phase.STOPPED) runCatching { c.startService(Intent(c, GlassesService::class.java).setAction(ACTION_RELOAD)) }
        }
        fun stop(c: Context) = c.startService(Intent(c, GlassesService::class.java).setAction(ACTION_STOP))
    }
}
