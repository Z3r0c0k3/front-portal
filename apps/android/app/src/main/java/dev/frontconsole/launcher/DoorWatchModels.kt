package dev.frontconsole.launcher

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Model selection is local to this console. SFace stays the management credential. */
internal class DoorWatchModels(private val context: Context) {
    private val root get() = context.noBackupFilesDir
    private val settings = context.getSharedPreferences("doorwatch-settings", Context.MODE_PRIVATE)
    var installed by mutableStateOf<DoorWatchModelPack?>(null)
        private set
    var pending by mutableStateOf<DoorWatchModelPack?>(null)
        private set
    var corrupt by mutableStateOf(false)
        private set
    var registered by mutableStateOf(false)
        private set
    var enabled by mutableStateOf(false)
        private set
    val active get() = if (enabled) installed else null
    val title get() = active?.title ?: "YuNet + SFace"

    suspend fun load() {
        try {
            val (pack, hasFace) = withContext(Dispatchers.IO) {
                DoorWatchModelPack.discard(root)
                val item = DoorWatchModelPack.load(root)
                val saved = DoorWatchFaceStore.registered(context, true)
                if (saved) DoorWatchFaceStore.load(context, checkNotNull(item))
                item to saved
            }
            installed = pack
            registered = hasFace
            enabled = hasFace && settings.getString("pack", null) == pack?.space?.packId
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            corrupt = true
            select(false)
        }
    }

    // Stage untrusted files without calling the native runtime. No persistent URI permissions.
    suspend fun stage(uri: Uri?) {
        check(installed == null && !corrupt)
        pending = null
        pending = withContext(Dispatchers.IO) {
            val stream = if (uri == null) {
                File(checkNotNull(context.getExternalFilesDir(null)), "DoorWatch.dwmodel").inputStream()
            } else {
                require(uri.scheme == "content")
                checkNotNull(context.contentResolver.openInputStream(uri))
            }
            stream.use { DoorWatchModelPack.stage(root, it) }
        }
    }

    suspend fun discard() {
        pending = null
        withContext(Dispatchers.IO) { DoorWatchModelPack.discard(root) }
    }

    suspend fun install(authorized: () -> Boolean) {
        val candidate = checkNotNull(pending)
        check(authorized() && installed == null)
        checkFacePack(candidate)
        check(authorized() && pending === candidate)
        installed = withContext(Dispatchers.IO) { DoorWatchModelPack.install(root, candidate) }
        pending = null
    }

    fun enrolled() { registered = true }

    fun select(value: Boolean) {
        if (value) check(registered && installed != null && !corrupt)
        enabled = value
        settings.edit().putString("pack", active?.space?.packId).apply()
    }

    suspend fun remove() {
        select(false)
        forgetFacePack()
        withContext(Dispatchers.IO) {
            DoorWatchFaceStore.delete(context, true)
            check(DoorWatchModelPack.uninstall(root))
            DoorWatchModelPack.discard(root)
        }
        installed = null
        pending = null
        registered = false
        corrupt = false
    }
}
