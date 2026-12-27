package dev.frontconsole.launcher

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal val LocalDoorWatch = staticCompositionLocalOf<DoorWatch?> { null }

internal fun Context.hasDoorWatchCamera() =
    checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

internal class DoorWatch(private val context: Context) {
    private val secret = DeviceSecret(context, "doorwatch-connection", "front.doorwatch.connection")
    var client by mutableStateOf<DoorWatchClient?>(null)
        private set
    var status by mutableStateOf<DoorWatchStatus?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var ready by mutableStateOf(false)
        private set
    var registered by mutableStateOf(false)
        private set
    val models = DoorWatchModels(context)
    var registeringEdge by mutableStateOf(false)
        private set
    fun capturePack(comparing: Boolean) = when {
        verifying -> null
        registeringEdge || (comparing && models.registered) -> models.installed
        else -> models.active
    }
    var enrolling by mutableStateOf(false)
        private set
    var targetLight by mutableStateOf<FaceLighting?>(null)
        private set
    var additions by mutableStateOf(emptySet<FaceLighting>())
        private set
    private val preferences = context.getSharedPreferences("doorwatch-settings", Context.MODE_PRIVATE)
    var originalOnly by mutableStateOf(preferences.getBoolean("originalOnly", false))
        private set
    private val consensus = DoorWatchConsensus()
    var profileLabel by mutableStateOf("")
        private set
    var permitted by mutableStateOf(false)
    var feedback by mutableStateOf("")
        private set
    var toast by mutableStateOf<String?>(null)
    private var verification by mutableStateOf<DoorWatchVerification?>(null)
    val verifying get() = verification != null
    var verificationPassed by mutableStateOf(false)
        private set
    var verificationPrompt by mutableStateOf("")
        private set
    private val observations = DoorWatchPresence()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private var acceptFramesFrom = 0L
    val metrics = DoorWatchMetrics {
        // A frame already being analyzed belongs to the previous session.
        acceptFramesFrom = SystemClock.elapsedRealtime()
        resetSample()
        changed.trySend(Unit)
    }
    var remainingSeconds by mutableStateOf<Int?>(null)
        private set
    // A poll started before the user taps a mode must not overwrite its response.
    private val requests = Mutex()

    val code get() = if (problem != null) DoorWatchCode.BLACK else status?.code
    val label get() = when {
        !ready -> "준비 중"
        problem != null -> "연결 오류"
        client == null -> "연결하기"
        else -> status?.modeLabel ?: "연결 중"
    }
    val monitoring get() = registered && permitted && status?.mode == "auto" && !enrolling &&
        !(verifying && models.enabled)

    suspend fun useEdge(value: Boolean) {
        check(!enrolling && !verifying && !metrics.running)
        val lights = withContext(Dispatchers.IO) { DoorWatchFaceStore.additions(context, value) }
        metrics.stop()
        models.select(value)
        additions = lights
        acceptFramesFrom = SystemClock.elapsedRealtime()
        resetSample()
        changed.trySend(Unit)
    }

    fun useOriginal(value: Boolean) {
        if (verifying || enrolling || metrics.running) return
        originalOnly = value
        preferences.edit().putBoolean("originalOnly", value).apply()
        resetSample()
        changed.trySend(Unit)
    }

    fun beginEnrollment(light: FaceLighting? = null, edge: Boolean = false) {
        if (!permitted || verifying || metrics.running || enrolling) return
        if (edge) {
            if (!registered || light != null || models.installed == null || models.registered) return
        } else if (registered != (light != null)) return
        metrics.stop()
        resetSample()
        registeringEdge = edge
        targetLight = light
        enrolling = true
        changed.trySend(Unit)
    }

    fun cancelEnrollment() {
        enrolling = false
        registeringEdge = false
        targetLight = null
        resetSample()
    }

    fun startVerification() {
        if (!registered || !permitted || enrolling || client == null || verifying || metrics.running) return
        val check = DoorWatchVerification(SystemClock.elapsedRealtime())
        if (models.enabled) resetSample()
        verificationPassed = false
        verificationPrompt = check.prompt
        verification = check
    }

    fun cancelVerification() {
        verification = null
        verificationPassed = false
        verificationPrompt = ""
        if (!monitoring || models.enabled) resetSample()
    }

    suspend fun expireVerification() {
        val current = verification ?: return
        delay(DoorWatchVerification.TIMEOUT_MS)
        if (verification === current) cancelVerification()
    }

