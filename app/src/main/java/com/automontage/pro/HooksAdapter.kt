package com.automontage.pro

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class HooksAdapter(
    private val hooks: List<HookType>,
    private var selectedHook: HookType,
    private val onSelect: (HookType) -> Unit
) : RecyclerView.Adapter<HooksAdapter.HookViewHolder>() {

    class HookViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val root: LinearLayout = view.findViewById(R.id.hookCardRoot)
        val tvEmoji: TextView = view.findViewById(R.id.tvHookEmoji)
        val tvName: TextView = view.findViewById(R.id.tvHookName)
        val tvSub: TextView = view.findViewById(R.id.tvHookSub)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HookViewHolder {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_hook_option, parent, false)
        return HookViewHolder(v)
    }

    override fun onBindViewHolder(holder: HookViewHolder, position: Int) {
        val item = hooks[position]
        holder.tvEmoji.text = item.emoji
        holder.tvName.text = item.titleAr
        holder.tvSub.text = item.subtitleAr
        holder.root.setBackgroundResource(
            if (item == selectedHook) R.drawable.bg_hook_selected else R.drawable.bg_hook_normal
        )
        holder.root.setOnClickListener {
            selectedHook = item
            notifyDataSetChanged()
            onSelect(item)
        }
    }

    override fun getItemCount(): Int = hooks.size
}
