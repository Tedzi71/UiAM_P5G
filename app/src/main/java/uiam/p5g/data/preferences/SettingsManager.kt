package uiam.p5g.data.preferences

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate

class SettingsManager(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    init {
        prefs.edit().remove(KEY_LEGACY_STATS_API_TOKEN).apply()
    }

    companion object {
        private const val PREF_NAME = "p5g_settings"

        const val KEY_GATEWAY_AUTO = "key_gateway_auto"
        const val KEY_MANUAL_GATEWAY_IP = "key_manual_gateway_ip"
        const val KEY_GATEWAY_TCP_PORT = "key_gateway_tcp_port"

        const val KEY_IPERF_IP = "key_iperf_ip"
        const val KEY_IPERF_PORT = "key_iperf_port"
        const val KEY_IPERF_PROTOCOL = "key_iperf_protocol"
        const val KEY_IPERF_DURATION = "key_iperf_duration"

        const val KEY_SAMPLE_INTERVAL = "key_sample_interval"
        const val KEY_PING_ENABLED = "key_ping_enabled"
        const val KEY_PING_INTERVAL = "key_ping_interval"
        const val KEY_THROUGHPUT_AUTO = "key_throughput_auto"
        const val KEY_THROUGHPUT_AUTO_INTERVAL = "key_throughput_auto_interval"

        const val KEY_THEME_MODE = "key_theme_mode"
        const val THEME_DARK = "dark"
        const val THEME_BRIGHT = "bright"

        const val KEY_QOE_SERVER_URL = "key_qoe_server_url"
        const val KEY_STATS_SERVER_URL = "key_stats_server_url"
        const val KEY_STATS_AUTO_SYNC = "key_stats_auto_sync"
        const val KEY_STATS_AUTO_SYNC_INTERVAL = "key_stats_auto_sync_interval"
        private const val KEY_STATS_DEVICE_ID = "key_stats_device_id"
        private const val KEY_LEGACY_STATS_API_TOKEN = "key_stats_api_token"

        @Volatile
        private var instance: SettingsManager? = null

        fun getInstance(context: Context): SettingsManager {
            return instance ?: synchronized(this) {
                instance ?: SettingsManager(context.applicationContext).also { instance = it }
            }
        }
    }

    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_DARK) ?: THEME_DARK
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value).apply()

    val isDarkMode: Boolean
        get() = themeMode == THEME_DARK

    fun applyTheme() {
        val mode = if (isDarkMode) {
            AppCompatDelegate.MODE_NIGHT_YES
        } else {
            AppCompatDelegate.MODE_NIGHT_NO
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    var isGatewayAuto: Boolean
        get() = prefs.getBoolean(KEY_GATEWAY_AUTO, true)
        set(value) = prefs.edit().putBoolean(KEY_GATEWAY_AUTO, value).apply()

    var manualGatewayIp: String
        get() = prefs.getString(KEY_MANUAL_GATEWAY_IP, "10.45.0.1") ?: "10.45.0.1"
        set(value) = prefs.edit().putString(KEY_MANUAL_GATEWAY_IP, value).apply()

    var gatewayTcpPort: Int
        get() = prefs.getInt(KEY_GATEWAY_TCP_PORT, 5201)
        set(value) = prefs.edit().putInt(KEY_GATEWAY_TCP_PORT, value).apply()

    var iperfServerIp: String
        get() = prefs.getString(KEY_IPERF_IP, "192.168.1.100") ?: "192.168.1.100"
        set(value) = prefs.edit().putString(KEY_IPERF_IP, value).apply()

    var iperfServerPort: Int
        get() = prefs.getInt(KEY_IPERF_PORT, 5201)
        set(value) = prefs.edit().putInt(KEY_IPERF_PORT, value).apply()

    var iperfProtocol: String
        get() = prefs.getString(KEY_IPERF_PROTOCOL, "TCP") ?: "TCP"
        set(value) = prefs.edit().putString(KEY_IPERF_PROTOCOL, value).apply()

    var iperfDurationSec: Int
        get() = prefs.getInt(KEY_IPERF_DURATION, 10)
        set(value) = prefs.edit().putInt(KEY_IPERF_DURATION, value).apply()

    var sampleIntervalSec: Int
        get() = prefs.getInt(KEY_SAMPLE_INTERVAL, 1).coerceIn(1, 360)
        set(value) = prefs.edit().putInt(KEY_SAMPLE_INTERVAL, value.coerceIn(1, 360)).apply()

    var isPingEnabled: Boolean
        get() = prefs.getBoolean(KEY_PING_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PING_ENABLED, value).apply()

    var pingIntervalSec: Int
        get() = prefs.getInt(KEY_PING_INTERVAL, 1).coerceIn(1, 360)
        set(value) = prefs.edit().putInt(KEY_PING_INTERVAL, value.coerceIn(1, 360)).apply()

    var isThroughputAuto: Boolean
        get() = prefs.getBoolean(KEY_THROUGHPUT_AUTO, prefs.getInt(KEY_THROUGHPUT_AUTO_INTERVAL, 0) > 0)
        set(value) = prefs.edit().putBoolean(KEY_THROUGHPUT_AUTO, value).apply()

    var throughputAutoIntervalSec: Int
        get() {
            val saved = prefs.getInt(KEY_THROUGHPUT_AUTO_INTERVAL, 30)
            return if (saved <= 0) 30 else saved.coerceIn(1, 3600)
        }
        set(value) = prefs.edit().putInt(KEY_THROUGHPUT_AUTO_INTERVAL, value.coerceIn(1, 3600)).apply()

    var qoeServerUrl: String
        get() = prefs.getString(KEY_QOE_SERVER_URL, "http://192.168.1.100:8080") ?: "http://192.168.1.100:8080"
        set(value) = prefs.edit().putString(KEY_QOE_SERVER_URL, value.trimEnd('/')).apply()

    var statisticsServerUrl: String
        get() = prefs.getString(KEY_STATS_SERVER_URL, "http://192.168.1.100:8090")
            ?: "http://192.168.1.100:8090"
        set(value) = prefs.edit().putString(KEY_STATS_SERVER_URL, value.trimEnd('/')).apply()

    var isAutoSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_STATS_AUTO_SYNC, true)
        set(value) = prefs.edit().putBoolean(KEY_STATS_AUTO_SYNC, value).apply()

    var autoSyncIntervalSec: Int
        get() = prefs.getInt(KEY_STATS_AUTO_SYNC_INTERVAL, 30).coerceIn(10, 3600)
        set(value) = prefs.edit().putInt(KEY_STATS_AUTO_SYNC_INTERVAL, value.coerceIn(10, 3600)).apply()

    val statisticsDeviceId: String
        get() = synchronized(prefs) {
            prefs.getString(KEY_STATS_DEVICE_ID, null) ?: java.util.UUID.randomUUID().toString().also {
                prefs.edit().putString(KEY_STATS_DEVICE_ID, it).commit()
            }
        }

}
