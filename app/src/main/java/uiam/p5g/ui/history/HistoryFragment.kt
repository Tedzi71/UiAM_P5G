package uiam.p5g.ui.history

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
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
import uiam.p5g.databinding.FragmentHistoryBinding
import uiam.p5g.export.ExportManager
import uiam.p5g.ui.MainActivity
import uiam.p5g.ui.map.MapActivity

class HistoryFragment : Fragment() {

    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!

    private lateinit var dbManager: DatabaseManager
    private lateinit var exportManager: ExportManager
    private lateinit var sessionAdapter: SessionAdapter
    private lateinit var qoeAdapter: QoeHistoryAdapter
    private var showingQoe: Boolean = false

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
            loadCurrentHistory()
        }

        loadCurrentHistory()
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

    override fun onResume() {
        super.onResume()
        loadCurrentHistory()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
