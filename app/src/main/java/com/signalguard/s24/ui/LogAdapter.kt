package com.signalguard.s24.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.signalguard.s24.R
import com.signalguard.s24.databinding.ItemLogEntryBinding
import com.signalguard.s24.domain.model.LogEntry
import com.signalguard.s24.domain.model.LogLevel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LogAdapter : ListAdapter<LogEntry, LogAdapter.LogViewHolder>(DiffCallback) {

    private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogViewHolder {
        val binding = ItemLogEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return LogViewHolder(binding, timeFormatter)
    }

    override fun onBindViewHolder(holder: LogViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class LogViewHolder(
        private val binding: ItemLogEntryBinding,
        private val timeFormatter: SimpleDateFormat
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: LogEntry) {
            val ctx = binding.root.context
            val levelColorRes = when (entry.level) {
                LogLevel.RECOVERY -> R.color.sg_healthy
                LogLevel.ERROR -> R.color.sg_error
                LogLevel.WARN -> R.color.sg_warn
                LogLevel.INFO -> R.color.sg_info
                LogLevel.DEBUG -> R.color.sg_text_secondary
            }
            binding.tvLogLevel.text = entry.level.label
            binding.tvLogLevel.setTextColor(ContextCompat.getColor(ctx, levelColorRes))
            binding.tvLogTag.text = entry.tag
            binding.tvLogTime.text = timeFormatter.format(Date(entry.timestampMs))
            binding.tvLogMessage.text = entry.message
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<LogEntry>() {
        override fun areItemsTheSame(oldItem: LogEntry, newItem: LogEntry): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: LogEntry, newItem: LogEntry): Boolean =
            oldItem == newItem
    }
}
