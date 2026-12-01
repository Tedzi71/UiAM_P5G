package uiam.p5g.ui.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import uiam.p5g.R
import uiam.p5g.data.preferences.SettingsManager
import uiam.p5g.databinding.FragmentSettingsBinding

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private lateinit var settingsManager: SettingsManager
    private var isUpdatingThemeUi = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        settingsManager = SettingsManager.getInstance(requireContext())

        loadCurrentSettings()
        setupListeners()
    }

    private fun loadCurrentSettings() {
        updateThemeUi()

        binding.switchAutoGateway.isChecked = settingsManager.isGatewayAuto
        binding.tilManualGateway.visibility = if (settingsManager.isGatewayAuto) View.GONE else View.VISIBLE
        binding.etManualGatewayIp.setText(settingsManager.manualGatewayIp)
        binding.etGatewayTcpPort.setText(settingsManager.gatewayTcpPort.toString())

        binding.etIperfIp.setText(settingsManager.iperfServerIp)
        binding.etIperfPort.setText(settingsManager.iperfServerPort.toString())
        binding.etIperfDuration.setText(settingsManager.iperfDurationSec.toString())

        binding.etSampleInterval.setText(settingsManager.sampleIntervalSec.toString())

        val isPingEnabled = settingsManager.isPingEnabled
        binding.togglePingModeGroup.check(
            if (isPingEnabled) R.id.btnPingOn else R.id.btnPingOff
        )
        binding.tilPingInterval.visibility = if (isPingEnabled) View.VISIBLE else View.GONE
        binding.etPingInterval.setText(settingsManager.pingIntervalSec.toString())

        val isAutoThroughput = settingsManager.isThroughputAuto
        binding.toggleThroughputModeGroup.check(
            if (isAutoThroughput) R.id.btnIperfAuto else R.id.btnIperfManual
        )
        binding.tilThroughputInterval.visibility = if (isAutoThroughput) View.VISIBLE else View.GONE
        binding.etThroughputInterval.setText(settingsManager.throughputAutoIntervalSec.toString())

        binding.etQoeServerUrl.setText(settingsManager.qoeServerUrl)
    }

    private fun updateThemeUi() {
        isUpdatingThemeUi = true
        if (settingsManager.isDarkMode) {
            binding.toggleThemeGroup.check(R.id.btnThemeDark)
        } else {
            binding.toggleThemeGroup.check(R.id.btnThemeBright)
        }
        isUpdatingThemeUi = false
    }

    private fun setupListeners() {
        binding.toggleThemeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isUpdatingThemeUi || !isChecked) return@addOnButtonCheckedListener
            val targetDarkMode = (checkedId == R.id.btnThemeDark)
            if (targetDarkMode != settingsManager.isDarkMode) {
                switchTheme(targetDarkMode)
            }
        }

        binding.switchAutoGateway.setOnCheckedChangeListener { _, isChecked ->
            binding.tilManualGateway.visibility = if (isChecked) View.GONE else View.VISIBLE
        }

        binding.togglePingModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isEnabled = (checkedId == R.id.btnPingOn)
            binding.tilPingInterval.visibility = if (isEnabled) View.VISIBLE else View.GONE
            if (!isEnabled) {
                binding.tilPingInterval.error = null
            }
        }

        binding.toggleThroughputModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isAuto = (checkedId == R.id.btnIperfAuto)
            binding.tilThroughputInterval.visibility = if (isAuto) View.VISIBLE else View.GONE
            if (!isAuto) {
                binding.tilThroughputInterval.error = null
            }
        }

        binding.btnSaveSettings.setOnClickListener {
            saveSettings()
        }
    }

    private fun switchTheme(darkMode: Boolean) {
        settingsManager.themeMode = if (darkMode) SettingsManager.THEME_DARK else SettingsManager.THEME_BRIGHT
        settingsManager.applyTheme()
    }

    private fun saveSettings() {
        binding.tilSampleInterval.error = null
        binding.tilPingInterval.error = null
        binding.tilThroughputInterval.error = null

        val sampleInterval = binding.etSampleInterval.text?.toString()?.trim()?.toIntOrNull()
        if (sampleInterval == null || sampleInterval !in 1..360) {
            binding.tilSampleInterval.error = "Enter a value between 1 and 360"
            return
        }

        val pingEnabled = binding.togglePingModeGroup.checkedButtonId == R.id.btnPingOn
        val pingInterval = if (pingEnabled) {
            val parsed = binding.etPingInterval.text?.toString()?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 1..360) {
                binding.tilPingInterval.error = "Enter a value between 1 and 360"
                return
            }
            parsed
        } else {
            settingsManager.pingIntervalSec
        }

        val isThroughputAuto = binding.toggleThroughputModeGroup.checkedButtonId == R.id.btnIperfAuto
        val throughputInterval = if (isThroughputAuto) {
            val parsed = binding.etThroughputInterval.text?.toString()?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 1..3600) {
                binding.tilThroughputInterval.error = "Enter a value between 1 and 3600"
                return
            }
            parsed
        } else {
            settingsManager.throughputAutoIntervalSec
        }

        settingsManager.isGatewayAuto = binding.switchAutoGateway.isChecked
        settingsManager.manualGatewayIp = binding.etManualGatewayIp.text?.toString()?.trim() ?: "10.45.0.1"
        settingsManager.gatewayTcpPort = binding.etGatewayTcpPort.text?.toString()?.toIntOrNull() ?: 5201

        settingsManager.iperfServerIp = binding.etIperfIp.text?.toString()?.trim() ?: "192.168.1.100"
        settingsManager.iperfServerPort = binding.etIperfPort.text?.toString()?.toIntOrNull() ?: 5201
        settingsManager.iperfDurationSec = binding.etIperfDuration.text?.toString()?.toIntOrNull() ?: 10

        settingsManager.sampleIntervalSec = sampleInterval
        settingsManager.isPingEnabled = pingEnabled
        settingsManager.pingIntervalSec = pingInterval
        settingsManager.isThroughputAuto = isThroughputAuto
        settingsManager.throughputAutoIntervalSec = throughputInterval

        val qoeUrl = binding.etQoeServerUrl.text?.toString()?.trim()?.trimEnd('/')
        if (!qoeUrl.isNullOrBlank()) {
            settingsManager.qoeServerUrl = qoeUrl
        }

        Toast.makeText(requireContext(), "Settings saved successfully!", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
