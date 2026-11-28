package com.hanson.phoenicxtv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** Saved playlists: pick the one to watch (only one is active at a time), add another, or remove one you added. */
class PlaylistsActivity : Activity() {

    private lateinit var list: RecyclerView
    private var sources: List<Source> = emptyList()
    private var activeId = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playlists)
        list = findViewById(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = Adapter()
        findViewById<Button>(R.id.add).setOnClickListener {
            startActivityForResult(Intent(this, SetupActivity::class.java), REQ_ADD)
        }
        load()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // A new playlist was added (and made active): go straight back to its groups.
        if (requestCode == REQ_ADD && resultCode == RESULT_OK) {
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun load() {
        sources = Store.sources(this)
        activeId = Store.active(this).id
        list.adapter?.notifyDataSetChanged()
        val pos = sources.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
        list.post { list.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
    }

    private fun choose(s: Source) {
        Store.setActive(this, s.id)
        setResult(RESULT_OK)
        finish()
    }

    private fun confirmRemove(s: Source) {
        if (s.builtIn) {
            android.widget.Toast.makeText(this, R.string.playlists_builtin_keep, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.playlists_remove_title, s.name))
            .setMessage(R.string.playlists_remove_msg)
            .setPositiveButton(R.string.playlists_remove) { _, _ ->
                Store.removeSource(this, s.id)
                setResult(RESULT_OK)
                load()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun describe(s: Source): String = when {
        s.builtIn -> getString(R.string.playlists_builtin)
        s.type == "xtream" -> "Xtream · " + (Uri.parse(s.url).host ?: s.url) + " · " + s.user
        else -> "M3U · " + (Uri.parse(s.url).host ?: s.url)
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.name)
            val detail: TextView = v.findViewById(R.id.detail)
            val badge: TextView = v.findViewById(R.id.badge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_playlist, parent, false)
            val h = Holder(v)
            v.setOnClickListener {
                val pos = h.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) choose(sources[pos])
            }
            v.setOnLongClickListener {
                val pos = h.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) confirmRemove(sources[pos])
                true
            }
            return h
        }

        override fun getItemCount(): Int = sources.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val s = sources[position]
            holder.name.text = s.name
            holder.detail.text = describe(s)
            holder.badge.visibility = if (s.id == activeId) View.VISIBLE else View.GONE
        }
    }

    companion object {
        private const val REQ_ADD = 1
    }
}