    suspend fun load() {
        try {
            registered = withContext(Dispatchers.IO) { DoorWatchFaceStore.registered(context) }
            if (registered) {
                models.load()
                additions = withContext(Dispatchers.IO) { DoorWatchFaceStore.additions(context, models.enabled) }
            }
            client = withContext(Dispatchers.IO) { secret.read()?.let(DoorWatchClient::parse) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            problem = "기기에 저장된 연결 정보를 읽을 수 없어요."
        }
        ready = true
    }

    suspend fun pair(code: String) {
        val candidate = DoorWatchClient.parse(code)
        val first = withContext(Dispatchers.IO) {
            val state = candidate.poll(null, registered)
            secret.save(code.trim())
            state
        }
        problem = null
        cancelVerification()
        status = first
        client = candidate
    }

    suspend fun unpair() {
        check(!registered)
        cancelVerification()
        withContext(Dispatchers.IO) { secret.clear() }
        client = null
        disconnected()
    }

    suspend fun deleteFace() {
        check(!enrolling)
        metrics.stop()
        cancelVerification()
        models.remove()
        withContext(Dispatchers.IO) { DoorWatchFaceStore.delete(context, false) }
        registered = false
        additions = emptySet()
        useOriginal(false)
    }

    fun enrolled() {
        targetLight?.let { additions = additions + it }
        if (registeringEdge) models.enrolled() else registered = true
        cancelEnrollment()
    }

    fun sample(frame: FaceObservation) {
        if (frame.capturedAt < acceptFramesFrom) return
        // A delayed result from an optional model must never unlock management
        // or be accepted after a measurement switches back to the live engine.
        if (frame.selected != null && frame.packId != capturePack(metrics.running)?.space?.packId) return
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - frame.capturedAt
        val fresh = elapsed in 0L..DoorWatchPresence.EXPIRES_MS
        val selected = frame.selected.takeIf { fresh }
        val original = frame.baseline.takeIf { fresh }
        val enhanced = consensus.observe(selected, frame.capturedAt, frame.light)
        val inTrial = metrics.running
        if (inTrial) {
            val reference = if (models.registered) frame.benchmark else original
            val comparable = frame.luma.isFinite() && (!models.registered || frame.referenceFace)
            metrics.record(reference, enhanced, elapsed, now, comparable, frame.activeMs)
        }
        // A first positive still needs confirmation. It is not an absence.
        val present = if (originalOnly) original else enhanced.takeUnless { selected == true && it != true }
        val updated = observations.sample(present.takeUnless { inTrial }, frame.capturedAt, now)
        verification?.let { check ->
            // The gesture requires six new owner matches. Never use historic votes.
            check.sample(if (originalOnly) original else selected, frame.turn, frame.capturedAt)
            verificationPassed = check.passed
            verificationPrompt = check.prompt
        }
        if (updated && monitoring) changed.trySend(Unit)
        profileLabel = when {
            !fresh || !frame.luma.isFinite() -> ""
            enrolling -> "얼굴 밝기 ${frame.luma.toInt()}"
            originalOnly && !inTrial -> "기본 등록만 사용"
            frame.light == FaceLighting.DAY -> "주간 프로필"
            frame.light == FaceLighting.NIGHT -> "야간 프로필"
            else -> "기본 프로필"
        }
        feedback = when {
            !fresh -> "카메라 응답 지연 · 경계 상태 유지 중"
            originalOnly && original == true -> "등록된 얼굴 확인"
            originalOnly && original == false && frame.luma.isFinite() -> "본인 확인 중"
            !verifying && selected == true && !originalOnly && enhanced == false -> "얼굴 재확인 중"
            else -> frame.message
        }
    }

    fun resetSample() {
        observations.reset()
        consensus.reset()
        profileLabel = ""
        remainingSeconds = null
        feedback = ""
    }

    fun disconnected(message: String? = null) {
        if (message == null) toast = null
        else if (problem == null) toast = "Code Black · 서버 연결 확인 필요"
        status = null
        problem = message
        resetSample()
    }

    suspend fun report(active: DoorWatchClient) = requests.withLock {
        if (active !== client) return@withLock
        val now = SystemClock.elapsedRealtime()
        val present = observations.current(now).takeIf { monitoring && !metrics.running }
        val enrolled = registered
        val next = withContext(Dispatchers.IO) { active.poll(present, enrolled) }
        if (active === client) {
            accept(next)
            remainingSeconds = observations.acknowledge(
                monitoring && !metrics.running && next.armed && next.presence == false, SystemClock.elapsedRealtime()
            )
        }
    }

    suspend fun awaitReport() {
        if (problem != null) delay(3_000L)
        else withTimeoutOrNull(observations.nextPoll(SystemClock.elapsedRealtime())) { changed.receive() }
    }

    suspend fun setMode(mode: String) = requests.withLock {
        val active = checkNotNull(client)
        val next = withContext(Dispatchers.IO) { active.setMode(mode) }
        if (active === client) accept(next)
    }

    private fun accept(next: DoorWatchStatus) {
        val message = next.notice(status, code)
        if (message != null || next.code != code || status?.modeEvent != next.modeEvent) toast = message
        if (next.mode != status?.mode || (next.mode != "auto" && !enrolling && !verifying)) resetSample()
        status = next
        problem = null
    }
}

// Attached to the launcher, independent of which tab is visible. A lost
// connection, revoked permission or stale camera frame is unknown, never "away".
@Composable
internal fun rememberDoorWatch(): DoorWatch {
    val context = LocalContext.current.applicationContext
    val watch = remember(context) { DoorWatch(context) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val trial by watch.metrics.trial.collectAsState()
    LaunchedEffect(watch) { watch.load() }
    LaunchedEffect(foreground) {
        watch.permitted = foreground && context.hasDoorWatchCamera()
        if (!foreground) {
            watch.metrics.stop()
            watch.cancelVerification()
            watch.resetSample()
        }
    }
    LaunchedEffect(watch.verifying) {
        if (watch.verifying) watch.expireVerification()
    }
    val client = watch.client
    LaunchedEffect(client, foreground) {
        if (client == null) return@LaunchedEffect
        if (!foreground) {
            watch.disconnected()
            return@LaunchedEffect
        }
        while (isActive) {
            try {
                watch.report(client)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (client !== watch.client) break
                watch.disconnected(doorWatchError(e))
            }
            watch.awaitReport()
        }
    }
    DoorWatchFaceCapture(
        enabled = foreground && watch.permitted && (watch.enrolling || watch.monitoring || watch.verifying),
        enrolling = watch.enrolling,
        addition = watch.targetLight,
        pack = watch.capturePack(trial?.running == true),
        comparing = trial?.running == true,
        onSample = watch::sample,
        onEnrolled = watch::enrolled
    )
    return watch
}
