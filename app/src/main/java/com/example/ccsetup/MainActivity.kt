package com.example.ccsetup

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Bundle
import android.os.PatternMatcher
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var cm: ConnectivityManager
    private var network: Network? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var client: CastSetupClient? = null
    private var publicKey: String? = null
    private var networks: List<WifiNet> = emptyList()

    private lateinit var root: LinearLayout
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var ssidPrefix: EditText
    private lateinit var nameEdit: EditText
    private lateinit var statsBox: CheckBox
    private lateinit var netSpinner: Spinner
    private lateinit var manualSsid: EditText
    private lateinit var securitySpinner: Spinner
    private lateinit var passEdit: EditText
    private lateinit var rawMethod: Spinner
    private lateinit var rawPath: EditText
    private lateinit var rawBody: EditText

    // wpa_auth / wpa_cipher values used by the Cast setup API
    private val securityOptions = listOf(
        Triple("WPA2-PSK (most home Wi-Fi)", 7, 4),
        Triple("WPA-PSK (TKIP)", 5, 3),
        Triple("Open (no password)", 1, 1)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cm = getSystemService(ConnectivityManager::class.java)
        buildUi()
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
        }
        log("1. Factory-reset the Chromecast (hold its button ~25 s) and wait for the setup screen on the TV.")
        log("2. Tap 'Join Chromecast hotspot', or join its 'ChromecastXXXX' Wi-Fi in Android settings and tap 'Use current Wi-Fi'.")
    }

    override fun onDestroy() {
        netCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        cm.bindProcessToNetwork(null)
        exec.shutdownNow()
        super.onDestroy()
    }

    // ================================================================ UI

    private fun buildUi() {
        val scroll = ScrollView(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        scroll.addView(root)
        setContentView(scroll)

        statusView = text("Not connected to a Chromecast", 15f).apply { setPadding(0, 0, 0, dp(8)) }
        root.addView(statusView)

        header("Step 1 · Connect to the Chromecast")
        ssidPrefix = edit("Hotspot name starts with", "Chromecast")
        button("Join Chromecast hotspot") { joinHotspot() }
        button("Use current Wi-Fi") { useCurrentWifi() }

        header("Step 2 · Device info")
        button("Read device info") { readInfo() }

        header("Step 3 · Name")
        nameEdit = edit("Device name", "Living Room TV")
        statsBox = CheckBox(this).apply { text = "Send usage stats to Google"; isChecked = false }
        root.addView(statsBox)
        button("Set name & timezone") { setName() }

        header("Step 4 · Home Wi-Fi")
        button("Scan for networks") { scan() }
        netSpinner = Spinner(this)
        root.addView(netSpinner)
        manualSsid = edit("…or type an SSID (hidden network)", "")
        securitySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                securityOptions.map { it.first })
        }
        root.addView(label("Security for typed SSID"))
        root.addView(securitySpinner)
        passEdit = edit("Wi-Fi password", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        button("Connect Chromecast to this Wi-Fi") { connectWifi() }

        header("Advanced")
        rawMethod = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("GET", "POST"))
        }
        root.addView(rawMethod)
        rawPath = edit("Path", "/setup/eureka_info?options=detail")
        rawBody = edit("JSON body (POST)", "")
        button("Send request") { sendRaw() }
        button("Saved networks") { bg { client().configuredNetworks() } }
        button("Reboot Chromecast") { bg { client().reboot(); "Reboot sent" } }

        header("Log")
        logView = text("", 12f).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        root.addView(logView)
    }

    private fun header(s: String) = root.addView(text(s, 18f).apply {
        setPadding(0, dp(20), 0, dp(4)); setTypeface(typeface, android.graphics.Typeface.BOLD)
    })

    private fun label(s: String) = text(s, 13f)

    private fun text(s: String, size: Float) = TextView(this).apply { text = s; textSize = size }

    private fun edit(hint: String, value: String): EditText {
        root.addView(label(hint))
        return EditText(this).apply { setText(value); setSingleLine() }.also { root.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }

    private fun button(s: String, onClick: () -> Unit) {
        root.addView(Button(this).apply { text = s; setOnClickListener { onClick() } },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun log(s: String) {
        android.util.Log.i("CCSetup", s)
        runOnUiThread { logView.append(s + "\n") }
    }

    private fun status(s: String) = runOnUiThread { statusView.text = s }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    /** Runs [work] off the UI thread; logs the result or the error. */
    private fun bg(work: () -> Any?) {
        exec.execute {
            try {
                val r = work()
                if (r is String && r.isNotEmpty()) log(r)
            } catch (e: Exception) {
                log("ERROR: ${e.javaClass.simpleName}: ${e.message}")
                toast(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun client(): CastSetupClient =
        client ?: CastSetupClient(network = network, log = ::log).also { client = it }

    // ================================================================ Step 1: network

    private fun joinHotspot() {
        if (Build.VERSION.SDK_INT < 29) {
            toast("Android 9 or older: join the Chromecast Wi-Fi in Settings, then tap 'Use current Wi-Fi'.")
            return
        }
        netCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        val prefix = ssidPrefix.text.toString().trim().ifEmpty { "Chromecast" }
        val spec = WifiNetworkSpecifier.Builder()
            .setSsidPattern(PatternMatcher(prefix, PatternMatcher.PATTERN_PREFIX))
            .build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) = attach(n, "hotspot")
            override fun onUnavailable() {
                log("Hotspot not found / request cancelled.")
                status("Not connected")
            }
            override fun onLost(n: Network) {
                log("Hotspot connection lost (normal after the Chromecast joins your Wi-Fi).")
                status("Hotspot disconnected")
            }
        }
        netCallback = cb
        log("Asking Android to join a Wi-Fi starting with \"$prefix\" — approve the system prompt…")
        cm.requestNetwork(req, cb)
    }

    @Suppress("DEPRECATION")
    private fun useCurrentWifi() {
        val wifi = cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        if (wifi == null) {
            toast("No Wi-Fi network is connected")
            return
        }
        attach(wifi, "current Wi-Fi")
    }

    private fun attach(n: Network, how: String) {
        network = n
        // Route all of this app's traffic over the Chromecast's (internet-less) Wi-Fi.
        cm.bindProcessToNetwork(n)
        client = CastSetupClient(network = n, log = ::log)
        status("Connected via $how — reading device…")
        log("Bound to $how network.")
        readInfo()
    }

    // ================================================================ Step 2-4

    private fun readInfo() = bg {
        val info = client().eurekaInfo()
        publicKey = info.findString("public_key")
        val name = info.optString("name", "?")
        val build = info.optJSONObject("build_info")?.optString("cast_build_revision")
            ?: info.optString("build_version", "?")
        val model = info.optJSONObject("device_info")?.optString("model_name")
            ?: info.optString("model_name", "")
        val setupState = info.optJSONObject("setup")?.optInt("setup_state", -1)
            ?: info.optInt("setup_state", -1)
        status("Chromecast \"$name\" $model  fw $build")
        "Device: name=$name model=$model build=$build setup_state=$setupState " +
            "public_key=${if (publicKey != null) "present" else "MISSING"}"
    }

    private fun setName() {
        val name = nameEdit.text.toString().trim()
        val stats = statsBox.isChecked
        bg {
            client().setName(name, stats)
            runCatching { client().setTimezone(TimeZone.getDefault().id) }
                .onFailure { log("(timezone not accepted: ${it.message})") }
            "Name set to \"$name\""
        }
    }

    private fun scan() = bg {
        client().startScan()
        log("Scanning… (5 s)")
        Thread.sleep(5000)
        var list = client().scanResults()
        if (list.isEmpty()) {
            Thread.sleep(4000); list = client().scanResults()
        }
        networks = list
        runOnUiThread {
            netSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list.map { it.toString() })
        }
        "Found ${list.size} networks"
    }

    private fun connectWifi() {
        val typed = manualSsid.text.toString().trim()
        val password = passEdit.text.toString()
        val target: WifiNet = if (typed.isNotEmpty()) {
            val sec = securityOptions[securitySpinner.selectedItemPosition]
            WifiNet(typed, "", -100, sec.second, sec.third)
        } else {
            val i = netSpinner.selectedItemPosition
            if (i < 0 || i >= networks.size) { toast("Scan and pick a network, or type an SSID"); return }
            networks[i]
        }
        if (!target.isOpen && password.isEmpty()) { toast("Enter the Wi-Fi password"); return }

        bg {
            if (publicKey == null && !target.isOpen) {
                publicKey = client().eurekaInfo().findString("public_key")
            }
            log("Sending credentials for \"${target.ssid}\"…")
            client().connectWifi(target, if (target.isOpen) "" else password, publicKey)
            Thread.sleep(2000)
            runCatching { client().saveWifi() }.onFailure { log("save_wifi: ${it.message}") }

            // Watch the device try to join. The hotspot disappears once it succeeds.
            for (attempt in 1..15) {
                Thread.sleep(3000)
                val info = try { client().eurekaInfo() } catch (e: Exception) {
                    status("Hotspot gone — Chromecast has most likely joined \"${target.ssid}\"")
                    return@bg "Lost contact with the Chromecast. That usually means it joined your Wi-Fi. " +
                        "Reconnect your phone to \"${target.ssid}\" and look for the Cast icon, " +
                        "or check the TV screen."
                }
                val wifi = info.optJSONObject("wifi")
                val ssidNow = wifi?.optString("ssid") ?: info.optString("ssid")
                val connected = info.optBoolean("connected", false) ||
                    (wifi?.optString("ssid")?.isNotEmpty() == true && wifi.optInt("signal_level", 0) != 0)
                log("  [$attempt] ssid=$ssidNow connected=$connected")
                if (connected && ssidNow == target.ssid) {
                    runCatching { client().saveWifi() }
                    status("Chromecast is on \"${target.ssid}\"")
                    return@bg "Success: Chromecast is connected to \"${target.ssid}\". It may reboot to install an update."
                }
            }
            "Still on the hotspot after 45 s. Check the password / security type and try again; see the log above."
        }
    }

    private fun sendRaw() {
        val m = rawMethod.selectedItem as String
        val p = rawPath.text.toString().trim()
        val b = rawBody.text.toString()
        bg {
            val r = client().raw(m, p, b)
            try { JSONObject(r).toString(2) } catch (_: Exception) { r }
        }
    }
}
