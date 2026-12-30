package io.github.janhorak58.homeboard

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Lets the user pick the room of a Room widget. The result stays CANCELED until a room is picked. */
class RoomWidgetConfigActivity : Activity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private lateinit var list: LinearLayout
    private lateinit var message: TextView
    private lateinit var progress: View
    private lateinit var action: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        Edge.enable(this)
        setContentView(R.layout.activity_config)
        Edge.pad(findViewById(R.id.root))
        list = findViewById(R.id.list)
        message = findViewById(R.id.message)
        progress = findViewById(R.id.progress)
        action = findViewById(R.id.action)
        findViewById<Button>(R.id.cancel).setOnClickListener { finish() }
        load()
    }

    private fun load() {
        list.removeAllViews()
        message.visibility = View.GONE
        action.visibility = View.GONE
        progress.visibility = View.VISIBLE
        Thread({
            val r = BoardClient.fetchRooms(this)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                progress.visibility = View.GONE
                when (r) {
                    is Fetch.Ok -> {
                        Cache.saveRooms(this, r.raw, System.currentTimeMillis())
                        showRooms(r.value)
                    }
                    Fetch.NotConfigured -> explain(R.string.config_setup, R.string.config_open_app) { openApp() }
                    Fetch.SignedOut -> {
                        Cache.markSignedOut(this)
                        explain(R.string.config_signin, R.string.config_open_app) { openApp() }
                    }
                    is Fetch.Error -> {
                        val cached = Cache.rooms(this)
                        if (cached != null) showRooms(cached.value) else explain(R.string.config_error, R.string.config_retry) { load() }
                    }
                }
            }
        }, "homeboard-config").start()
    }

    private fun explain(text: Int, buttonText: Int, onClick: () -> Unit) {
        message.setText(text)
        message.visibility = View.VISIBLE
        action.setText(buttonText)
        action.visibility = View.VISIBLE
        action.setOnClickListener { onClick() }
    }

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    private fun showRooms(data: RoomsData) {
        if (data.rooms.isEmpty()) {
            message.setText(R.string.config_empty)
            message.visibility = View.VISIBLE
            return
        }
        val d = resources.displayMetrics.density
        for (room in data.rooms) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.row_bg)
                minimumHeight = (56 * d).toInt()
                setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
                isClickable = true
                isFocusable = true
            }
            row.addView(
                TextView(this).apply {
                    text = room.name
                    textSize = 17f
                    setTextColor(getColor(R.color.fg))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(
                TextView(this).apply {
                    text = Format.temp(room.temperature)
                    textSize = 17f
                    setTextColor(getColor(R.color.muted))
                },
            )
            row.setOnClickListener { pick(room) }
            list.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = (8 * d).toInt() },
            )
        }
    }

    private fun pick(room: Room) {
        Prefs.setRoomFor(this, widgetId, room.id)
        Refresh.ensureScheduled(this)
        Refresh.refreshOnce(this) // fetches the history of the room
        Widgets.updateAll(this)
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        finish()
    }
}
