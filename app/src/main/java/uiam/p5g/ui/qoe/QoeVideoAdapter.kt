package uiam.p5g.ui.qoe

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import uiam.p5g.R
import uiam.p5g.databinding.ItemQoeVideoBinding
import uiam.p5g.qoe.QoeReferenceCache
import uiam.p5g.qoe.ServerVideo
import java.util.Locale

class QoeVideoAdapter(
    private val refCache: QoeReferenceCache,
    private val onDownloadClick: (ServerVideo) -> Unit,
    private val onDeleteLocalClick: (ServerVideo) -> Unit,
    private val onDeleteServerClick: (ServerVideo) -> Unit,
    private val onRunTestClick: (ServerVideo) -> Unit
) : RecyclerView.Adapter<QoeVideoAdapter.VideoViewHolder>() {

    private val items = mutableListOf<ServerVideo>()
    private val downloadProgress = mutableMapOf<String, Int>()

    fun submitList(videos: List<ServerVideo>) {
        items.clear()
        items.addAll(videos)
        notifyDataSetChanged()
    }

    fun setDownloadProgress(videoId: String, progress: Int?) {
        if (progress == null) {
            downloadProgress.remove(videoId)
        } else {
            downloadProgress[videoId] = progress
        }
        val idx = items.indexOfFirst { it.id == videoId }
        if (idx >= 0) notifyItemChanged(idx)
    }

    inner class VideoViewHolder(private val binding: ItemQoeVideoBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(video: ServerVideo) {
            val ctx = itemView.context
            binding.tvVideoName.text = video.filename
            val mbps = video.bitrateKbps / 1000.0
            binding.tvVideoMeta.text = String.format(
                Locale.US,
                "%s • %.0f fps • %s • %.1f Mbps • %.0fs",
                video.resolutionLabel,
                video.fps,
                video.codec.ifBlank { "video" },
                mbps,
                video.durationSec
            )

            binding.tvServerStatusBadge.text = video.status.uppercase(Locale.US)
            val statusColor = when (video.status) {
                "ready" -> ContextCompat.getColor(ctx, R.color.color_excellent)
                "processing" -> ContextCompat.getColor(ctx, R.color.color_mid)
                else -> ContextCompat.getColor(ctx, R.color.color_bad)
            }
            binding.tvServerStatusBadge.background?.mutate()?.setTint(statusColor)

            val hasLocal = refCache.hasLocalRef(video.id)
            val prog = downloadProgress[video.id]

            if (prog != null) {
                binding.tvLocalRefBadge.text = "Downloading Reference ($prog%)..."
                binding.pbDownloadRef.visibility = View.VISIBLE
                binding.pbDownloadRef.progress = prog
                binding.btnDownloadRef.visibility = View.GONE
                binding.btnDeleteLocalRef.visibility = View.GONE
            } else {
                binding.pbDownloadRef.visibility = View.GONE
                if (hasLocal) {
                    binding.tvLocalRefBadge.text = "Local Ref Ready"
                    binding.tvLocalRefBadge.setTextColor(ContextCompat.getColor(ctx, R.color.color_excellent))
                    binding.btnDownloadRef.visibility = View.GONE
                    binding.btnDeleteLocalRef.visibility = View.VISIBLE
                } else {
                    binding.tvLocalRefBadge.text = "Server Only (download for Ref comparison)"
                    binding.tvLocalRefBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary_dark))
                    binding.btnDownloadRef.visibility = View.VISIBLE
                    binding.btnDeleteLocalRef.visibility = View.GONE
                }
            }

            binding.btnRunQoeTest.isEnabled = (video.status == "ready" && prog == null)
            binding.btnDownloadRef.setOnClickListener { onDownloadClick(video) }
            binding.btnDeleteLocalRef.setOnClickListener { onDeleteLocalClick(video) }
            binding.btnDeleteServerVideo.setOnClickListener { onDeleteServerClick(video) }
            binding.btnRunQoeTest.setOnClickListener { onRunTestClick(video) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoViewHolder {
        val binding = ItemQoeVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VideoViewHolder(binding)
    }

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size
}
