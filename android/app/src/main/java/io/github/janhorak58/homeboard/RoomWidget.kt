package io.github.janhorak58.homeboard

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews

class RoomWidget : AppWidgetProvider() {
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

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) Prefs.forgetWidget(context, id)
    }

    companion object {
        fun update(ctx: Context, mgr: AppWidgetManager, id: Int, model: Model) {
            mgr.updateAppWidget(id, Widgets.responsive(ctx, mgr, id) { render(ctx, id, it, model) })
        }

        private fun render(ctx: Context, id: Int, size: SizeF, model: Model): RemoteViews {
            Widgets.messageFor(ctx, size, id, model)?.let { return it }
            model as Model.Data
            val roomId = Prefs.roomFor(ctx, id)
            if (roomId == null) {
                return Widgets.message(
                    ctx, size, ctx.getString(R.string.widget_room_pick_title),
                    ctx.getString(R.string.widget_room_pick_sub), Widgets.pickRoom(ctx, id),
                )
            }
            val room = model.data.rooms.firstOrNull { it.id == roomId }
                ?: return Widgets.message(
                    ctx, size, ctx.getString(R.string.widget_room_gone_title),
                    ctx.getString(R.string.widget_room_gone_sub), Widgets.pickRoom(ctx, id),
                )

            val lay = WidgetMath.chooseRoom(size.width, size.height)
            val rv = RemoteViews(ctx.packageName, if (lay.wide) R.layout.widget_room_wide else R.layout.widget_room)
            rv.setOnClickPendingIntent(R.id.root, Widgets.openApp(ctx, id, "room", room.id))
            rv.setTextViewText(R.id.room_name, room.name)
            rv.setTextViewText(R.id.room_temp, Format.temp(room.temperature))
            Widgets.setTime(ctx, rv, R.id.room_time, R.id.room_time_warn, model)

            val heating = room.heating == true
            val target = Format.target(room.target)
            val status = if (heating) ctx.getString(R.string.widget_heating) else ""
            rv.setTextViewText(R.id.room_target, listOf(target, status).filter { it.isNotEmpty() }.joinToString(" · "))
            rv.setViewVisibility(R.id.room_flame, if (heating) View.VISIBLE else View.GONE)

            if (!lay.wide) {
                rv.setOnClickPendingIntent(R.id.refresh, Widgets.refreshButton(ctx, id))
                // The launcher may apply this to the views of the last update, so every state is set, also the normal one.
                rv.setInt(R.id.refresh, "setImageAlpha", if (model.refreshing) 90 else 255)
                rv.setViewVisibility(R.id.room_spark, View.GONE)
            }
            if (lay.sparkline) {
                val d = ctx.resources.displayMetrics.density
                val wPx = ((size.width - 16f) * d).toInt().coerceAtMost(560)
                val hPx = ((size.height - 104f).coerceIn(28f, 80f) * d).toInt().coerceAtMost(180)
                val bmp = Cache.history(ctx, room.id)?.let { Sparkline.render(ctx, it.value, wPx, hPx) }
                if (bmp != null) {
                    rv.setImageViewBitmap(R.id.room_spark, bmp)
                    rv.setViewVisibility(R.id.room_spark, View.VISIBLE)
                }
            }
            val alpha = if (model.offline) 0.55f else 1f
            rv.setFloat(R.id.room_temp, "setAlpha", alpha)
            if (!lay.wide) rv.setFloat(R.id.room_spark, "setAlpha", alpha)
            return rv
        }
    }
}
