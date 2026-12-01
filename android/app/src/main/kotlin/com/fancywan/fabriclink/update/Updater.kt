package com.fancywan.fabriclink.update

import com.fancywan.fabriclink.api.AppError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Asks for the "install unknown apps" permission when needed; true when installing may go ahead. */
fun interface InstallPreparer {
    suspend fun allowInstalls(): Boolean
}

/** The system installer (PackageInstaller in the app, a fake in tests). */
fun interface PackageHandoff {
    /**
     * Hands [apk] (verified) to the installer and returns once it has taken over;
     * the outcome arrives at [Updater.installFinished]. Throws [AppError] when
     * the package is not a newer build of this app or the installer refused it.
     */
    suspend fun install(apk: File)
}

enum class UpdatePhase { IDLE, DOWNLOADING, VERIFYING, INSTALLING }

data class UpdateState(
    val checking: Boolean = false,
    /** The last check found nothing newer. */
    val upToDate: Boolean = false,
    val available: UpdateInfo? = null,
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val received: Long = 0,
    val total: Long? = null,
    val error: AppError? = null,
) {
    val busy: Boolean get() = checking || phase != UpdatePhase.IDLE
}

/** What the Settings page uses. */
interface UpdateModel {
    /** False in builds without an update address or key: no update UI. */
    val enabled: Boolean
    val currentVersion: String
    val state: StateFlow<UpdateState>
    fun check()
    fun install(prepare: InstallPreparer)
}

/** Builds without updates. */
class NoUpdates(override val currentVersion: String) : UpdateModel {
    override val enabled = false
    override val state: StateFlow<UpdateState> = MutableStateFlow(UpdateState())
    override fun check() {}
    override fun install(prepare: InstallPreparer) {}
}

/**
 * Self-update as on the desktop: the manifest at [url] names the newest version
 * and, for [platform], the APK and its minisign signature (checked against
 * [publicKey]). Only a version newer than [currentVersion] is offered. The APK
 * is downloaded into [dir], verified, and handed to [installer]. The last check
 * and what it found are kept in [storeFile], so the automatic check runs at most
 * once a day.
 */
