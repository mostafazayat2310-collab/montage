package com.automontage.pro

import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class OverlayImagesAdapter(
    private val items: MutableList<OverlayImageItem>,
    private val onListChanged: () -> Unit
) : RecyclerView.Adapter<OverlayImagesAdapter.OverlayViewHolder>() {

    class OverlayViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val ivThumb: ImageView = view.findViewById(R.id.ivOverlayThumb)
        val tvTitle: TextView = view.findViewById(R.id.tvOverlayTitle)
        val etStart: EditText = view.findViewById(R.id.etStartSec)
        val etDuration: EditText = view.findViewById(R.id.etDurationSec)
        val btnRemove: Button = view.findViewById(R.id.btnRemoveOverlayImage)
        var startWatcher: TextWatcher? = null
        var durationWatcher: TextWatcher? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): OverlayViewHolder {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_overlay_image, parent, false)
        return OverlayViewHolder(v)
    }

    override fun onBindViewHolder(holder: OverlayViewHolder, position: Int) {
        val item = items[position]
        holder.ivThumb.setImageURI(item.uri)
        holder.tvTitle.text = item.label

        holder.startWatcher?.let { holder.etStart.removeTextChangedListener(it) }
        holder.durationWatcher?.let { holder.etDuration.removeTextChangedListener(it) }

        holder.etStart.setText(String.format("%.1f", item.startSec))
        holder.etDuration.setText(String.format("%.1f", item.durationSec))

        val sWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val parsed = s?.toString()?.toFloatOrNull()
                if (parsed != null && parsed >= 0f) {
                    item.startSec = parsed
                }
            }
        }
        val dWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val parsed = s?.toString()?.toFloatOrNull()
                if (parsed != null && parsed >= 0.3f) {
                    item.durationSec = parsed
                }
            }
        }

        holder.etStart.addTextChangedListener(sWatcher)
        holder.etDuration.addTextChangedListener(dWatcher)
        holder.startWatcher = sWatcher
        holder.durationWatcher = dWatcher

        holder.btnRemove.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx in items.indices) {
                items.removeAt(idx)
                notifyItemRemoved(idx)
                onListChanged()
            }
        }
    }

    override fun getItemCount(): Int = items.size
}
