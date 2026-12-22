package dev.moriya.appsupdater

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PersistableBundle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Wi-Fi auto-update (v0.2.8): when the device is on unmetered
 * Wi-Fi, check GitHub Releases, download every installed app
 * that has a newer version, and install it through this app's
 * own PackageInstaller flow. Mobile data never triggers it and
 * is never used by it.
 *
 * Mechanism: a persisted JobScheduler job whose required network
 * is a Wi-Fi transport with internet capability. The system runs
 * it when that constraint becomes true, which is what makes
 * "on Wi-Fi connection" work while the app process is dead — a
 * ConnectivityManager callback alone cannot, since nothing is
 * alive to register it. Each run schedules the next one a
 * cooldown later, so staying on Wi-Fi re-checks periodically and
 * reconnecting after the cooldown checks promptly. The job is
 * (re)armed on app launch, on boot, and after this app itself is
 * replaced, so no single arming point is load-bearing.
 *
 * The job constraint alone is not trusted with the mobile-data
 * guarantee: before the scan, before each download, and before
 * each install, the runner re-checks that the default route is
 * unmetered Wi-Fi (a VPN over Wi-Fi counts, a VPN over mobile
 * data does not — see Logic.isUnmeteredWifiRoute). Downloads
 * themselves are resumable (Store.download), so losing Wi-Fi
 * mid-transfer costs nothing but time.
 *
 * Installs run one at a time, waiting for each to land before
 * starting the next, so user-confirmation prompts cannot stack.
 * This app's own update goes last: installing it replaces the
 * running process.
 */
object AutoUpdate {

    private const val PREFS = "appsupdater-auto"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_CHECK_AT = "last_check_at"
    private const val KEY_LAST_RESULT = "last_result"

    const val JOB_ID = 1002

    /** Minimum spacing between automatic checks. */
    const val COOLDOWN_MS = 2L * 60 * 60 * 1000

    /** Retry spacing after a run that could not proceed (Wi-Fi
     *  lost, install confirmation pending, ...). The job's Wi-Fi
     *  constraint still gates the actual start. */
    private const val RETRY_MS = 30L * 60 * 1000

