package com.hinnka.mycasting.sender.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.hinnka.mycasting.sender.R
import com.hinnka.mycasting.sender.discovery.DiscoveredReceiver
import com.hinnka.mycasting.sender.discovery.DiscoverySource

class ReceiverAdapter(
    private val onReceiverClicked: (DiscoveredReceiver) -> Unit
) : ListAdapter<DiscoveredReceiver, ReceiverAdapter.ReceiverViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ReceiverViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_discovered_receiver, parent, false)
        return ReceiverViewHolder(view, onReceiverClicked)
    }

    override fun onBindViewHolder(holder: ReceiverViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class ReceiverViewHolder(
        itemView: View,
        private val onReceiverClicked: (DiscoveredReceiver) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {

        private val tvName: TextView = itemView.findViewById(R.id.tvReceiverName)
        private val tvSource: TextView = itemView.findViewById(R.id.tvReceiverSource)
        private val tvEndpoint: TextView = itemView.findViewById(R.id.tvReceiverEndpoint)
        private val tvCapabilities: TextView = itemView.findViewById(R.id.tvReceiverCapabilities)

        fun bind(item: DiscoveredReceiver) {
            tvName.text = item.name
            tvEndpoint.text = item.endpointKey
            tvCapabilities.text = item.resolutionSummary
            tvSource.setText(
                when (item.source) {
                    DiscoverySource.MDNS -> R.string.receiver_source_mdns
                    DiscoverySource.UDP -> R.string.receiver_source_udp
                    DiscoverySource.MANUAL -> R.string.receiver_source_manual
                }
            )
            itemView.setOnClickListener {
                onReceiverClicked(item)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<DiscoveredReceiver>() {
        override fun areItemsTheSame(oldItem: DiscoveredReceiver, newItem: DiscoveredReceiver): Boolean {
            return oldItem.dedupKey == newItem.dedupKey
        }

        override fun areContentsTheSame(oldItem: DiscoveredReceiver, newItem: DiscoveredReceiver): Boolean {
            return oldItem.name == newItem.name &&
                oldItem.ip == newItem.ip &&
                oldItem.port == newItem.port &&
                oldItem.maxW == newItem.maxW &&
                oldItem.maxH == newItem.maxH &&
                oldItem.maxFps == newItem.maxFps &&
                oldItem.source == newItem.source
        }
    }
}
