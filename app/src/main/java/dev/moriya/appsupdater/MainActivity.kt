package dev.moriya.appsupdater

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Apps Updater: lists the APKs published as GitHub Releases by the
 * watched repositories (discovered via the `android` topic — see
 * GitHubSource; the only source since v0.2.0, the Drive/SAF source
 * was removed), shows the installed version next to each, and
 * downloads / installs on demand. No folder grant is needed.
 *
 * Downloads land in two places: the app's internal downloads
 * directory (used for the in-app PackageInstaller flow) and the
 * public Download/apps-updater/ folder (so `adb shell pm install`
 * can finish an update silently, with no transfer over the adb
 * link: the file is already on the device, fetched at line speed
 * over HTTPS).
 *
 * Automation entry point (used by tools/adb_update.py):
 *   am start -n dev.moriya.appsupdater/.MainActivity \
 *     --es auto_project phone-node-waker --es auto_file phone-node-waker.apk
 * starts the download of that one item as soon as the list is built.
 * Adding `--ez auto_install true` (v0.2.6) makes Apps Updater itself
 * install the item through its own PackageInstaller flow as soon as
 * the download completes and verifies, instead of leaving the file
 * for `adb shell pm install` — so Apps Updater, not the shell,
 * becomes the installer of record for that update.
 */
class MainActivity : Activity() {

    private lateinit var permView: TextView
    private lateinit var autoView: TextView
    private lateinit var autoButton: Button
    private lateinit var timingView: TextView
    private lateinit var confirmButton: Button
    private lateinit var itemsContainer: LinearLayout

    /** Accumulated ms spent in the per-row local-state lookups
     *  (installed version, downloaded file / recorded SHA,
     *  persisted status) during row building. Sub-millisecond calls
     *  are accumulated with nanoTime and reported in ms; reset at
     *  the start of every refresh. Part of the scan-timing summary
     *  (see Timing). */
    @Volatile private var localStateMs: Long = 0L

