package dev.pocketvm.storage

import android.content.Context
import android.content.res.AssetManager
import dev.pocketvm.storage.VmStorageLayout
import java.io.File

/**
 * Ships QEMU's runtime data with the APK and unpacks it on first use.
 *
 * Right now that means the keymaps. They are not optional: VNC turns an RFB
 * keysym into a QEMU key code through `keymaps/en-us` under the `-L` data
 * dir, and if the file is missing QEMU prints "Could not read keymap file"
 * and typed characters are dropped. That failure looks exactly like "VNC
 * input is broken" (issue #4), so the data has to travel with the binary
 * and its extraction has to be verified, not assumed.
 */
object QemuAssets {

    private const val ASSET_ROOT = "qemu"
    private const val FIRMWARE_ROOT = "firmware"
    // v4: a marker change now re-extracts the bundle unconditionally. The v3
    // logic returned early whenever a plausible .fd was already on disk, so a
    // stale image could never be replaced without the user clearing app data by
    // hand — a real defect regardless of what the bundle holds.
    // (v4 was first cut to swap the bundled firmware for QEMU's own edk2, on the
    // belief that Ubuntu's build lacked an AHCI driver while QEMU's had it. That
    // came from misreading an x86 virtio-net option ROM message: NEITHER build
    // carries AHCI support. The bundled firmware is the same as v3.)
    // v6: ships edk2 2026.08 (plain) alongside the original 2024.02 image as a
    // fallback. Bumped from v5 so any install that already extracted the reverted
    // single-firmware bundle re-extracts BOTH images — otherwise the old marker
    // short-circuits and 2026.08 never reaches firmwareDir.
    // v7: adds the self-built edk2 2026.08 TPM2 image
    // (`QEMU_EFI-2026.08-TPM2-RELEASE.fd`) alongside the plain 2026.08 and the
    // 2024.02 fallback. Bumped from v6 so any install that already extracted
    // the v6 bundle re-extracts and picks up the TPM2 firmware — otherwise the
    // old marker short-circuits and the new image never reaches firmwareDir.
    // v8: bundles edk2 2026.11 (plain + self-built TPM2 image) replacing 2026.08.
    // Bumped so installs that already extracted v7 re-extract the new firmware.
    // v9: rebuilds the self-built edk2 2026.11 TPM2 image with the TPM MMIO
    // early-page-table mapping fix. Bumped so installs that already extracted
    // the broken v8 TPM2 firmware re-extract the fixed bundle.
    private const val MARKER = ".extracted-v9"

    /**
     * Independent marker for the `-L` data dir. v3 puts `efi-virtio.rom` at the
     * **root** of the data dir: QEMU's qemu_find_file() uses subdir "" for
     * QEMU_FILE_TYPE_BIOS, so `<data_dir>/pc-bios/...` is never searched.
     * v4 (issue #4): the completeness check also requires `keymaps/en-us`.
     * v3 only checked the ROM, so an extraction that missed the keymaps
     * subtree still wrote the marker and short-circuited every retry —
     * VNC typing then dropped characters forever, with no self-heal.
     * Bumping the marker forces one re-extraction on existing installs.
     */
    private const val SHARE_MARKER = ".extracted-qemu-v4"

    /** virt's pflash device is 64 MiB; anything far below that is a -bios image. */
    private const val MIN_PFLASH_BYTES = 32L * 1024 * 1024

    /** @return the directory to pass as `-L`, or null when nothing was packaged. */
    fun ensureSharedData(context: Context, layout: VmStorageLayout): File? {
        return try {
            val target = layout.qemuShareDir
            val marker = File(target, SHARE_MARKER)
            // The marker alone is not proof: a previous copy could have missed a
            // subtree (AssetManager.list() is not guaranteed to enumerate it) yet
            // still written the marker, which then short-circuits every retry.
            // Both sentinels must be present: the ROM decides whether the VM
            // starts with a NIC, the keymap decides whether VNC typing works.
            if (marker.isFile && File(target, ROM_SENTINEL).isFile &&
                File(target, KEYMAP_SENTINEL).isFile
            ) {
                return target
            }

            if (!hasAssets(context.assets, ASSET_ROOT)) return null
            target.mkdirs()
            copyTree(context.assets, ASSET_ROOT, target)
            // Copy both sentinels by exact path too: they must not depend on
            // directory listing enumerating their subtrees.
            for (sentinel in listOf(ROM_SENTINEL, KEYMAP_SENTINEL)) {
                if (!File(target, sentinel).isFile) {
                    copyFileAsset(context.assets, "$ASSET_ROOT/$sentinel", File(target, sentinel))
                }
            }
            if (File(target, ROM_SENTINEL).isFile && File(target, KEYMAP_SENTINEL).isFile) {
                marker.writeText("ok")
            }
            target
        } catch (t: Throwable) {
            null
        }
    }

