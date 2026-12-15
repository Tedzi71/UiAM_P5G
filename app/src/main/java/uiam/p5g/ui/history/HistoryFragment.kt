package uiam.p5g.ui.history

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uiam.p5g.R
import uiam.p5g.data.db.DatabaseManager
import uiam.p5g.data.model.QoeResult
import uiam.p5g.data.model.TestSession
import uiam.p5g.data.preferences.SettingsManager
import uiam.p5g.databinding.FragmentHistoryBinding
import uiam.p5g.export.ExportManager
import uiam.p5g.export.ImportManager
import uiam.p5g.telemetry.AutoSyncManager
import uiam.p5g.telemetry.StatisticsSyncClient
import uiam.p5g.ui.MainActivity
import uiam.p5g.ui.map.MapActivity

class HistoryFragment : Fragment() {

    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!

    private lateinit var dbManager: DatabaseManager
    private lateinit var exportManager: ExportManager
    private lateinit var importManager: ImportManager
    private lateinit var settingsManager: SettingsManager
    private lateinit var sessionAdapter: SessionAdapter
    private lateinit var qoeAdapter: QoeHistoryAdapter
    private var showingQoe: Boolean = false

    private val importFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handleImportUri(uri)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dbManager = DatabaseManager.getInstance(requireContext())
        exportManager = ExportManager(requireContext())
        importManager = ImportManager(requireContext())
        settingsManager = SettingsManager.getInstance(requireContext())

        sessionAdapter = SessionAdapter(
            onMapClick = { session ->
                val intent = Intent(requireContext(), MapActivity::class.java).apply {
                    putExtra(MapActivity.EXTRA_SESSION_ID, session.id)
                }
                startActivity(intent)
            },
            onCsvClick = { session ->
                exportCsv(session)
            },
            onGeoJsonClick = { session ->
                exportGeoJson(session)
            },
            onDeleteClick = { session ->
                confirmDelete(session)
            }
        )

        qoeAdapter = QoeHistoryAdapter(
            onJsonClick = { result -> exportQoeJson(result) },
            onCsvClick = { result -> exportQoeCsv(result) },
            onDeleteClick = { result -> confirmDeleteQoe(result) }
        )

        binding.rvSessions.layoutManager = LinearLayoutManager(requireContext())
        binding.rvSessions.adapter = sessionAdapter

