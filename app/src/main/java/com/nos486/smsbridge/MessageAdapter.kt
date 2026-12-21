package com.nos486.smsbridge

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView

class MessageAdapter : ListAdapter<SmsRecord, MessageAdapter.Holder>(Diff) {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val avatar: TextView = view.findViewById(R.id.avatar)
        val sender: TextView = view.findViewById(R.id.sender)
        val meta: TextView = view.findViewById(R.id.meta)
        val status: TextView = view.findViewById(R.id.status)
        val body: TextView = view.findViewById(R.id.body)
        val error: TextView = view.findViewById(R.id.error)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false))

    override fun onBindViewHolder(h: Holder, position: Int) {
        val r = getItem(position)
        val ctx = h.itemView.context
        h.sender.text = r.sender
        h.avatar.text = r.sender.trimStart('+').firstOrNull()?.uppercase() ?: "?"
        h.meta.text = buildString {
            append(Fmt.dateTime(r.receivedAt))
            r.simSlot?.let { append(" · سیم ").append(Fmt.num(it + 1)) }
        }
        h.body.text = r.body

        val (label, fg, bg) = when (r.status) {
            SmsDatabase.STATUS_SENT -> Triple("ارسال شد", R.color.ok, R.color.ok_container)
            SmsDatabase.STATUS_FAILED -> Triple("ناموفق", R.color.failed, R.color.failed_container)
            else -> Triple(
                if (r.attempts > 0) "تلاش مجدد" else "در صف", R.color.pending, R.color.pending_container
            )
        }
        h.status.text = label
        h.status.setTextColor(ContextCompat.getColor(ctx, fg))
        h.status.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, bg))

        val err = r.lastError?.takeIf { r.status != SmsDatabase.STATUS_SENT && it.isNotBlank() }
        h.error.visibility = if (err == null) View.GONE else View.VISIBLE
        h.error.text = err
    }

    private object Diff : DiffUtil.ItemCallback<SmsRecord>() {
        override fun areItemsTheSame(a: SmsRecord, b: SmsRecord) = a.id == b.id
        override fun areContentsTheSame(a: SmsRecord, b: SmsRecord) = a == b
    }
}