    /** ROM that virtio-net-pci hardcodes; one sentinel for a complete -L tree. */
    private const val ROM_SENTINEL = "efi-virtio.rom"

    /**
     * Keymap QEMU loads for VNC keysym translation (default layout, no `-k`
     * is passed); the other sentinel. Missing it drops typed characters.
     */
    private const val KEYMAP_SENTINEL = "keymaps/en-us"

    // ---- ChefKiss Inferno 的 `-L` 数据与开机画面 ----
    // iOS 机型的显示管线在初始化时会读一张开机图（缺失就直接 abort），并且 VNC
    // 需要 keymaps。两者只能放在可写目录里，因为 nativeLibraryDir 是只读的、
    // 而且 AGP 只会把 lib*.so 解压出来。

    private const val IOS_ROOT = "qemu-ios"
    private const val IOS_MARKER = ".extracted-ios-v1"

    /** 开机图在 [ensureIosShare] 返回目录下的相对路径。 */
    const val IOS_SPLASH = "icons/hicolor/512x512/apps/CKQEMUBootSplash@2x.png"

    fun ensureIosShare(context: Context, layout: VmStorageLayout): File? {
        return try {
            val target = File(layout.root, "qemu/share-ios")
            val marker = File(target, IOS_MARKER)
            if (marker.isFile && File(target, "keymaps/en-us").isFile &&
                File(target, IOS_SPLASH).isFile
            ) {
                return target
            }
            if (!hasAssets(context.assets, IOS_ROOT)) return null
            target.mkdirs()
            copyTree(context.assets, IOS_ROOT, target)
            if (File(target, IOS_SPLASH).isFile) marker.writeText("ok")
            target.takeIf { File(it, IOS_SPLASH).isFile }
        } catch (t: Throwable) {
            null
        }
    }

    private fun copyFileAsset(assets: AssetManager, assetPath: String, out: File) {
        out.parentFile?.mkdirs()
        assets.open(assetPath).use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
    }

    /**
     * The 64 MiB edk2 pflash image(s) ship inside the APK so the first launch can
     * actually boot instead of stopping at FIRMWARE_MISSING. A user-supplied
     * firmware in the same directory stays selectable alongside them.
     */
    fun ensureFirmware(context: Context, layout: VmStorageLayout): File? {
        return try {
            val target = layout.firmwareDir
            val marker = File(target, MARKER)
            if (marker.isFile && hasPlausibleFirmware(target)) return target

            // A missing marker means "first run, or the bundle changed", so the
            // bundled image is written out even when a plausible one is already
            // on disk — otherwise a stale bundle keeps winning forever. Stale
            // *small* images (the old 2 MiB -bios file) shadow the bundle and are
            // dropped; a firmware the user imported under a different name is
            // left alone and stays selectable.
            target.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".fd", ignoreCase = true) }
                ?.filter { !it.name.contains("vars", ignoreCase = true) }
                ?.filter { it.length() < MIN_PFLASH_BYTES }
                ?.forEach { it.delete() }

            if (!hasAssets(context.assets, FIRMWARE_ROOT)) {
                // Nothing packaged to extract: whatever is on disk is all there is.
                if (hasPlausibleFirmware(target)) {
                    marker.parentFile?.mkdirs()
                    marker.writeText("ok")
                    return target
                }
                return null
            }
            target.mkdirs()
            copyTree(context.assets, FIRMWARE_ROOT, target)
            marker.parentFile?.mkdirs()
            marker.writeText("ok")
            target
        } catch (t: Throwable) {
            null
        }
    }

    private fun hasPlausibleFirmware(dir: File): Boolean = dir.listFiles()?.any {
        it.isFile && it.name.endsWith(".fd", ignoreCase = true) &&
            !it.name.contains("vars", ignoreCase = true) &&
            it.length() >= MIN_PFLASH_BYTES
    } == true

    private fun hasAssets(assets: AssetManager, path: String): Boolean =
        runCatching { assets.list(path)?.isNotEmpty() == true }.getOrDefault(false)

    private fun copyTree(assets: AssetManager, assetPath: String, target: File) {
        val children = assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            // Leaf: `list` returns an empty array for a file too.
            target.parentFile?.mkdirs()
            // The 64 MiB pflash image ships gzipped (~1.2 MB) to keep the repo
            // and APK sane; it is expanded to its real name on first run.
            val gzipped = target.name.endsWith(".gz")
            val outFile = if (gzipped) {
                File(target.parentFile, target.name.removeSuffix(".gz"))
            } else {
                target
            }
            assets.open(assetPath).use { raw ->
                val input = if (gzipped) java.util.zip.GZIPInputStream(raw) else raw
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        for (child in children) {
            copyTree(assets, "$assetPath/$child", File(target, child))
        }
    }
}
