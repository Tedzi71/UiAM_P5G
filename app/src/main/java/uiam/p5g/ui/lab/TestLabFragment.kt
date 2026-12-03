package uiam.p5g.ui.lab

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uiam.p5g.data.preferences.SettingsManager
import uiam.p5g.databinding.FragmentTestLabBinding
import uiam.p5g.qos.GatewayDetector
import uiam.p5g.qos.GatewayPingProbe
import java.util.Locale

class TestLabFragment : Fragment() {

    private var _binding: FragmentTestLabBinding? = null
    private val binding get() = _binding!!

    private lateinit var settingsManager: SettingsManager
    private lateinit var gatewayDetector: GatewayDetector
    private val pingProbe = GatewayPingProbe()

    private var pingJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTestLabBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        settingsManager = SettingsManager.getInstance(requireContext())
        gatewayDetector = GatewayDetector(requireContext())

        refreshTargets()
        setupListeners()
    }

    private fun refreshTargets() {
        val targetIp = if (settingsManager.isGatewayAuto) {
            val gw = gatewayDetector.detectDefaultGateway()
            gw.gatewayIp ?: "Detecting gateway..."
        } else {
            "${settingsManager.manualGatewayIp} (Manual)"
        }
        binding.tvLabGatewayTarget.text = "Gateway Target: $targetIp"
    }

    private fun setupListeners() {
        binding.btnRunPingTest.setOnClickListener {
            runGatewayPingTest()
        }
    }

    private fun runGatewayPingTest() {
        val targetIp = if (settingsManager.isGatewayAuto) {
            val gw = gatewayDetector.detectDefaultGateway()
            gw.gatewayIp ?: settingsManager.manualGatewayIp
        } else {
            settingsManager.manualGatewayIp
        }

        if (targetIp.isNullOrBlank()) {
            Toast.makeText(requireContext(), "No gateway IP available", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnRunPingTest.isEnabled = false
        binding.pbPingProgress.visibility = View.VISIBLE
        binding.tvPingResults.text = "Executing 5G Gateway ping to $targetIp..."

        pingJob = lifecycleScope.launch(Dispatchers.IO) {
            val result = pingProbe.executeProbe(
                targetIp = targetIp,
                tcpFallbackPort = settingsManager.gatewayTcpPort,
                probeCount = 5
            )

            withContext(Dispatchers.Main) {
                if (_binding == null) return@withContext
                binding.btnRunPingTest.isEnabled = true
                binding.pbPingProgress.visibility = View.GONE

                val sb = StringBuilder()
                sb.appendLine("5G Gateway Probe Summary:")
                sb.appendLine("Target: ${result.targetIp}")
                sb.appendLine("Method: ${result.probeMethod} (Dual-Mode)")
                sb.appendLine(String.format(Locale.US, "RTT Avg: %.2f ms (Min: %.2f ms / Max: %.2f ms)", result.rttAvgMs, result.rttMinMs, result.rttMaxMs))
                sb.appendLine(String.format(Locale.US, "Jitter (RFC 3550): %.2f ms", result.jitterMs))
                sb.appendLine(String.format(Locale.US, "Packet Loss: %.1f%%", result.packetLossPct))
                if (result.rawOutput.isNotBlank()) {
                    sb.appendLine("\nRaw Probe Details:\n${result.rawOutput}")
                }
                binding.tvPingResults.text = sb.toString()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTargets()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        pingJob?.cancel()
        _binding = null
    }
}
