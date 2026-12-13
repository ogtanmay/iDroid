// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Hardware status and cleanup-ownership state machine for TorchLink.
 */
class TorchLinkState {
    private var hardwareKnown = false
    private var hasFlash = false
    private var maxStrength = 0
    var isAvailable = false
        private set
    var isOn = false
        private set
    var strength = 0
        private set
    var isOwnedOn = false
        private set
    private var plannedOn = false
    private var pendingOff = false
    private var pendingLocalOffs = 0
    private var ownershipEpoch = 0L
    private var settledEpoch = 0L

    fun configureHardware(hasFlash: Boolean, maxStrength: Int) {
        this.hardwareKnown = true
        this.hasFlash = hasFlash
        this.maxStrength = if (hasFlash) maxOf(1, maxStrength) else 0
        isAvailable = hasFlash
        isOn = false
        strength = 0
        isOwnedOn = false
        plannedOn = false
        pendingOff = false
        pendingLocalOffs = 0
        ownershipEpoch = 0
        settledEpoch = 0
    }

    fun onLocalOnSucceeded(targetStrength: Int): Long {
        isAvailable = true
        isOn = true
        strength = targetStrength
        plannedOn = true
        isOwnedOn = true
        pendingOff = false
        return ++ownershipEpoch
    }

    fun beginLocalOff(hasCallbackHandler: Boolean): Boolean {
        isOwnedOn = false
        pendingOff = false
        val expectOffCb = hasCallbackHandler && (plannedOn || (isOn && pendingLocalOffs == 0))
        if (expectOffCb) pendingLocalOffs++
        plannedOn = false
        ownershipEpoch++
        return expectOffCb
    }

    fun finishLocalOff() {
        isOn = false
        strength = 0
    }

    fun beginReleaseIfOwned(hasCallbackHandler: Boolean, hasHardware: Boolean): Int {
        val shouldTurnOff = isOwnedOn && hasHardware
        isOwnedOn = false
        pendingOff = false
        if (!shouldTurnOff) return RELEASE_NOOP
        val expectOffCb = hasCallbackHandler && (plannedOn || (isOn && pendingLocalOffs == 0))
        if (expectOffCb) pendingLocalOffs++
        plannedOn = false
        ownershipEpoch++
        return if (expectOffCb) RELEASE_OFF_EXPECT_CB else RELEASE_OFF_NO_CB
    }

    fun finishReleaseOff() {
        isOn = false
        strength = 0
    }

    fun failReleaseOff(rollbackOffCb: Boolean) {
        if (rollbackOffCb && pendingLocalOffs > 0) pendingLocalOffs--
    }

    fun failLocalOp(cameraUnavailable: Boolean, rollbackOffCb: Boolean) {
        if (cameraUnavailable) isAvailable = false
        isOn = false
        strength = 0
        isOwnedOn = false
        plannedOn = false
        pendingOff = false
        if (rollbackOffCb && pendingLocalOffs > 0) pendingLocalOffs--
        ownershipEpoch++
    }

    fun onTorchModeUnavailable() {
        isAvailable = false
        isOn = false
        strength = 0
        if (isOwnedOn) {
            if (settledEpoch == ownershipEpoch) {
                isOwnedOn = false
                plannedOn = false
            } else {
                pendingOff = true
            }
        } else {
            plannedOn = false
        }
    }

    fun onTorchModeChanged(enabled: Boolean, curStrength: Int): Boolean {
        if (!enabled && pendingLocalOffs > 0 && plannedOn && isOn) {
            pendingLocalOffs--
            isAvailable = true
            return false
        }
        isAvailable = true
        isOn = enabled
        strength = if (enabled) curStrength else 0
        if (!enabled) {
            if (pendingLocalOffs > 0) {
                pendingLocalOffs--
            } else if (isOwnedOn) {
                if (settledEpoch == ownershipEpoch) {
                    isOwnedOn = false
                    plannedOn = false
                } else {
                    pendingOff = true
                }
            } else {
                plannedOn = false
            }
        } else if (isOwnedOn) {
            pendingOff = false
        }
        return true
    }

    fun onTorchStrengthLevelChanged(newStrengthLevel: Int) {
        val clamped = newStrengthLevel.coerceIn(0, maxStrength)
        isAvailable = true
        strength = clamped
        isOn = clamped > 0
        if (isOwnedOn) {
            if (isOn) {
                pendingOff = false
            } else if (settledEpoch == ownershipEpoch) {
                isOwnedOn = false
                plannedOn = false
            } else {
                pendingOff = true
            }
        } else if (!isOn) {
            plannedOn = false
        }
    }

    fun onOwnershipBarrier(epoch: Long) {
        if (epoch > settledEpoch) settledEpoch = epoch
        if (epoch == ownershipEpoch && isOwnedOn && pendingOff) {
            isOwnedOn = false
            plannedOn = false
            pendingOff = false
        }
    }

    fun encodeStatus(): ByteArray {
        val b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        var flags = 0
        if (hardwareKnown) flags = flags or FLAG_KNOWN
        if (hasFlash) flags = flags or FLAG_HAS_FLASH
        if (hasFlash && isAvailable) flags = flags or FLAG_AVAILABLE
        if (hasFlash && isOn) flags = flags or FLAG_ON
        val level = strengthToLevel(hasFlash && isOn, strength, maxStrength)
        b.putInt(STATUS_MAGIC)
        b.putInt(flags)
        b.putInt(if (hasFlash) maxStrength else 0)
        b.putFloat(level)
        return b.array()
    }

    companion object {
        const val STATUS_MAGIC = 0x53544449 // 'IDTS'
        const val FLAG_AVAILABLE = 1 shl 0
        const val FLAG_ON = 1 shl 1
        const val FLAG_HAS_FLASH = 1 shl 2
        const val FLAG_KNOWN = 1 shl 3

        const val RELEASE_NOOP = 0
        const val RELEASE_OFF_NO_CB = 1
        const val RELEASE_OFF_EXPECT_CB = 2

        fun levelToStrength(level: Float, maxStrength: Int): Int {
            if (maxStrength <= 1) return 1
            val clamped = level.coerceIn(0.0f, 1.0f)
            return (clamped * maxStrength).roundToInt().coerceIn(1, maxStrength)
        }

        fun strengthToLevel(on: Boolean, strength: Int, maxStrength: Int): Float {
            if (!on || maxStrength <= 0) return 0.0f
            if (maxStrength <= 1) return 1.0f
            val clamped = strength.coerceIn(1, maxStrength)
            return clamped.toFloat() / maxStrength.toFloat()
        }
    }
}
