package com.discover.embypatcher

import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Download, patch, sign and hand over to the Android installer. Shared by the button and the scheduled update. */
object PatchPipeline {
    private const val OPTIONS_FILE = "assets/www/modules/discover-options.js"

    /** Only one run at a time (button and scheduled update share the cache files). */
    val busy = AtomicBoolean(false)

    interface Listener {
        fun log(message: String)
        /** [percent] 0..100, or -1 when the step has no measurable progress. */
        fun progress(percent: Int, message: String)
        /** The APK is about to be given to Android; from here the installer reports the result. */
        fun handOff()
    }

    enum class Outcome { UP_TO_DATE, INSTALL_STARTED }

    fun adminMenu(ctx: Context) = ctx.getSharedPreferences("emby", Context.MODE_PRIVATE).getBoolean("admin_menu", true)

    fun run(ctx: Context, force: Boolean, l: Listener): Outcome {
        val prefs = ctx.getSharedPreferences("emby", Context.MODE_PRIVATE)
        val name = Updater.apkName()
        l.log("Download channel: latest official beta; variant: $name")
        val myVersion = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
        val menuOn = adminMenu(ctx)
        val sha = Updater.latestId(name); val marker = sha?.let { "$it#$myVersion#beta#menu=${if (menuOn) "1" else "0"}" }
        val patchedInstalled = EmbyApp.state(ctx).kind == EmbyApp.Kind.PATCHED
        if (marker == null) l.log("Could not check the version (${Updater.lastError ?: "unknown reason"}), downloading anyway.")
        else if (!force && patchedInstalled && marker == prefs.getString("sha", null)) { l.log("You already have the latest version. Use 'Rebuild (force)' to reinstall anyway."); return Outcome.UP_TO_DATE }
        l.log("Server menu in the app: " + if (menuOn) "on" else "off")
        val orig = File(ctx.cacheDir, "orig.apk"); val patched = File(ctx.cacheDir, "patched.apk"); val signed = File(ctx.cacheDir, "signed.apk")
        listOf(orig, patched, signed).forEach { it.delete() }
        l.progress(0, ctx.getString(R.string.step_downloading, 0))
        l.log("Downloading…")
        Updater.download(Updater.downloadUrl(name), orig) { percent -> l.progress(percent, ctx.getString(R.string.step_downloading, percent)) }
        l.log("Download complete: ${orig.length() / 1024 / 1024} MB")
        l.progress(-1, ctx.getString(R.string.step_verifying))
        l.log("Verifying download: reading APK structure and version…")
        val info = ctx.packageManager.getPackageArchiveInfo(orig.path, 0) ?: error("Downloaded file is not a valid APK")
        l.log("Emby-versie: ${info.versionName}"); logDiagnostics(ctx, orig, l)
        l.progress(-1, ctx.getString(R.string.step_patching))
        l.log("Patching…")
        val files = LinkedHashMap(PatchSource.collect(ctx))
        val options = "window.__discoverAdminMenu = ${menuOn};\n"
        files[OPTIONS_FILE] = { options.byteInputStream(Charsets.UTF_8) }
        val snippet = "<script src=\"modules/discover-options.js\"></script>\n" + PatchSource.snippet(ctx)
        Patcher.patch(orig, patched, files, snippet) { l.log(it) }
        l.progress(-1, ctx.getString(R.string.step_signing))
        l.log("Patching complete. Signing APK…")
        Signer.sign(ctx, patched, signed, info.applicationInfo?.minSdkVersion ?: 21)
        l.progress(-1, ctx.getString(R.string.step_preparing_install))
        l.log("Signing complete. Preparing installation…")
        val bad = Patcher.misaligned(signed)
        if (bad.isEmpty()) l.log("Alignment after signing: OK") else { l.log("Alignment after signing FAILED (${bad.size}):"); bad.take(6).forEach { l.log("  $it") } }
        orig.delete(); patched.delete()
        if (marker != null) {
            // Promoted to the installed values by InstallReceiver once Android reports success.
            prefs.edit().putString("pending_sha", marker)
                .putString("pending_commit_date", Updater.recentCommits(name).firstOrNull()?.date)
                .apply()
        }
        l.progress(-1, ctx.getString(R.string.step_installing))
        l.handOff()
        l.log("Sending install session to Android. The Android install confirmation may appear…")
        Installer.install(ctx, signed)
        return Outcome.INSTALL_STARTED
    }

    private fun logDiagnostics(ctx: Context, apk: File, l: Listener) {
        l.log("Device ABIs: ${Build.SUPPORTED_ABIS.joinToString()}"); l.log("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        val abis = try { java.util.zip.ZipFile(apk).use { zf -> zf.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.split('/')[1] }.toSortedSet() } } catch (e: Exception) { emptySet<String>() }
        l.log("ABIs in the Emby APK: ${abis.joinToString().ifEmpty { "none" }}")
        val freeMb = ctx.cacheDir.usableSpace / 1024 / 1024; val needMb = apk.length() * 3 / 1024 / 1024
        l.log("Free storage: $freeMb MB (needed, rough estimate: $needMb MB)")
        if (freeMb < needMb) l.log("WARNING: low storage; installation may fail with 'Failed to extract native libs'.")
    }
}
