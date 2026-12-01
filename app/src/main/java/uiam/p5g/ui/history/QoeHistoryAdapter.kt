package uiam.p5g.ui.history

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import uiam.p5g.R
import uiam.p5g.data.model.QoeResult
import uiam.p5g.databinding.ItemQoeResultBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class QoeHistoryAdapter(
    private val onJsonClick: (QoeResult) -> Unit,
    private val onCsvClick: (QoeResult) -> Unit,
    private val onDeleteClick: (QoeResult) -> Unit
) : ListAdapter<QoeResult, QoeHistoryAdapter.QoeViewHolder>(DiffCallback) {

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    inner class QoeViewHolder(private val binding: ItemQoeResultBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(result: QoeResult) {
            val ctx = itemView.context
            binding.tvQoeVideoName.text = result.videoName
            binding.tvQoeNetBadge.text = result.networkType

            val badgeColor = when {
                result.networkType.startsWith("5G_SA") -> ContextCompat.getColor(ctx, R.color.tech_5g_sa)
                result.networkType.contains("NSA") -> ContextCompat.getColor(ctx, R.color.tech_5g_nsa)
                else -> ContextCompat.getColor(ctx, R.color.tech_lte)
            }
            binding.tvQoeNetBadge.background?.mutate()?.setTint(badgeColor)

            val dateStr = dateFormat.format(Date(result.timestamp))
            binding.tvQoeMetaLine.text =
                "$dateStr | ${result.videoResolution} | ${result.playbackMode} • ${result.streamMode}"

            binding.tvQoeSubjMos.text = "${result.subjectiveMos} / 5"
            binding.tvQoeEstMos.text = String.format(Locale.US, "%.2f", result.estimatedMos)
            binding.tvQoeInitStalls.text = "${result.startupDelayMs}ms / ${result.stallCount}"
            binding.tvQoeAvgBitrate.text = String.format(Locale.US, "%.1f Mbps", result.avgBitrateKbps / 1000.0)

            binding.btnQoeExportJson.setOnClickListener { onJsonClick(result) }
            binding.btnQoeExportCsv.setOnClickListener { onCsvClick(result) }
            binding.btnDeleteQoe.setOnClickListener { onDeleteClick(result) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): QoeViewHolder {
        val binding = ItemQoeResultBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return QoeViewHolder(binding)
    }

    override fun onBindViewHolder(holder: QoeViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    object DiffCallback : DiffUtil.ItemCallback<QoeResult>() {
        override fun areItemsTheSame(oldItem: QoeResult, newItem: QoeResult): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: QoeResult, newItem: QoeResult): Boolean =
            oldItem == newItem
    }
}
