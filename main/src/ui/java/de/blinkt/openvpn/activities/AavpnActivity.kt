/*
 * Y-VPN: one-code setup screen.
 * Based on OpenVPN for Android (c) Arne Schwabe, GNU GPL v2 with additional terms.
 * See doc/LICENSE.txt.
 *
 * The user types the short code from support. The app downloads
 * https://aavpn.xyz/CODE, imports it as the only profile, makes it the
 * default (always-on / boot) profile and connects.
 */
package de.blinkt.openvpn.activities

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import de.blinkt.openvpn.BuildConfig
import de.blinkt.openvpn.core.keepVPNAlive
import de.blinkt.openvpn.LaunchVPN
import de.blinkt.openvpn.R
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.IOpenVPNServiceInternal
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.Preferences
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VpnStatus
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class AavpnActivity : BaseActivity(), VpnStatus.StateListener {

    companion object {
        const val LINK_BASE = "https://aavpn.xyz/"
        const val PROFILE_NAME = "Y-VPN"
        private val CODE_PATTERN = Regex("^[A-Za-z0-9]{3,32}$")
        private const val MAX_CONFIG_BYTES = 64 * 1024
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var service: IOpenVPNServiceInternal? = null
    private var level: ConnectionStatus = ConnectionStatus.LEVEL_NOTCONNECTED

    private lateinit var setupGroup: View
    private lateinit var connectedGroup: View
    private lateinit var codeInput: EditText
    private lateinit var setupButton: Button
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var statusText: TextView
    private lateinit var statusLight: View
    private lateinit var toggleButton: Button

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = IOpenVPNServiceInternal.Stub.asInterface(binder)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.aavpn_main)

        setupGroup = findViewById(R.id.aavpn_setup_group)
        connectedGroup = findViewById(R.id.aavpn_profile_group)
        codeInput = findViewById(R.id.aavpn_code)
        setupButton = findViewById(R.id.aavpn_setup_button)
        progress = findViewById(R.id.aavpn_progress)
        message = findViewById(R.id.aavpn_message)
        statusText = findViewById(R.id.aavpn_status)
        statusLight = findViewById(R.id.aavpn_status_light)
        toggleButton = findViewById(R.id.aavpn_toggle)

        setupButton.setOnClickListener { startSetup() }
        codeInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP)
            ) {
                startSetup(); true
            } else false
        }
        toggleButton.setOnClickListener { toggle() }
        findViewById<Button>(R.id.aavpn_new_code).setOnClickListener { showSetup(getString(R.string.aavpn_new_code_hint)) }
        findViewById<Button>(R.id.aavpn_advanced).setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }

        // Auto-connect: reconnect after a reboot and keep the VPN up. Off = only connect when asked.
        val prefs = Preferences.getDefaultSharedPreferences(this)
        val autoSwitch = findViewById<SwitchCompat>(R.id.aavpn_autoconnect)
        autoSwitch.isChecked = prefs.getBoolean("restartvpnonboot", true)
        autoSwitch.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("restartvpnonboot", on).apply()
            if (!on) keepVPNAlive.unscheduleKeepVPNAliveJobService(this)
        }

        findViewById<TextView>(R.id.aavpn_version).text =
            getString(R.string.aavpn_version, BuildConfig.VERSION_NAME.substringBefore(" ("))

        if (ourProfile() == null) showSetup(null) else showProfile()
    }

    override fun onResume() {
        super.onResume()
        VpnStatus.addStateListener(this)
        val intent = Intent(this, OpenVPNService::class.java)
        intent.action = OpenVPNService.START_SERVICE
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onPause() {
        super.onPause()
        VpnStatus.removeStateListener(this)
        unbindService(connection)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun ourProfile(): VpnProfile? = ProfileManager.getAlwaysOnVPN(this)

    private fun showSetup(msg: String?) {
        setupGroup.visibility = View.VISIBLE
        connectedGroup.visibility = View.GONE
        progress.visibility = View.GONE
        setupButton.isEnabled = true
        message.text = msg ?: ""
        codeInput.requestFocus()
    }

    private fun showProfile() {
        setupGroup.visibility = View.GONE
        connectedGroup.visibility = View.VISIBLE
        updateUi()
        toggleButton.requestFocus()
    }

    private fun startSetup() {
        // Codes are case-insensitive; people may type the whole link.
        val raw = codeInput.text.toString().trim()
            .substringAfterLast('/')
            .replace(" ", "")
        if (!CODE_PATTERN.matches(raw)) {
            message.setText(R.string.aavpn_bad_code)
            return
        }
        setupButton.isEnabled = false
        progress.visibility = View.VISIBLE
        message.setText(R.string.aavpn_downloading)

        executor.execute {
            val result = runCatching { downloadAndImport(raw) }
            runOnUiThread {
                progress.visibility = View.GONE
                setupButton.isEnabled = true
                result.onSuccess { profile ->
                    codeInput.setText("")
                    showProfile()
                    connect(profile)
                }.onFailure { e ->
                    message.text = when (e) {
                        is CodeNotFound -> getString(R.string.aavpn_code_not_found)
                        is ConfigParser.ConfigParseError -> getString(R.string.aavpn_bad_profile)
                        else -> getString(R.string.aavpn_network_error)
                    }
                    VpnStatus.logException("Y-VPN setup", e)
                }
            }
        }
    }

    private class CodeNotFound : Exception()

    private fun downloadAndImport(code: String): VpnProfile {
        val conn = URL(LINK_BASE + code).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.instanceFollowRedirects = true
        try {
            val status = conn.responseCode
            if (status == 404 || status == 410 || status == 403) throw CodeNotFound()
            if (status != 200) throw java.io.IOException("HTTP $status")

            val bytes = conn.inputStream.use { it.readNBytesCompat(MAX_CONFIG_BYTES) }
            val text = String(bytes, Charsets.UTF_8)
            // linkdrop answers with the profile itself; anything else is not ours.
            if (!text.contains("<ca>") || !text.contains("remote ")) throw CodeNotFound()

            val cp = ConfigParser()
            cp.parseConfig(InputStreamReader(text.byteInputStream()))
            val profile = cp.convertProfile()
            profile.mName = PROFILE_NAME

            val pm = ProfileManager.getInstance(this)
            // Keep one profile only: replace whatever was set up before.
            for (old in pm.profiles.toList()) pm.removeProfile(this, old)
            pm.addProfile(profile)
            profile.addChangeLogEntry("Profile created via Y-VPN code")
            ProfileManager.saveProfile(this, profile)
            pm.saveProfileList(this)

            // Default profile: used by the quick tile and to reconnect after a reboot.
            Preferences.getDefaultSharedPreferences(this).edit()
                .putString("alwaysOnVpn", profile.uuidString)
                .putBoolean("restartvpnonboot",
                    Preferences.getDefaultSharedPreferences(this).getBoolean("restartvpnonboot", true))
                .apply()
            return profile
        } finally {
            conn.disconnect()
        }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) throw java.io.IOException("profile too large")
        }
        return out.toByteArray()
    }

    private fun connect(profile: VpnProfile) {
        val intent = Intent(this, LaunchVPN::class.java)
        intent.putExtra(LaunchVPN.EXTRA_KEY, profile.uuidString)
        intent.putExtra(LaunchVPN.EXTRA_HIDELOG, true)
        intent.putExtra(OpenVPNService.EXTRA_START_REASON, "Y-VPN screen")
        intent.action = Intent.ACTION_MAIN
        startActivity(intent)
    }

    private fun toggle() {
        if (isActive()) {
            // A manual disconnect stays disconnected until Connect is pressed (or the device
            // restarts with auto-connect on), so another VPN app can be used meanwhile.
            ProfileManager.setConnectedVpnProfileDisconnected(this)
            keepVPNAlive.unscheduleKeepVPNAliveJobService(this)
            try {
                service?.stopVPN(false)
            } catch (e: Exception) {
                VpnStatus.logException(e)
            }
            keepVPNAlive.unscheduleKeepVPNAliveJobService(this)
        } else {
            ourProfile()?.let { connect(it) } ?: showSetup(null)
        }
    }

    private fun isActive(): Boolean = level != ConnectionStatus.LEVEL_NOTCONNECTED &&
            level != ConnectionStatus.LEVEL_AUTH_FAILED

    private fun updateUi() {
        val text = when (level) {
            ConnectionStatus.LEVEL_CONNECTED -> getString(R.string.aavpn_state_connected)
            ConnectionStatus.LEVEL_NOTCONNECTED -> getString(R.string.aavpn_state_off)
            ConnectionStatus.LEVEL_AUTH_FAILED -> getString(R.string.aavpn_state_refused)
            else -> getString(R.string.aavpn_state_connecting)
        }
        statusText.text = text
        val colour = when (level) {
            ConnectionStatus.LEVEL_CONNECTED -> Color.rgb(0x2E, 0xB8, 0x4B)      // green
            ConnectionStatus.LEVEL_NOTCONNECTED,
            ConnectionStatus.LEVEL_AUTH_FAILED -> Color.rgb(0xD9, 0x30, 0x25)    // red
            else -> Color.rgb(0xF2, 0xA9, 0x00)                                  // amber
        }
        statusLight.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(colour)
            setStroke(6, Color.WHITE)
        }
        statusText.setTextColor(colour)
        toggleButton.setText(if (isActive()) R.string.aavpn_disconnect else R.string.aavpn_connect)
    }

    override fun updateState(
        state: String?, logmessage: String?, localizedResId: Int,
        level: ConnectionStatus, Intent: Intent?
    ) {
        this.level = level
        runOnUiThread { if (connectedGroup.visibility == View.VISIBLE) updateUi() }
    }

    override fun setConnectedVPN(uuid: String?) {}
}