        binding.toggleHistoryType.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            showingQoe = (checkedId == R.id.btnHistoryQoe)
            binding.rvSessions.adapter = if (showingQoe) qoeAdapter else sessionAdapter
            if (showingQoe) {
                binding.btnMergeSessions.visibility = View.GONE
            }
            loadCurrentHistory()
        }

        binding.btnMergeSessions.setOnClickListener {
            showMergeSessionsDialog()
        }

        binding.btnImportLogs.setOnClickListener {
            importFileLauncher.launch(arrayOf("*/*"))
        }

        binding.btnSyncStatistics.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Send measurement history?")
                .setMessage(
                    "This sends all saved QoS samples (including GPS coordinates) and QoE results " +
                        "to the configured statistics server."
                )
                .setPositiveButton("Send") { _, _ -> syncStatistics() }
                .setNegativeButton("Cancel", null)
                .show()
        }

        loadCurrentHistory()
    }

    private fun syncStatistics() {
        binding.btnSyncStatistics.isEnabled = false
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val sessions = dbManager.getAllSessions().map { session ->
                    session to dbManager.getSamplesForSession(session.id)
                }
                val qoeResults = dbManager.getAllQoeResults()
                val result = StatisticsSyncClient().sync(
                    baseUrl = settingsManager.statisticsServerUrl,
                    deviceId = settingsManager.statisticsDeviceId,
                    sessions = sessions,
                    qoeResults = qoeResults
                )
                withContext(Dispatchers.Main) {
                    if (!isAdded || _binding == null) return@withContext
                    Toast.makeText(
                        requireContext(),
                        "Sent ${result.sessions} sessions, ${result.samples} samples, " +
                            "${result.qoeResults} QoE tests",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (!isAdded || _binding == null) return@withContext
                    Toast.makeText(
                        requireContext(),
                        "Statistics sync failed: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    _binding?.btnSyncStatistics?.isEnabled = true
                }
            }
        }
    }

    private fun loadCurrentHistory() {
        if (showingQoe) {
            loadQoeResults()
        } else {
            loadSessions()
        }
    }

    private fun loadSessions() {
        lifecycleScope.launch(Dispatchers.IO) {
            val sessions = dbManager.getAllSessions()
            withContext(Dispatchers.Main) {
                if (_binding == null || showingQoe) return@withContext
                sessionAdapter.submitList(sessions)
                binding.tvSessionCount.text = "${sessions.size} Sessions"
                binding.btnMergeSessions.visibility = if (sessions.size >= 2) View.VISIBLE else View.GONE
                binding.layoutEmptyHistory.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun loadQoeResults() {
        lifecycleScope.launch(Dispatchers.IO) {
            val results = dbManager.getAllQoeResults()
            withContext(Dispatchers.Main) {
                if (_binding == null || !showingQoe) return@withContext
                qoeAdapter.submitList(results)
                binding.tvSessionCount.text = "${results.size} QoE Tests"
                binding.btnMergeSessions.visibility = View.GONE
                binding.layoutEmptyHistory.visibility = if (results.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun exportCsv(session: TestSession) {
        lifecycleScope.launch(Dispatchers.IO) {
            val samples = dbManager.getSamplesForSession(session.id)
            val result = exportManager.exportToCsv(session, samples)
            withContext(Dispatchers.Main) {
                if (result.isSuccess && result.uri != null) {
                    Toast.makeText(requireContext(), "CSV saved to Downloads/P5G_Logs", Toast.LENGTH_SHORT).show()
                    val shareIntent = exportManager.createShareIntent(result.uri, "text/plain")
                    startActivity(Intent.createChooser(shareIntent, "Share CSV Drive Test Log"))
                } else {
                    Toast.makeText(requireContext(), "Export failed: ${result.errorMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun exportGeoJson(session: TestSession) {
        lifecycleScope.launch(Dispatchers.IO) {
            val samples = dbManager.getSamplesForSession(session.id)
            val result = exportManager.exportToGeoJson(session, samples)
            withContext(Dispatchers.Main) {
                if (result.isSuccess && result.uri != null) {
                    Toast.makeText(requireContext(), "GeoJSON saved to Downloads/P5G_Logs", Toast.LENGTH_SHORT).show()
                    val shareIntent = exportManager.createShareIntent(result.uri, "text/plain")
                    startActivity(Intent.createChooser(shareIntent, "Share GeoJSON Drive Test Log"))
                } else {
                    Toast.makeText(requireContext(), "Export failed: ${result.errorMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun confirmDelete(session: TestSession) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete Session")
            .setMessage("Are you sure you want to delete '${session.name}' and all its recorded samples?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    dbManager.deleteSession(session.id)
                    loadSessions()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportQoeJson(result: QoeResult) {
        lifecycleScope.launch(Dispatchers.IO) {
            val exportRes = exportManager.exportQoeResultToJson(result)
            withContext(Dispatchers.Main) {
                if (exportRes.isSuccess && exportRes.uri != null) {
                    Toast.makeText(requireContext(), "JSON saved to Downloads/P5G_Logs", Toast.LENGTH_SHORT).show()
                    val shareIntent = exportManager.createShareIntent(exportRes.uri, "application/json")
                    startActivity(Intent.createChooser(shareIntent, "Share QoE JSON Log"))
                } else {
                    Toast.makeText(requireContext(), "Export failed: ${exportRes.errorMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun exportQoeCsv(result: QoeResult) {
        lifecycleScope.launch(Dispatchers.IO) {
            val exportRes = exportManager.exportQoeResultToCsv(result)
            withContext(Dispatchers.Main) {
                if (exportRes.isSuccess && exportRes.uri != null) {
                    Toast.makeText(requireContext(), "CSV saved to Downloads/P5G_Logs", Toast.LENGTH_SHORT).show()
                    val shareIntent = exportManager.createShareIntent(exportRes.uri, "text/plain")
                    startActivity(Intent.createChooser(shareIntent, "Share QoE CSV Log"))
                } else {
                    Toast.makeText(requireContext(), "Export failed: ${exportRes.errorMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun confirmDeleteQoe(result: QoeResult) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete QoE Test")
            .setMessage("Are you sure you want to delete the QoE log for '${result.videoName}'?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    dbManager.deleteQoeResult(result.id)
                    loadQoeResults()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showMergeSessionsDialog() {
        val sessions = sessionAdapter.currentList
        if (sessions.size < 2) {
            Toast.makeText(requireContext(), "Need at least 2 QoS sessions to merge", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = sessions.map { "${it.name} (${it.sampleCount} samples)" }.toTypedArray()
        val checked = BooleanArray(sessions.size)

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Select 2 QoS Sessions to Merge")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Continue") { _, _ ->
                val selected = sessions.filterIndexed { index, _ -> checked[index] }
                if (selected.size != 2) {
                    Toast.makeText(requireContext(), "Please select exactly 2 sessions", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                promptMergeNameAndMode(selected[0], selected[1])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptMergeNameAndMode(first: TestSession, second: TestSession) {
        val input = EditText(requireContext()).apply {
            setText("${first.name} + ${second.name}")
            setSelection(text.length)
        }
        val container = FrameLayout(requireContext()).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Merged Session Name")
            .setMessage("Combining ${first.sampleCount} + ${second.sampleCount} samples.")
            .setView(container)
            .setPositiveButton("Merge & Delete Originals") { _, _ ->
                val name = input.text.toString().trim().ifBlank { "${first.name} + ${second.name}" }
                executeMerge(first.id, second.id, name, deleteOriginals = true)
            }
            .setNeutralButton("Merge & Keep Originals") { _, _ ->
                val name = input.text.toString().trim().ifBlank { "${first.name} + ${second.name}" }
                executeMerge(first.id, second.id, name, deleteOriginals = false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun executeMerge(firstId: Long, secondId: Long, name: String, deleteOriginals: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                dbManager.mergeSessions(firstId, secondId, name, deleteOriginals)
                context?.let { AutoSyncManager.requestSync(it, "sessions merged") }
                withContext(Dispatchers.Main) {
                    Toast.makeText(requireContext(), "Sessions merged into '$name'", Toast.LENGTH_SHORT).show()
                    loadSessions()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(requireContext(), "Merge failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun handleImportUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val res = importManager.importFromUri(uri, dbManager)
            if (res.isSuccess) {
                context?.let { AutoSyncManager.requestSync(it, "logs imported") }
            }
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                if (res.isSuccess) {
                    val targetTabId = if (res.isQoe) R.id.btnHistoryQoe else R.id.btnHistoryQos
                    if (binding.toggleHistoryType.checkedButtonId != targetTabId) {
                        binding.toggleHistoryType.check(targetTabId)
                    } else {
                        loadCurrentHistory()
                    }
                    val unit = if (res.isQoe) "QoE test(s)" else "samples"
                    Toast.makeText(
                        requireContext(),
                        "Imported '${res.importedName}' (${res.recordCount} $unit)",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        requireContext(),
                        "Import failed: ${res.errorMessage}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadCurrentHistory()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
