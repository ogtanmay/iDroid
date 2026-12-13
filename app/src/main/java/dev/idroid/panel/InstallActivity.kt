// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import java.util.Locale

/**
 * Handles IPA files shared to iDroid Air (ACTION_VIEW, ACTION_SEND, ACTION_SEND_MULTIPLE)
 * or selected via the modern SAF picker, validating and forwarding read grants to MainActivity.
 */
class InstallActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show()
            return
        }
        if (!Device.current(this).ios()) {
            Toast.makeText(this, R.string.ipa_phone_only, Toast.LENGTH_LONG).show()
            return
        }
        var clip: ClipData? = null
        for (u in extractFiles(intent)) {
            val name = Installer.displayName(this, u)
            if (name != null && !name.lowercase(Locale.ROOT).endsWith(".ipa")) {
                Toast.makeText(this, getString(R.string.ipa_not_ipa, name), Toast.LENGTH_LONG).show()
                continue
            }
            if (clip == null) clip = ClipData.newRawUri(null, u)
            else clip.addItem(ClipData.Item(u))
        }
        if (clip == null) return

        val forward = Intent(this, MainActivity::class.java)
            .setAction(Installer.ACTION)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            .apply { clipData = clip }
        try {
            startActivity(forward)
        } catch (_: SecurityException) {
            Toast.makeText(
                this,
                getString(R.string.ipa_read_failed, clip.getItemAt(0).uri.toString()),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun extractFiles(intent: Intent?): List<Uri> {
        val out = ArrayList<Uri>()
        when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data?.let { out += it }
            Intent.ACTION_SEND -> {
                val u: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (u != null) out += u
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) out.addAll(list)
            }
        }
        return out
    }

    companion object {
        fun launchSelected(source: Context, uris: List<Uri>) {
            val selected = uris.filter { it.scheme == "content" }.distinct()
            if (selected.isEmpty()) {
                Toast.makeText(source, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show()
                return
            }
            val grants = ClipData.newRawUri(null, selected[0])
            for (i in 1 until selected.size) grants.addItem(ClipData.Item(selected[i]))
            val open = Intent(source, InstallActivity::class.java)
                .setAction(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(selected))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply {
                    clipData = grants
                    if (source !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            try {
                source.startActivity(open)
            } catch (_: SecurityException) {
                Toast.makeText(source, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show()
            }
        }
    }
}
