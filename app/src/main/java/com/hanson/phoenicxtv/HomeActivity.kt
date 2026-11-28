package com.hanson.phoenicxtv

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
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
    private var lastAutoRefresh = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        list = findViewById(R.id.list)
        status = findViewById(R.id.status)
        titleView = findViewById(R.id.title)
        // As many ~170 dp square tiles per row as fit (about 6 on a 1080p TV, 2 on a phone).
        val dm = resources.displayMetrics
        val widthDp = dm.widthPixels / dm.density - 66
        val columns = (widthDp / 170f).toInt().coerceIn(2, 6)
        // (On phones the side margins are slimmer, which only makes the 2 columns wider.)
        list.layoutManager = GridLayoutManager(this, columns)
        list.adapter = GroupAdapter()
        findViewById<TextView>(R.id.about).text = getString(R.string.about, BuildConfig.VERSION_NAME)

        findViewById<Button>(R.id.change).setOnClickListener {
            startActivityForResult(Intent(this, PlaylistsActivity::class.java), REQ_PLAYLISTS)
        }
        findViewById<Button>(R.id.refresh).setOnClickListener { refresh() }

        // Narrow screens (phones): icon-only round buttons so the title has room.
        if (widthDp < 560) {
            // Phones: slimmer side margins.
            val root = list.parent as View
            val side = (18 * dm.density).toInt()
            root.setPadding(side, root.paddingTop, side, root.paddingBottom)
            for (id in intArrayOf(R.id.refresh, R.id.change)) {
                val b = findViewById<Button>(id)
                b.contentDescription = b.text
                b.text = ""
                b.compoundDrawablePadding = 0
                val pad = (13 * dm.density).toInt()
                b.setPadding(pad, 0, pad - (1 * dm.density).toInt(), 0)
            }
        }

        show()
        autoRefresh()
    }

    override fun onRestart() {
        super.onRestart()
        // Back in the app after a while (e.g. TV left on another app): check the playlist again.
        if (android.os.SystemClock.elapsedRealtime() - lastAutoRefresh > 30 * 60 * 1000L) autoRefresh()
    }

    /**
     * Shows the saved copy straight away, then quietly downloads the playlist again in the background.
     * If it changed (channels added, removed or moved), the groups update in place.
     */
    private fun autoRefresh() {
        if (Store.cached(this) == null) return   // first load is already being downloaded by show()
        if (Store.fetchedRecently(Store.active(this).id, 2 * 60 * 1000L)) return   // just checked (e.g. phone rotated)
        lastAutoRefresh = android.os.SystemClock.elapsedRealtime()
        val source = Store.active(this)
        val before = Store.cached(this)?.size ?: 0
        val beforeGroups = groups.map { it.name to it.channels.size }
        Store.refresh(this, source,
            onDone = { fresh ->
                if (Store.active(this).id != source.id) return@refresh
                val after = Playlist.groupsOf(fresh).map { it.name to it.channels.size }
                if (after != beforeGroups || fresh.size != before) showKeepingFocus()
            },
            onError = { /* offline or server busy: keep showing the saved copy */ })
    }

    private fun showKeepingFocus() {
        val focused = list.focusedChild?.let { list.getChildAdapterPosition(it) } ?: RecyclerView.NO_POSITION
        groups = Store.groups(this)
        list.adapter?.notifyDataSetChanged()
        findViewById<TextView>(R.id.section).text = getString(R.string.home_groups_count, groups.size)
        status.visibility = View.GONE
        if (focused != RecyclerView.NO_POSITION && groups.isNotEmpty()) {
            val pos = focused.coerceAtMost(groups.size - 1)
            list.post { list.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PLAYLISTS && resultCode == RESULT_OK) { show(); autoRefresh() }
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
            holder.itemView.background = tileBackground(g.name)
            holder.name.text = g.name
            holder.count.text = getString(R.string.home_channels_count, g.channels.size)
        }
    }

    /** Each group gets its own calm colour (same colour every time); focused = Phoenicx flame gradient. */
    private fun tileBackground(name: String): StateListDrawable {
        val r = 16 * resources.displayMetrics.density
        val (a, b) = PALETTE[(name.hashCode() and 0x7fffffff) % PALETTE.size]
        val normal = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(a, b)).apply {
            cornerRadius = r
            setStroke((1 * resources.displayMetrics.density).toInt(), 0x1FFFFFFF)
        }
        val focused = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xFFFF6A1F.toInt(), 0xFFE5233F.toInt())).apply { cornerRadius = r }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    companion object {
        private val PALETTE = arrayOf(
            0xFF3B4296.toInt() to 0xFF22265A.toInt(),   // indigo
            0xFF12706B.toInt() to 0xFF0A3D3B.toInt(),   // teal
            0xFF6B3D96.toInt() to 0xFF392057.toInt(),   // purple
            0xFF95324A.toInt() to 0xFF501A28.toInt(),   // crimson
            0xFF2E62A3.toInt() to 0xFF17345C.toInt(),   // blue
            0xFF2F7D4D.toInt() to 0xFF17432A.toInt(),   // green
            0xFF8F5E20.toInt() to 0xFF4A3010.toInt(),   // amber
            0xFF8E3078.toInt() to 0xFF4A1940.toInt()    // magenta
        )
        private const val REQ_PLAYLISTS = 1
    }
}
