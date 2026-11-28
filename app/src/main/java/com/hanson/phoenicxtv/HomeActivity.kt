package com.hanson.phoenicxtv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** Home: the groups of the active playlist, as a grid of tiles. */
class HomeActivity : Activity() {

    private lateinit var list: RecyclerView
    private lateinit var status: TextView
    private lateinit var titleView: TextView
    private var groups: List<Group> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        list = findViewById(R.id.list)
        status = findViewById(R.id.status)
        titleView = findViewById(R.id.title)
        // As many ~170 dp square tiles per row as fit (about 6 on a 1080p TV, 2 on a phone).
        val dm = resources.displayMetrics
        val widthDp = dm.widthPixels / dm.density - 66
        val columns = (widthDp / 170f).toInt().coerceIn(2, 8)
        list.layoutManager = GridLayoutManager(this, columns)
        list.adapter = GroupAdapter()
        findViewById<TextView>(R.id.about).text = getString(R.string.about, BuildConfig.VERSION_NAME)

        findViewById<Button>(R.id.change).setOnClickListener {
            startActivityForResult(Intent(this, PlaylistsActivity::class.java), REQ_PLAYLISTS)
        }
        findViewById<Button>(R.id.refresh).setOnClickListener { refresh() }

        show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PLAYLISTS && resultCode == RESULT_OK) show()
    }

    private fun show() {
        titleView.text = Store.active(this).name
        groups = Store.groups(this)
        list.adapter?.notifyDataSetChanged()
        findViewById<TextView>(R.id.section).text =
            if (groups.isEmpty()) getString(R.string.home_groups) else getString(R.string.home_groups_count, groups.size)
        if (groups.isEmpty()) {
            if (Store.cached(this) == null) {
                refresh()
                return
            } else {
                status.text = getString(R.string.home_empty)
                status.visibility = View.VISIBLE
            }
        } else {
            status.visibility = View.GONE
            list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        }
    }

    private fun refresh() {
        val source = Store.active(this)
        status.text = getString(R.string.home_refreshing)
        status.visibility = View.VISIBLE
        Store.refresh(this, source,
            onDone = { if (Store.active(this).id == source.id) show() },
            onError = { msg ->
                status.text = getString(R.string.setup_error_load, msg)
                status.visibility = View.VISIBLE
            })
    }

    private inner class GroupAdapter : RecyclerView.Adapter<GroupAdapter.Holder>() {
        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.name)
            val count: TextView = v.findViewById(R.id.count)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_group, parent, false)
            val h = Holder(v)
            v.setOnClickListener {
                val pos = h.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                startActivity(
                    Intent(this@HomeActivity, ChannelsActivity::class.java)
                        .putExtra(ChannelsActivity.EXTRA_GROUP, groups[pos].name)
                )
            }
            return h
        }

        override fun getItemCount(): Int = groups.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val g = groups[position]
            holder.name.text = g.name
            holder.count.text = getString(R.string.home_channels_count, g.channels.size)
        }
    }

    companion object {
        private const val REQ_PLAYLISTS = 1
    }
}