    /** How long to wait for one install to land before treating
     *  it as pending user confirmation and stopping the run. */
    private const val INSTALL_WAIT_MS = 90_000L

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) {
            schedule(context, delayMs = 0)
        } else {
            cancel(context)
        }
    }

    fun lastCheckAt(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_CHECK_AT, 0L)

    fun lastResult(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_RESULT, null)

    private fun recordRun(context: Context, result: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_CHECK_AT, System.currentTimeMillis())
            .putString(KEY_LAST_RESULT, result)
            .apply()
    }

    /** One-line status for the main screen. */
    fun statusLine(context: Context): String {
        val state = if (isEnabled(context)) "有効" else "無効"
        val at = lastCheckAt(context)
        val whenText = if (at > 0) {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(at))
        } else {
            "未実行"
        }
        val result = lastResult(context)
        return "Wi-Fi自動更新: $state / 前回 $whenText" +
            if (result != null) " / $result" else ""
    }

    // -- scheduling -----------------------------------------------------

    /** Arm the job if it is not already pending. Called on app
     *  launch, boot, and self-replacement. The delay honours the
     *  cooldown from the last automatic check, so relaunching the
     *  app does not by itself trigger a check. */
    fun ensureScheduled(context: Context) {
        if (!isEnabled(context)) return
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val last = lastCheckAt(context)
        val delay = if (last <= 0) 0L
            else maxOf(0L, last + COOLDOWN_MS - System.currentTimeMillis())
        schedule(context, delay)
    }

    fun schedule(context: Context, delayMs: Long) {
        if (!isEnabled(context)) return
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val network = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val job = JobInfo.Builder(
            JOB_ID, ComponentName(context, AutoUpdateJobService::class.java)
        )
            .setRequiredNetwork(network)
            .setPersisted(true)
            .setMinimumLatency(delayMs)
            .setBackoffCriteria(RETRY_MS, JobInfo.BACKOFF_POLICY_LINEAR)
            .setExtras(PersistableBundle())
            .build()
        val result = scheduler.schedule(job)
        Timing.logLine(
            "auto update: job scheduled delay=${delayMs}ms result=$result"
        )
    }

    fun cancel(context: Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        Timing.logLine("auto update: job cancelled")
    }

    // -- Wi-Fi route check ------------------------------------------------

    private fun transportNames(caps: NetworkCapabilities?): Set<String> {
        if (caps == null) return emptySet()
        val out = mutableSetOf<String>()
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) out += "wifi"
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) out += "cellular"
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) out += "vpn"
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) out += "ethernet"
        return out
    }

    /** True only when the default route is unmetered Wi-Fi
     *  (directly, or under a VPN). This is the check that keeps
     *  auto-update traffic off mobile data even if the job
     *  constraint and the routing table disagree. */
    fun isOnUnmeteredWifi(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        // The platform does not expose a VPN's underlying network
        // through the public API, so a VPN default route counts
        // as Wi-Fi only when a validated, unmetered Wi-Fi network
        // with internet capability is present. A Wi-Fi network
        // without validated internet (the case where the device
        // falls back to mobile data under the VPN) does not
        // count, which is what keeps mobile data out.
        val anyWifi = cm.allNetworks.any { network ->
            val c = cm.getNetworkCapabilities(network)
            c != null &&
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }
        return Logic.isUnmeteredWifiRoute(
            activeTransports = transportNames(caps),
            underlyingTransports = emptySet(),
            anyWifiNetwork = anyWifi,
            metered = cm.isActiveNetworkMetered
        )
    }

    // -- the run ----------------------------------------------------------

    /**
     * One automatic check-download-install pass. Blocking; call
     * from a background thread. [forceWifi] is the debug-build CI
     * hook only (the emulator's network is not Wi-Fi); production
     * callers never pass it. Returns a one-line summary, also
     * recorded for the main screen.
     */
    fun runOnce(context: Context, forceWifi: Boolean = false): String {
        if (!isEnabled(context)) {
            return finish(context, "無効のため実行しませんでした", retry = false)
        }
        if (!forceWifi && !isOnUnmeteredWifi(context)) {
            Timing.logLine("auto update: not on unmetered Wi-Fi, skipping")
            return finish(context, "Wi-Fiではないため実行しませんでした", retry = true)
        }
        Timing.logLine("auto update: check started")
        val items = try {
            GitHubSource.fetchAll(context)
        } catch (e: Exception) {
            Timing.logLine("auto update: scan failed ${e.javaClass.simpleName}")
            return finish(context, "更新確認に失敗しました", retry = true)
        }
        if (items.isEmpty()) {
            return finish(context, "更新確認に失敗しました（結果なし）", retry = true)
        }
        Store.saveLastScan(context, items)

        val byKey = items.associateBy { "${it.project}/${it.fileName}" }
        val candidates = Logic.selectAutoUpdates(items.map { item ->
            val pkg = Store.packageFor(context, item)
            Logic.AutoCandidate(
                project = item.project,
                fileName = item.fileName,
                packageName = pkg,
                installedVersionName = pkg?.let {
                    Store.installedInfo(context, it)?.versionName
                },
                latestVersionName = item.update?.versionName,
                hasDownloadUrl = item.downloadUrl != null,
                hasDigest = (item.update?.sha256 ?: item.assetDigest) != null
            )
        }).mapNotNull { byKey["${it.project}/${it.fileName}"] }
            // Self-update last: installing it replaces this process.
            .sortedBy { if (it.fileName == "apps-updater.apk") 1 else 0 }

        Timing.logLine(
            "auto update: checked ${items.size} rows, candidates=${candidates.size}" +
                if (candidates.isEmpty()) ""
                else " (${candidates.joinToString(", ") { it.fileName }})"
        )
        if (candidates.isEmpty()) {
            return finish(context, "更新はありませんでした", retry = false)
        }
        notify(context, "Wi-Fi自動更新", "${candidates.size} 件の更新をダウンロードしています")

        val done = mutableListOf<String>()
        val problems = mutableListOf<String>()
        for (item in candidates) {
            if (!forceWifi && !isOnUnmeteredWifi(context)) {
                problems += "${item.fileName}: Wi-Fiが切れたため中断"
                break
            }
            val downloadText = Store.runDownload(context, item) { _, _ -> }
            if (!downloadText.startsWith("ダウンロード完了")) {
                problems += "${item.fileName}: $downloadText"
                continue
            }
            if (!forceWifi && !isOnUnmeteredWifi(context)) {
                problems += "${item.fileName}: ダウンロード済み、Wi-Fiが切れたためインストールは次回"
                break
            }
            val pkg = Store.packageFor(context, item)
            val installText = Store.installVerified(context, item)
            if (!installText.startsWith("インストール開始")) {
                problems += "${item.fileName}: $installText"
                continue
            }
            if (pkg == context.packageName) {
                // Self-update: the process is about to be replaced.
                // The package-replaced receiver re-arms the job.
                done += "${item.fileName}（自身の更新を開始）"
                break
            }
            if (pkg != null && waitForInstall(context, pkg, item.update?.versionName)) {
                done += item.fileName
            } else {
                // Confirmation pending or install failed: stop
                // here so prompts do not stack; the next run
                // retries whatever remains.
                problems += "${item.fileName}: インストール確認待ち、または未完了"
                break
            }
        }

        val summary = buildString {
            if (done.isNotEmpty()) append("更新完了: ${done.joinToString(", ")}")
            if (problems.isNotEmpty()) {
                if (isNotEmpty()) append(" / ")
                append(problems.joinToString(" / "))
            }
            if (isEmpty()) append("更新はありませんでした")
        }
        notify(context, "Wi-Fi自動更新", summary)
        return finish(context, summary, retry = problems.isNotEmpty())
    }

    /** Record the outcome and arm the next run: a full cooldown
     *  after a clean pass, sooner after a problem (the Wi-Fi
     *  constraint still gates the start). */
    private fun finish(context: Context, summary: String, retry: Boolean): String {
        recordRun(context, summary)
        Timing.logLine("auto update: $summary")
        schedule(context, if (retry) RETRY_MS else COOLDOWN_MS)
        return summary
    }

    /** Poll until [packageName]'s installed version reaches
     *  [targetVersionName] (or changes at all when the target is
     *  unknown). False on timeout. */
    private fun waitForInstall(
        context: Context, packageName: String, targetVersionName: String?
    ): Boolean {
        val before = Store.installedInfo(context, packageName)?.versionName
        val deadline = System.currentTimeMillis() + INSTALL_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            val now = Store.installedInfo(context, packageName)?.versionName
            val landed = if (targetVersionName != null) {
                now == targetVersionName
            } else {
                now != null && now != before
            }
            if (landed) return true
            try {
                Thread.sleep(2_000)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun notify(context: Context, title: String, text: String) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "Wi-Fi自動更新",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
            val tap = PendingIntent.getActivity(
                context, REQUEST_OPEN,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            // The status line on the main screen still records it.
        }
    }

    private const val CHANNEL_ID = "appsupdater-auto"
    private const val NOTIFICATION_ID = 3002
    private const val REQUEST_OPEN = 3002
}

/** JobService entry point for [AutoUpdate]. The work itself is
 *  blocking network/install I/O, so it runs on a worker thread;
 *  downloads are resumable, so a job stop mid-transfer is safe. */
class AutoUpdateJobService : JobService() {

    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        // Arm the next run up front: if this process is killed
        // mid-pass (including by its own self-update), a job is
        // already pending. runOnce re-arms with the final delay.
        AutoUpdate.schedule(this, AutoUpdate.COOLDOWN_MS)
        worker = thread(name = "wifi-auto-update", isDaemon = true) {
            try {
                AutoUpdate.runOnce(this)
            } catch (e: Exception) {
                Timing.logLine(
                    "auto update: run failed ${e.javaClass.simpleName}: ${e.message}"
                )
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        worker?.interrupt()
        // Reschedule with backoff; the partial downloads resume.
        return true
    }
}

/** Re-arms the auto-update job after boot and after this app is
 *  replaced by its own update. Persisted jobs already survive
 *  both in principle; this keeps the arming explicit and covers
 *  the toggle having been switched on while no job was pending. */
class AutoUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> AutoUpdate.ensureScheduled(context)
        }
    }
}
