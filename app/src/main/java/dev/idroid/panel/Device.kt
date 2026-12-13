// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.hardware.display.DisplayManager
import android.text.SpannableStringBuilder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Supported guest device targets.
 * All four devices from upstream iDroid are preserved in iDroid Air:
 * iPhone 14, iPad mini (6th gen), MacBook Air (M1), and Apple Watch Series 9.
 */
enum class Device(
    val model: String,
    val displayName: String,
    val kind: String,
    val system: String,
    val version: String,
    val build: String,
    private val subdirectory: String?,
    val ipswUrl: String,
    val ipswSize: Long,
    val members: Array<String>,
    val sizes: LongArray,
    val installWeights: LongArray,
    val storageNeeded: Long,
    val aspect: Float,
    val panelWidth: Int
) {
    PHONE(
        model = "iPhone14,7",
        displayName = "iPhone 14",
        kind = "iPhone",
        system = "iOS",
        version = "27.2.1",
        build = "24B156",
        subdirectory = null,
        ipswUrl = "https://updates.cdn-apple.com/2026FallFCS/c88fcdd7-5c0b-4f57-81f3-42fc081327fc/iPhone14,7_27.2.1_24B156_Restore.ipsw",
        ipswSize = 11435790353L,
        members = arrayOf("Firmware/all_flash/DeviceTree.d27ap.im4p", "141-09773-235.dmg.aea", "141-10327-223.dmg.aea"),
        sizes = longArrayOf(51588L, 2415919104L, 8388608000L),
        installWeights = longArrayOf(14_487_942_246L, 6_388_701_698L, 10_000_000L, 10_000_000L, 300_000_000L),
        storageNeeded = 50_000_000_000L,
        aspect = 1170f / 2532f,
        panelWidth = 1170
    ),
    WATCH(
        model = "Watch7,1",
        displayName = "Apple Watch Series 9",
        kind = "Apple Watch",
        system = "watchOS",
        version = "27.2",
        build = "24S118",
        subdirectory = "watch",
        ipswUrl = "https://updates.cdn-apple.com/2026FallFCS/fullrestores/142-48899/8300757E-0764-4393-ACB8-F3B486BF7D19/Watch7,1_27.2_24S118_Restore.ipsw",
        ipswSize = 5578255034L,
        members = arrayOf("Firmware/all_flash/DeviceTree.n207sap.im4p", "141-08453-168.dmg.aea"),
        sizes = longArrayOf(39628L, 5033164800L),
        installWeights = longArrayOf(11_201_016_522L, 0L, 10_000_000L, 10_000_000L, 300_000_000L),
        storageNeeded = 24_000_000_000L,
        aspect = 352f / 430f,
        panelWidth = 352
    ),
    PAD(
        model = "iPad14,1",
        displayName = "iPad mini (6th generation)",
        kind = "iPad",
        system = "iPadOS",
        version = "27.2.1",
        build = "24B156",
        subdirectory = "pad",
        ipswUrl = "https://updates.cdn-apple.com/2026FallFCS/3817acb0-03ca-45b0-9e74-e37622c5d7a6/iPad_Fall_2021_27.2.1_24B156_Restore.ipsw",
        ipswSize = 11076975641L,
        members = arrayOf("Firmware/all_flash/DeviceTree.j310ap.im4p", "141-09336-234.dmg.aea", "141-10472-224.dmg.aea"),
        sizes = longArrayOf(40094L, 2415919104L, 8053063680L),
        installWeights = longArrayOf(14_487_942_246L, 6_388_701_698L, 10_000_000L, 10_000_000L, 300_000_000L),
        storageNeeded = 50_000_000_000L,
        aspect = 1488f / 2266f,
        panelWidth = 1488
    ),
    MAC(
        model = "MacBookAir10,1",
        displayName = "MacBook Air",
        kind = "Mac",
        system = "macOS",
        version = "27.2.1",
        build = "26B131",
        subdirectory = "mac",
        ipswUrl = "https://updates.cdn-apple.com/2026FallFCS/c202a724-db7e-4d56-917b-110aa0226507/UniversalMac_27.2.1_26B131_Restore.ipsw",
        ipswSize = 25595954706L,
        members = arrayOf(
            "Firmware/all_flash/DeviceTree.j313ap.im4p",
            "141-12233-179.dmg",
            "141-12293-176.dmg.aea",
            "141-12228-174.dmg.aea"
        ),
        sizes = longArrayOf(43125L, 32865328L, 2415919104L, 11274289152L),
        installWeights = longArrayOf(18_000_000_000L, 6_440_000_000L, 10_000_000L, 10_000_000L, 300_000_000L),
        storageNeeded = 65_000_000_000L,
        aspect = 16f / 9f,
        panelWidth = 1920
    );

    fun downloadTotal(): Long = sizes.sum()

    fun ios(): Boolean = this == PHONE || this == PAD

    fun deviceTree(): String = members[0].substringAfterLast('/')

    fun home(c: Context): File {
        if (subdirectory == null) return c.filesDir
        val d = File(c.filesDir, subdirectory)
        d.mkdirs()
        return d
    }

    fun homeIfExists(c: Context): File? {
        val d = if (subdirectory == null) c.filesDir else File(c.filesDir, subdirectory)
        return if (d.exists()) d else null
    }

    fun installed(c: Context): Boolean {
        val homeDir = if (subdirectory == null) c.filesDir else File(c.filesDir, subdirectory)
        return File(homeDir, "root/sbin/launchd").exists()
    }

    fun words(text: CharSequence?): CharSequence {
        if (this == PHONE || text == null) return text ?: ""
        val b = SpannableStringBuilder(text)
        val swaps = arrayOf(
            arrayOf(PHONE.displayName, displayName),
            arrayOf(PHONE.kind, kind),
            arrayOf(PHONE.system, system)
        )
        for (swap in swaps) {
            var at = 0
            while (true) {
                val found = b.toString().indexOf(swap[0], at)
                if (found < 0) break
                b.replace(found, found + swap[0].length, swap[1])
                at = found + swap[1].length
            }
        }
        return b
    }

    companion object {
        @Volatile
        private var currentDevice: Device? = null

        fun listed(): Array<Device> = arrayOf(PHONE, PAD, MAC, WATCH)

        fun macPanelGeometry(c: Context): IntArray {
            val dm = DisplayMetrics()
            val dman = c.getSystemService(DisplayManager::class.java)
            var disp: Display? = MacExternalDisplay.pickDisplay(c)
            if (disp == null && dman != null) disp = dman.getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION")
            if (disp != null) disp.getRealMetrics(dm)
            else dm.setTo(c.resources.displayMetrics)

            var w = maxOf(dm.widthPixels, dm.heightPixels)
            var h = minOf(dm.widthPixels, dm.heightPixels)
            if (w < 1280 || h < 720) {
                w = 1920
                h = 1080
            }
            val air = AirProfile.current(c)
            val maxW = if (air.activeTier == RamTier.ULTRA_LOW_2GB) 1440 else if (air.activeTier == RamTier.LOW_4GB) 1920 else 2560
            if (w > maxW) {
                h = Math.round(h * (maxW.toFloat() / w))
                w = maxW
            }
            w = w and 1.inv()
            h = h and 1.inv()
            val ppi = if (dm.densityDpi in 120..1000) dm.densityDpi else 416
            return intArrayOf(w, h, ppi)
        }

        private fun choice(c: Context): File = File(c.filesDir, "device")

        @JvmStatic
        fun current(c: Context): Device {
            currentDevice?.let { return it }
            var d = PHONE
            try {
                val name = String(Files.readAllBytes(choice(c).toPath()), StandardCharsets.UTF_8).trim()
                entries.firstOrNull { it.model == name }?.let { d = it }
            } catch (_: IOException) {
            }
            currentDevice = d
            return d
        }

        @JvmStatic
        fun select(c: Context, d: Device) {
            try {
                if (d == PHONE) Files.deleteIfExists(choice(c).toPath())
                else Files.write(choice(c).toPath(), d.model.toByteArray(StandardCharsets.UTF_8))
            } catch (e: IOException) {
                Log.w("iDroid", "cannot keep the choice of device", e)
                return
            }
            currentDevice = d
        }
    }
}