class Updater(
    private val url: String,
    private val publicKey: String,
    override val currentVersion: String,
    private val platform: String?,
    private val dir: File,
    private val storeFile: File,
    private val installer: PackageHandoff,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val http: UpdateHttp = UpdateHttp(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) : UpdateModel {
    companion object {
        const val CHECK_EVERY_MS = 24 * 3600 * 1000L
        private const val PROGRESS_STEP = 256 * 1024L
    }

    override val enabled = url.isNotBlank() && publicKey.isNotBlank()

    @Volatile private var lastCheck: Long? = null
    private val _state = MutableStateFlow(UpdateState())
    override val state: StateFlow<UpdateState> = _state.asStateFlow()

    init {
        if (enabled) load()
    }

    private fun load() {
        val o = runCatching { JSONObject(storeFile.readText()) }.getOrNull() ?: return
        lastCheck = o.optLong("last_check", 0L).takeIf { it > 0 }
        val found = o.optJSONObject("found")?.let { runCatching { UpdateInfo.fromJson(it) }.getOrNull() }
        // After an update the stored release is the running one.
        if (found != null && UpdateManifest.isNewer(found.version, currentVersion)) _state.update { it.copy(available = found) }
    }

    private fun save(found: UpdateInfo?) {
        runCatching {
            val o = JSONObject().put("last_check", lastCheck)
            found?.let { o.put("found", it.toJson()) }
            storeFile.parentFile?.mkdirs()
            storeFile.writeText(o.toString())
        }.onFailure { log("update: saving the last check failed: $it") }
    }

    private fun apkFile(version: String) = File(dir, "FabricLink-${version.filter { it.isLetterOrDigit() || it in ".-_" }}.apk")

    /** Removes downloads other than the one for the update still on offer. */
    fun cleanUp(): Job = scope.launch(io) {
        val keep = state.value.available?.let { apkFile(it.version).name }
        dir.listFiles()?.filter { it.name != keep }?.forEach { it.delete() }
    }

    /** Checks unless the last check is less than a day old (errors are only logged). */
    fun checkIfDue(): Job? {
        if (!enabled) return null
        val last = lastCheck
        val now = clock()
        if (last != null && now >= last && now - last < CHECK_EVERY_MS) return null
        return scope.launch { runCatching { checkNow(quiet = true) } }
    }

    override fun check() {
        scope.launch {
            try {
                checkNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // In the state already.
            }
        }
    }

    override fun install(prepare: InstallPreparer) {
        scope.launch {
            try {
                installNow(prepare)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // In the state already.
            }
        }
    }

    /** Fetches the manifest; returns the update on offer (null: up to date). With [quiet], errors are not shown. */
    suspend fun checkNow(quiet: Boolean = false): UpdateInfo? {
        if (!enabled) throw AppError("update_disabled", "this build has no update address").also { if (!quiet) fail(it) }
        if (_state.value.busy) return _state.value.available
        _state.update { it.copy(checking = true, error = if (quiet) it.error else null) }
        try {
            val found = onIo {
                val body = http.fetchManifest(url)
                UpdateManifest.parse(body, currentVersion, platform)
            }
            lastCheck = clock()
            onIo { save(found) }
            _state.update { it.copy(checking = false, available = found, upToDate = found == null, error = null) }
            return found
        } catch (e: AppError) {
            log("update check: ${e.code}: ${e.message}")
            if (quiet) {
                lastCheck = clock()
                runCatching { onIo { save(_state.value.available) } }
            }
            _state.update { it.copy(checking = false, error = if (quiet) it.error else e) }
            throw e
        } catch (e: CancellationException) {
            _state.update { it.copy(checking = false) }
            throw e
        }
    }

    /** Downloads, verifies and hands over the update on offer. */
    suspend fun installNow(prepare: InstallPreparer) {
        val a = _state.value.available ?: throw AppError("update_none", "no update is available").also { fail(it) }
        if (_state.value.busy) return
        _state.update { it.copy(phase = UpdatePhase.DOWNLOADING, received = 0, total = null, error = null) }
        try {
            if (!prepare.allowInstalls()) throw AppError("update_permission", "FabricLink may not install apps")
            val apk = apkFile(a.version)
            if (!onIo { apk.isFile }) download(a, apk)
            _state.update { it.copy(phase = UpdatePhase.VERIFYING) }
            onIo {
                try {
                    apk.inputStream().use { Minisign.verify(publicKey, it, a.signature) }
                } catch (e: Exception) {
                    apk.delete()
                    throw e
                }
            }
            _state.update { it.copy(phase = UpdatePhase.INSTALLING) }
            installer.install(apk)
        } catch (e: CancellationException) {
            _state.update { it.copy(phase = UpdatePhase.IDLE) }
            throw e
        } catch (e: Exception) {
            val err = e as? AppError ?: AppError("internal", e.toString())
            log("update install: ${err.code}: ${err.message}")
            fail(err)
            throw err
        }
    }

    private suspend fun download(a: UpdateInfo, apk: File) {
        val part = File(dir, apk.name + ".part")
        onIo {
            if (!dir.isDirectory && !dir.mkdirs()) throw AppError("storage", "cannot create $dir")
            var shown = -PROGRESS_STEP
            val job = kotlin.coroutines.coroutineContext
            http.download(a.url, part, { received, total ->
                if (received - shown >= PROGRESS_STEP || received == total) {
                    shown = received
                    _state.update { it.copy(received = received, total = total) }
                }
            }, cancelled = { !job.isActive })
            if (!part.renameTo(apk)) throw AppError("storage", "cannot rename $part")
        }
    }

    /** The installer's outcome: null when installed, else why not; [aborted] when the user declined. */
    fun installFinished(error: AppError?, aborted: Boolean = false) {
        if (error != null) log("update install: ${error.code}: ${error.message}")
        _state.update { it.copy(phase = UpdatePhase.IDLE, error = if (aborted) null else error) }
    }

    private fun fail(e: AppError) = _state.update { it.copy(checking = false, phase = UpdatePhase.IDLE, error = e) }

    private suspend fun <T> onIo(fn: suspend () -> T): T = withContext(io) {
        try {
            fn()
        } catch (e: AppError) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            throw AppError("storage", e.toString())
        } catch (e: Exception) {
            throw AppError("internal", e.toString())
        }
    }
}
