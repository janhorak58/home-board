package io.github.janhorak58.homeboard

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews

class AllRoomsWidget : AppWidgetProvider() {
    override fun onEnabled(context: Context) = Refresh.ensureScheduled(context)

    override fun onDisabled(context: Context) = Refresh.ensureScheduled(context)

    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        val model = Widgets.loadModel(context)
        for (id in ids) update(context, mgr, id, model)
        Refresh.ensureScheduled(context)
        if (Prefs.baseUrl(context) != null && Cache.status(context) != Status.SIGNED_OUT && Cache.rooms(context) == null) {
            Refresh.refreshOnce(context)
        }
    }

    override fun onAppWidgetOptionsChanged(context: Context, mgr: AppWidgetManager, id: Int, newOptions: Bundle) {
        update(context, mgr, id, Widgets.loadModel(context))
    }

    companion object {
        private val CELL = intArrayOf(R.id.cell1, R.id.cell2, R.id.cell3)
        private val NAME = intArrayOf(R.id.name1, R.id.name2, R.id.name3)
        private val TEMP = intArrayOf(R.id.temp1, R.id.temp2, R.id.temp3)
        private val TARGET = intArrayOf(R.id.target1, R.id.target2, R.id.target3)
        private val FLAME = intArrayOf(R.id.flame1, R.id.flame2, R.id.flame3)

        fun update(ctx: Context, mgr: AppWidgetManager, id: Int, model: Model) {
            mgr.updateAppWidget(id, Widgets.responsive(ctx, mgr, id) { render(ctx, id, it, model) })
        }

        private fun render(ctx: Context, id: Int, size: SizeF, model: Model): RemoteViews {
            Widgets.messageFor(ctx, size, id, model)?.let { return it }
            model as Model.Data
            val rooms = model.data.rooms
            if (rooms.isEmpty()) {
                return Widgets.message(
                    ctx, size, ctx.getString(R.string.widget_empty_title), ctx.getString(R.string.widget_empty_sub),
                    Widgets.openApp(ctx, id, "open"),
                )
            }

            // A larger system font needs more room, so the layout is chosen for a smaller card.
            val font = ctx.resources.configuration.fontScale.coerceAtLeast(1f)
            val lay = WidgetMath.chooseAll(size.width / font, size.height / font, rooms.size)
            val rv = RemoteViews(ctx.packageName, R.layout.widget_all)
            rv.setOnClickPendingIntent(R.id.root, Widgets.openApp(ctx, id, "open"))

            // The launcher may apply this to the views of the last update, so every state is set, also the normal one.
            rv.setViewVisibility(R.id.header, if (lay.header) View.VISIBLE else View.GONE)
            rv.setViewVisibility(R.id.more, if (lay.header && lay.more > 0) View.VISIBLE else View.GONE)
            rv.setFloat(R.id.rows, "setAlpha", if (model.offline) 0.55f else 1f)
            if (lay.header) {
                val heating = rooms.count { it.heating == true }
                rv.setTextViewText(R.id.title, ctx.getString(R.string.widget_heating_count, heating, rooms.size))
                Widgets.setTime(ctx, rv, R.id.time, R.id.time_warn, model)
                rv.setOnClickPendingIntent(R.id.refresh, Widgets.refreshButton(ctx, id))
                rv.setInt(R.id.refresh, "setImageAlpha", if (model.refreshing) 90 else 255)
                if (lay.more > 0) rv.setTextViewText(R.id.more, ctx.getString(R.string.widget_more, lay.more))
            }

            val moreCell = !lay.header && lay.more > 0
            val cells = lay.shown + if (moreCell) 1 else 0
            val rowCount = (cells + lay.cols - 1) / lay.cols
            val roomy = lay.style == WidgetMath.CellStyle.TWO_LINE && WidgetMath.isRoomy(size.height / font, lay.header, rowCount)
            val rowLayout = if (lay.style == WidgetMath.CellStyle.TWO_LINE) R.layout.widget_all_row_two else R.layout.widget_all_row_one
            rv.removeAllViews(R.id.rows) // a re-applied update must not stack rows
            for (r in 0 until rowCount) {
                val row = RemoteViews(ctx.packageName, rowLayout)
                for (c in 0 until WidgetMath.MAX_COLS) {
                    if (c >= lay.cols) {
                        row.setViewVisibility(CELL[c], View.GONE)
                        continue
                    }
                    val idx = r * lay.cols + c
                    when {
                        idx < lay.shown -> fillRoom(ctx, row, c, rooms[idx], lay, roomy, id)
                        idx == lay.shown && moreCell -> {
                            // The target view has the muted color in XML, so the text is put there.
                            row.setViewVisibility(NAME[c], View.GONE)
                            row.setViewVisibility(TEMP[c], View.GONE)
                            row.setViewVisibility(TARGET[c], View.VISIBLE)
                            row.setTextViewText(TARGET[c], ctx.getString(R.string.widget_more, lay.more))
                            row.setViewVisibility(FLAME[c], View.GONE)
                            row.setOnClickPendingIntent(CELL[c], Widgets.openApp(ctx, id, "open"))
                        }
                        else -> row.setViewVisibility(CELL[c], View.INVISIBLE)
                    }
                }
                rv.addView(R.id.rows, row)
            }
            return rv
        }

        private fun fillRoom(ctx: Context, row: RemoteViews, c: Int, room: Room, lay: WidgetMath.AllLayout, roomy: Boolean, widgetId: Int) {
            if (roomy) {
                row.setTextViewTextSize(NAME[c], TypedValue.COMPLEX_UNIT_SP, 13f)
                row.setTextViewTextSize(TEMP[c], TypedValue.COMPLEX_UNIT_SP, 26f)
                row.setTextViewTextSize(TARGET[c], TypedValue.COMPLEX_UNIT_SP, 13f)
            }
            row.setTextViewText(NAME[c], room.name)
            row.setTextViewText(TEMP[c], Format.temp(room.temperature))
            val target = Format.target(room.target)
            val showTarget = target.isNotEmpty() && (lay.style == WidgetMath.CellStyle.TWO_LINE || lay.showTarget)
            row.setViewVisibility(TARGET[c], if (showTarget) View.VISIBLE else View.GONE)
            if (showTarget) row.setTextViewText(TARGET[c], target)
            row.setViewVisibility(FLAME[c], if (room.heating == true) View.VISIBLE else View.INVISIBLE)
            row.setOnClickPendingIntent(CELL[c], Widgets.openApp(ctx, widgetId, "room", room.id))
        }
    }
}