    private fun <T> timedLocal(block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            localStateMs += (System.nanoTime() - start) / 1_000_000
        }
    }

    private var autoProject: String? = null
    private var autoFile: String? = null
    private var autoInstall: Boolean = false
    private var autoConsumed = false

    private class Row(
        val item: ApkItem,
        val status: TextView,
        val progress: ProgressBar,
        val installButton: Button,
        @Volatile var downloading: Boolean = false
    )

    private val rows = mutableListOf<Row>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readAutoExtras(intent)
        maybeRunTestDownload(intent)
        maybeRunTestAutoUpdate(intent)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        root.addView(TextView(this).apply {
            text = "Apps Updater"
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        val selfInfo = try {
            packageManager.getPackageInfo(packageName, 0)
        } catch (e: Exception) {
            null
        }
        root.addView(TextView(this).apply {
            text = "version ${selfInfo?.versionName ?: "?"} (code ${selfInfo?.longVersionCode ?: "?"})"
            textSize = 13f
        })
        permView = TextView(this).apply { textSize = 13f }
        root.addView(permView)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        buttons.addView(Button(this).apply {
            text = "再読み込み"
            setOnClickListener { refresh() }
        })
        buttons.addView(Button(this).apply {
            text = "インストール許可"
            setOnClickListener { openInstallPermissionSettings() }
        })
        buttons.addView(Button(this).apply {
            text = "トークン設定"
            setOnClickListener { showTokenDialog() }
        })
        root.addView(buttons)

        // Wi-Fi auto-update (v0.2.8): status line plus toggle.
        // Arming the job here (as well as on boot / self-replace)
        // means simply opening the app once after installing this
        // version is enough to start the cycle.
        autoView = TextView(this).apply { textSize = 13f }
        root.addView(autoView)
        autoButton = Button(this).apply {
            setOnClickListener {
                AutoUpdate.setEnabled(this@MainActivity, !AutoUpdate.isEnabled(this@MainActivity))
                refreshAutoUi()
            }
        }
        root.addView(autoButton)
        AutoUpdate.ensureScheduled(this)
        refreshAutoUi()

        confirmButton = Button(this).apply {
            text = "インストール確認を開く"
            visibility = View.GONE
            setOnClickListener {
                val confirm = AppState.pendingConfirmIntent
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        startActivity(confirm)
                    } catch (e: Exception) {
                        Toast.makeText(this@MainActivity, "確認画面を開けませんでした", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        root.addView(confirmButton)

        root.addView(TextView(this).apply {
            text = "ダウンロード先（adb 用）: ${Store.DOWNLOADS_ABS_DIR}/<ファイル名>"
            textSize = 12f
        })

        // Last scan's phase summary, persisted by Timing so it
        // survives process restarts.
        timingView = TextView(this).apply {
            text = Timing.lastSummary(this@MainActivity) ?: "前回スキャン: -"
            textSize = 12f
        }
        root.addView(timingView)

        itemsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(itemsContainer)

        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(
                downloadReceiver,
                IntentFilter(DownloadService.ACTION_DOWNLOAD_STATE),
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(downloadReceiver, IntentFilter(DownloadService.ACTION_DOWNLOAD_STATE))
        }
        if (!isTestHookIntent(intent)) refresh()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(downloadReceiver)
        } catch (e: Exception) {
            // Not registered (defensive; onCreate always registers).
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readAutoExtras(intent)
        maybeRunTestDownload(intent)
        maybeRunTestAutoUpdate(intent)
        autoConsumed = false
        // Debug test hooks must not each trigger a full GitHub
        // scan: the CI emulator test fires many of them, and the
        // unauthenticated API quota on a shared runner IP is the
        // binding constraint (observed exhausted in v0.2.8 CI).
        if (!isTestHookIntent(intent)) refresh()
    }

    override fun onResume() {
        super.onResume()
        updateHeader()
        if (::autoView.isInitialized) refreshAutoUi()
        // Keep the persisted scan-timing summary visible.
        Timing.lastSummary(this)?.let { timingView.text = it }
        // Reflect install outcomes recorded by InstallReceiver while
        // this activity was not in front, and download outcomes
        // recorded by DownloadService (a download may have finished
        // while this activity was backgrounded or recreated).
        for (row in rows) {
            Store.statusFor(this, row.item)?.let { row.status.text = it }
            if (!row.downloading) refreshInstallEnabled(row)
        }
        confirmButton.visibility =
            if (AppState.pendingConfirmIntent != null) View.VISIBLE else View.GONE
    }

    private fun refreshAutoUi() {
        if (!::autoView.isInitialized || !::autoButton.isInitialized) return
        autoView.text = AutoUpdate.statusLine(this)
        autoButton.text = if (AutoUpdate.isEnabled(this)) {
            "Wi-Fi自動更新を無効にする"
        } else {
            "Wi-Fi自動更新を有効にする"
        }
    }

    /**
     * CI test hook (debug builds only): `--ez test_auto_update true`
     * runs one Wi-Fi auto-update pass with the Wi-Fi route check
     * forced, because the emulator's network is not Wi-Fi. The
     * scan, candidate selection, and scheduling under test are the
     * real ones. Gated on FLAG_DEBUGGABLE like the download hook.
     */
    /** True for the debug-only CI test hooks (download / auto
     *  update). Always false in release builds. */
    private fun isTestHookIntent(intent: Intent?): Boolean {
        intent ?: return false
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            return false
        }
        return intent.hasExtra("test_file") || intent.hasExtra("test_auto_update")
    }

    private fun maybeRunTestAutoUpdate(intent: Intent?) {
        intent ?: return
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            return
        }
        if (!intent.getBooleanExtra("test_auto_update", false)) return
        thread(name = "test-auto-update", isDaemon = true) {
            val summary = AutoUpdate.runOnce(this, forceWifi = true)
            Timing.logLine("auto update test hook: $summary")
            runOnUiThread { refreshAutoUi() }
        }
    }

    private fun readAutoExtras(intent: Intent?) {
        autoProject = intent?.getStringExtra("auto_project")
        autoFile = intent?.getStringExtra("auto_file")
        autoInstall = intent?.getBooleanExtra("auto_install", false) ?: false
    }

    /**
     * CI test hook (debug builds only): extras
     *   --es test_file ci-test.apk --es test_url http://10.0.2.2:8123/ci-test.apk \
     *   --es test_sha256 <hex> --el test_size <bytes>
     * start a DownloadService download of a synthetic GitHub-shaped
     * item, so the emulator test can exercise the real
     * foreground-service download + hash-verify + publish path end
     * to end without a network. Gated on FLAG_DEBUGGABLE: the
     * release build ignores these extras entirely.
     */
    private fun maybeRunTestDownload(intent: Intent?) {
        intent ?: return
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            return
        }
        val file = intent.getStringExtra("test_file") ?: return
        val url = intent.getStringExtra("test_url") ?: return
        val sha = intent.getStringExtra("test_sha256")
        val size = intent.getLongExtra("test_size", -1L)
        val item = ApkItem(
            project = "ci-test",
            fileName = file,
            size = size,
            modified = 0L,
            update = UpdateInfo(
                file = file,
                buildId = null,
                versionName = "9.9.9",
                versionCode = 99L,
                sha256 = sha,
                size = if (size > 0) size else null
            ),
            source = "GitHub",
            downloadUrl = url,
            assetDigest = sha
        )
        try {
            DownloadService.start(this, item)
        } catch (e: Exception) {
            Toast.makeText(this, "test download start failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // -- header -------------------------------------------------------------

    private fun updateHeader() {
        permView.text = if (packageManager.canRequestPackageInstalls()) {
            "不明なアプリのインストール: 許可済み"
        } else {
            "不明なアプリのインストール: 未許可（「インストール許可」から許可してください）"
        }
    }

    /**
     * Optional GitHub token (v0.2.2). Without a token the GitHub
     * API allows 60 requests/hour per IP address, which a shared
     * carrier-NAT address can exhaust through no fault of the
     * user; a personal token raises the limit to 5,000/hour for
     * the token's own account. The token is stored only in the
     * app's private preferences and sent only as the
     * Authorization header to api.github.com (see GitHubSource).
     */
    private fun showTokenDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(dp(16), dp(8), dp(16), dp(8))
            val current = GitHubSource.token(this@MainActivity)
            if (current != null) {
                setText(current)
                setSelection(text.length)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("GitHub トークン")
            .setMessage(
                "任意です。設定すると GitHub API のレート制限が IP 単位の 60回/時から" +
                    "トークンのアカウント単位の 5,000回/時に上がり、共有 IP でも制限に" +
                    "当たりにくくなります。トークンはこの端末内にのみ保存され、" +
                    "api.github.com への Authorization ヘッダーとしてのみ送信されます。"
            )
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                GitHubSource.setToken(this, input.text.toString())
                val saved = GitHubSource.token(this) != null
                Toast.makeText(
                    this,
                    if (saved) "トークンを保存しました" else "トークンを削除しました",
                    Toast.LENGTH_SHORT
                ).show()
                refresh()
            }
            .setNeutralButton("クリア") { _, _ ->
                GitHubSource.setToken(this, null)
                Toast.makeText(this, "トークンを削除しました", Toast.LENGTH_SHORT).show()
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun openInstallPermissionSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        }
    }

    // -- list ---------------------------------------------------------------

    private fun refresh() {
        updateHeader()
        itemsContainer.removeAllViews()
        rows.clear()
        localStateMs = 0L
        // Stale-while-revalidate (v0.2.0): render the last completed
        // scan's persisted rows immediately; the fresh scan replaces
        // them when it lands. Downloads started from a stale row
        // stay safe — the APK bytes are verified against the
        // release asset's digest after download (Store.download).
        // With no persisted scan (first run), show the loading line
        // until the scan lands, as before.
        val persisted = Store.loadLastScan(this)
            .sortedWith(compareBy({ it.project }, { it.fileName }))
        if (persisted.isNotEmpty()) {
            renderItems(persisted)
        } else {
            itemsContainer.addView(TextView(this).apply { text = "読み込み中…" })
        }
        thread(name = "scan", isDaemon = true) {
            // Whole-scan and GitHub-phase timing (see Timing).
            val scanStart = Timing.now()
            // GitHub Releases source — the only source since
            // v0.2.0: repositories carrying the `android` topic are
            // discovered at scan time and every APK they publish
            // gets a row. The persisted repository list lets the
            // scan start optimistically, and the hardcoded map
            // inside GitHubSource remains as the fallback for when
            // discovery itself fails (see GitHubSource.fetchAll).
            val githubStart = Timing.now()
            var scanFailure: GitHubSource.ScanFailure? = null
            val githubItems = try {
                val fetched = GitHubSource.fetchAll(this)
                scanFailure = GitHubSource.lastScanFailure
                fetched
            } catch (e: Exception) {
                // fetchAll itself is not expected to throw (it
                // guards its workers), but treat it as a transport
                // failure rather than an empty result if it does.
                scanFailure = GitHubSource.ScanFailure(null, null)
                emptyList()
            }
            val failure = scanFailure
            val githubMs = Timing.now() - githubStart
            // A failed (empty) scan never overwrites the persisted
            // last scan: saveLastScan runs only for a scan that
            // actually produced rows.
            if (githubItems.isNotEmpty()) {
                Store.saveLastScan(this, githubItems)
            }
            val items = githubItems
                .sortedWith(compareBy({ it.project }, { it.fileName }))
            runOnUiThread {
                itemsContainer.removeAllViews()
                rows.clear()
                // The timing summary describes the fresh scan, so
                // its local-lookup accumulation starts here, not
                // at the stale render above.
                localStateMs = 0L
                when {
                    items.isNotEmpty() -> renderItems(items)
                    failure != null && persisted.isNotEmpty() -> {
                        // Failed scan (v0.2.2): keep the previous
                        // results on screen under a notice saying
                        // the refresh failed, instead of wiping
                        // them for the not-found line.
                        itemsContainer.addView(TextView(this).apply {
                            text = "更新に失敗しました（${GitHubSource.describeFailure(failure)}）。" +
                                "前回の結果を表示しています。"
                            textSize = 14f
                        })
                        renderItems(persisted)
                    }
                    failure != null -> {
                        itemsContainer.addView(TextView(this).apply {
                            text = "更新に失敗しました（${GitHubSource.describeFailure(failure)}）。" +
                                "通信状態を確認して再読み込みしてください。"
                            textSize = 14f
                        })
                    }
                    else -> {
                        itemsContainer.addView(TextView(this).apply {
                            text = "APK が見つかりませんでした。通信状態を確認して再読み込みしてください。"
                            textSize = 14f
                        })
                    }
                }
                // Whole-scan total runs from the scan thread's
                // start to the end of row building, so it includes
                // the per-row local-state lookups accumulated in
                // localStateMs.
                val totalMs = Timing.now() - scanStart
                Timing.log("local state lookups (installed/downloaded, row build)", localStateMs)
                Timing.log("scan total", totalMs)
                val summary = "前回スキャン: 合計 ${Timing.fmt(totalMs)}ms / " +
                    "GitHub ${Timing.fmt(githubMs)}ms / " +
                    "ローカル ${Timing.fmt(localStateMs)}ms"
                Timing.logLine(summary)
                Timing.saveSummary(this@MainActivity, summary)
                timingView.text = summary
                maybeRunAuto()
            }
        }
    }

    /** Render rows grouped by project: one header per project,
     *  every file of that project underneath it. Used for both the
     *  persisted (stale) rows and the fresh scan's rows. */
    private fun renderItems(items: List<ApkItem>) {
        for ((project, groupItems) in items.groupBy { it.project }) {
            itemsContainer.addView(TextView(this).apply {
                text = project
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(18), 0, dp(2))
            })
            for (item in groupItems) {
                addRow(item)
            }
        }
    }

    private fun addRow(item: ApkItem) {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(4))
        }
        block.addView(TextView(this).apply {
            text = item.fileName
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        block.addView(TextView(this).apply {
            text = "${item.source}: ${fmtSize(item.size)}" +
                (if (item.modified > 0) " • ${fmtDate(item.modified)}" else "")
            textSize = 13f
        })
        item.update?.let { u ->
            val parts = mutableListOf<String>()
            u.versionName?.let { parts.add("version $it") }
            u.versionCode?.let { parts.add("code $it") }
            u.buildId?.let { parts.add("build $it") }
            parts.add(if (u.sha256 != null) "sha256 あり" else "sha256 なし")
            block.addView(TextView(this).apply {
                text = "最新版: ${parts.joinToString(" / ")}"
                textSize = 13f
            })
        }
        val knownPackage = Store.packageFor(this, item)
        val installedText = when {
            knownPackage == null -> "パッケージ: ダウンロード後に判明"
            else -> {
                val info = timedLocal { Store.installedInfo(this, knownPackage) }
                if (info == null) {
                    "インストール済み: なし（$knownPackage）"
                } else {
                    // Update judgement by versionName tuple (the
                    // scan knows no versionCodes since v0.2.0 —
                    // see Store.isUpdateAvailable). Unparseable
                    // names make no judgement, as before.
                    val updateMark = if (
                        Store.isUpdateAvailable(item.update?.versionName, info.versionName) == true
                    ) "・更新あり" else ""
                    "インストール済み: ${info.versionName} (code ${info.longVersionCode})$updateMark"
                }
            }
        }
        block.addView(TextView(this).apply {
            text = installedText
            textSize = 13f
        })
        val status = TextView(this).apply {
            textSize = 13f
            text = timedLocal { Store.statusFor(this@MainActivity, item) } ?: ""
        }
        block.addView(status)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        block.addView(progress)
        val rowButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val installButton = Button(this).apply {
            text = "インストール"
            // Enabled when a downloaded file exists and, where its
            // hash was recorded, it still matches what the current
            // release offers. The install action re-hashes the
            // file itself, so this is only the visual gate.
            val expectedSha = item.update?.sha256
            val recordedSha = timedLocal { Store.downloadedSha(this@MainActivity, item.fileName) }
            isEnabled = timedLocal { Store.downloadedFile(this@MainActivity, item.fileName).exists() } &&
                (expectedSha == null || recordedSha == null ||
                    expectedSha.equals(recordedSha, ignoreCase = true))
        }
        val row = Row(item, status, progress, installButton)
        rowButtons.addView(Button(this).apply {
            text = "ダウンロード"
            setOnClickListener { startDownload(row) }
        })
        installButton.setOnClickListener { startInstall(row) }
        rowButtons.addView(installButton)
        block.addView(rowButtons)
        block.addView(View(this).apply {
            setBackgroundColor(0xFF888888.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })
        itemsContainer.addView(block)
        rows.add(row)
    }

    // -- actions --------------------------------------------------------------

    private fun setRowStatus(row: Row, text: String, persist: Boolean = true) {
        if (persist) Store.setStatus(this, row.item.fileName, text, Store.statusKeyFor(row.item))
        runOnUiThread { row.status.text = text }
    }

    private fun startDownload(row: Row, installAfter: Boolean = false) {
        if (row.downloading) return
        val item = row.item
        // Since v0.1.9 the transfer itself runs in DownloadService,
        // a foreground service: on a bare activity thread, the
        // system aborted the socket as soon as the app was
        // backgrounded. The service broadcasts progress/completion
        // (see downloadReceiver); the outcome text is composed and
        // persisted by Store.runDownload.
        row.downloading = true
        row.progress.visibility = View.VISIBLE
        row.progress.isIndeterminate = item.size <= 0
        row.progress.progress = 0
        setRowStatus(row, "ダウンロード中: ${item.fileName}")
        try {
            DownloadService.start(this, item, installAfter)
        } catch (e: Exception) {
            row.downloading = false
            row.progress.visibility = View.GONE
            setRowStatus(row, "ダウンロード開始に失敗: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Progress/completion updates from DownloadService. */
    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val fileName = intent.getStringExtra(DownloadService.EXTRA_FILE) ?: return
            val row = rows.firstOrNull { it.item.fileName == fileName } ?: return
            val done = intent.getBooleanExtra(DownloadService.EXTRA_DONE, false)
            if (!done) {
                val copied = intent.getLongExtra(DownloadService.EXTRA_COPIED, 0L)
                val total = intent.getLongExtra(DownloadService.EXTRA_TOTAL, -1L)
                row.progress.visibility = View.VISIBLE
                if (total > 0) {
                    row.progress.isIndeterminate = false
                    row.progress.progress = ((copied * 100) / total).toInt()
                }
                row.status.text = "ダウンロード中: ${fmtSize(copied)} / ${fmtSize(total)}"
            } else {
                row.downloading = false
                row.progress.visibility = View.GONE
                val text = intent.getStringExtra(DownloadService.EXTRA_STATUS)
                    ?: Store.statusFor(this@MainActivity, row.item)
                if (text != null) row.status.text = text
                refreshInstallEnabled(row)
            }
        }
    }

    /** The install button is usable when a downloaded file is on
     *  disk and, where a download hash was recorded, it still
     *  matches the currently offered artifact. (The install action
     *  itself re-hashes the file, so this is only the visual gate;
     *  it mirrors the initial state computed in addRow.) */
    private fun refreshInstallEnabled(row: Row) {
        val item = row.item
        val downloadedSha = Store.downloadedSha(this, item.fileName)
        val offeredSha = item.update?.sha256
        row.installButton.isEnabled =
            Store.downloadedFile(this, item.fileName).exists() &&
                (offeredSha == null || downloadedSha == null ||
                    offeredSha.equals(downloadedSha, ignoreCase = true))
    }

    private fun startInstall(row: Row) {
        val item = row.item
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "先に「不明なアプリのインストール」を許可してください", Toast.LENGTH_LONG).show()
            openInstallPermissionSettings()
            return
        }
        setRowStatus(row, "インストール中: ${item.fileName}")
        thread(name = "install-${item.fileName}", isDaemon = true) {
            try {
                // Re-verify the stored file against the current
                // release's digest at install time: whatever sits
                // in internal storage is what gets installed, so it
                // must still be the artifact the current release
                // describes.
                val expected = item.update?.sha256
                if (expected != null) {
                    val actual = Store.sha256Of(Store.downloadedFile(this, item.fileName))
                    if (!expected.equals(actual, ignoreCase = true)) {
                        setRowStatus(
                            row,
                            "保存済みファイルの SHA-256 が現在のリリースと一致しないためインストールしません。期待 ${expected.take(12)}… / 実際 ${actual.take(12)}…（再ダウンロードしてください）"
                        )
                        return@thread
                    }
                }
                Store.install(this, item)
            } catch (e: Exception) {
                setRowStatus(row, "インストール開始に失敗: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun maybeRunAuto() {
        if (autoConsumed) return
        val project = autoProject ?: return
        val file = autoFile ?: return
        val row = rows.firstOrNull { it.item.project == project && it.item.fileName == file }
            ?: rows.firstOrNull { it.item.fileName == file }
            ?: return
        autoConsumed = true
        startDownload(row, installAfter = autoInstall)
    }

    // -- helpers ---------------------------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun fmtSize(bytes: Long): String = when {
        bytes < 0 -> "サイズ不明"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    }

    private fun fmtDate(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}
