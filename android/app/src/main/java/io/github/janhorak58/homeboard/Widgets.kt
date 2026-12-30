package io.github.janhorak58.homeboard

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews

/** What a widget shows, worked out from settings and the cache. */
sealed interface Model {
    data object NotSetUp : Model
    data object SignedOut : Model
    data object Loading : Model
    data object NoData : Model
    class Data(
        val data: RoomsData,
        val offline: Boolean,
        val stale: Boolean,
        val refreshing: Boolean,
    ) : Model
}

/** Shared helpers of both widgets. */
object Widgets {
    fun allIds(ctx: Context): IntArray = ids(ctx, AllRoomsWidget::class.java)
    fun roomIds(ctx: Context): IntArray = ids(ctx, RoomWidget::class.java)

    private fun ids(ctx: Context, cls: Class<*>): IntArray =
        AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, cls))

    fun count(ctx: Context): Int = allIds(ctx).size + roomIds(ctx).size

    /** Room ids that Room widgets show. */
    fun roomWidgetRooms(ctx: Context): Set<Int> = roomIds(ctx).asList().mapNotNull { Prefs.roomFor(ctx, it) }.toSet()

    fun updateAll(ctx: Context) {
        val app = ctx.applicationContext
        val mgr = AppWidgetManager.getInstance(app)
        val model = loadModel(app)
        for (id in allIds(app)) AllRoomsWidget.update(app, mgr, id, model)
        for (id in roomIds(app)) RoomWidget.update(app, mgr, id, model)
    }

    fun loadModel(ctx: Context): Model {
        if (Prefs.baseUrl(ctx) == null) return Model.NotSetUp
        val status = Cache.status(ctx)
        if (status == Status.SIGNED_OUT) return Model.SignedOut
        val cached = Cache.rooms(ctx) ?: return if (status == Status.ERROR) Model.NoData else Model.Loading
        return Model.Data(
            data = cached.value,
            offline = status == Status.ERROR,
            stale = Freshness.isStale(cached.value, cached.fetchedAt, System.currentTimeMillis()),
            refreshing = Prefs.isRefreshing(ctx),
        )
    }

    /** The sizes the widget can have, in dp. On Android 12 and later the launcher lists them. */
    fun sizes(ctx: Context, mgr: AppWidgetManager, id: Int): List<SizeF> {
        val o = mgr.getAppWidgetOptions(id)
        if (Build.VERSION.SDK_INT >= 31) {
            @Suppress("DEPRECATION")
            val list = o.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            if (!list.isNullOrEmpty()) return list.distinct().take(8)
        }
        val portrait = ctx.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        val w = o.getInt(if (portrait) AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
        val h = o.getInt(if (portrait) AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
        return listOf(if (w > 0 && h > 0) SizeF(w.toFloat(), h.toFloat()) else SizeF(250f, 110f))
    }

    /** Builds the widget for every size on Android 12 and later, for one size below. */
    fun responsive(ctx: Context, mgr: AppWidgetManager, id: Int, render: (SizeF) -> RemoteViews): RemoteViews {
        val sizes = sizes(ctx, mgr, id)
        return if (Build.VERSION.SDK_INT >= 31) {
            RemoteViews(sizes.associateWith { render(it) })
        } else {
            render(sizes.first())
        }
    }

    private fun code(vararg parts: Any?): Int = parts.joinToString("/").hashCode()

    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    /** Opens the app, at a room when [roomId] is given. */
    fun openApp(ctx: Context, widgetId: Int, slot: String, roomId: Int? = null): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .setData(Uri.parse("homeboard-widget://$widgetId/$slot"))
        if (roomId != null) intent.putExtra(MainActivity.EXTRA_ROOM_ID, roomId)
        return PendingIntent.getActivity(ctx, code(widgetId, slot, roomId), intent, FLAGS)
    }

    fun pickRoom(ctx: Context, widgetId: Int): PendingIntent {
        val intent = Intent(ctx, RoomWidgetConfigActivity::class.java)
            .setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .setData(Uri.parse("homeboard-widget://$widgetId/pick"))
        return PendingIntent.getActivity(ctx, code(widgetId, "pick"), intent, FLAGS)
    }

    fun refreshButton(ctx: Context, widgetId: Int): PendingIntent {
        val intent = Intent(ctx, RefreshReceiver::class.java)
            .setAction(Refresh.ACTION_REFRESH)
            .setData(Uri.parse("homeboard-widget://$widgetId/refresh"))
        return PendingIntent.getBroadcast(ctx, code(widgetId, "refresh"), intent, FLAGS)
    }

    /** A card with a title and a hint. Used for every state without data. */
    fun message(ctx: Context, size: SizeF, title: String, sub: String, tap: PendingIntent): RemoteViews {
        val rv = RemoteViews(ctx.packageName, R.layout.widget_message)
        rv.setTextViewText(R.id.msg_title, title)
        rv.setTextViewText(R.id.msg_sub, sub)
        rv.setViewVisibility(R.id.msg_icon, if (size.height >= 96f) android.view.View.VISIBLE else android.view.View.GONE)
        rv.setViewVisibility(R.id.msg_sub, if (size.height >= 64f) android.view.View.VISIBLE else android.view.View.GONE)
        rv.setOnClickPendingIntent(R.id.root, tap)
        return rv
    }

    /** The card for a model that has no rooms. Null when the model has data. */
    fun messageFor(ctx: Context, size: SizeF, id: Int, model: Model): RemoteViews? {
        val open = openApp(ctx, id, "open")
        return when (model) {
            Model.NotSetUp -> message(ctx, size, ctx.getString(R.string.widget_setup_title), ctx.getString(R.string.widget_setup_sub), open)
            Model.SignedOut -> message(ctx, size, ctx.getString(R.string.widget_signin_title), ctx.getString(R.string.widget_signin_sub), open)
            Model.Loading -> message(ctx, size, ctx.getString(R.string.widget_loading_title), ctx.getString(R.string.widget_loading_sub), open)
            Model.NoData -> message(ctx, size, ctx.getString(R.string.widget_error_title), ctx.getString(R.string.widget_error_sub), open)
            is Model.Data -> null
        }
    }

    /** The text next to the refresh button: the time of the reading, with state. */
    fun timeLabel(ctx: Context, m: Model.Data): String {
        if (m.refreshing) return ctx.getString(R.string.widget_updating)
        val t = Format.readingTime(m.data) ?: "--:--"
        return if (m.offline) ctx.getString(R.string.widget_offline_suffix, t) else t
    }

    /**
     * Shows the time label. Colors are not set from code, because a color set from code is fixed when the widget is built.
     * Two views with colors from XML let the launcher pick the light or dark one.
     */
    fun setTime(ctx: Context, rv: RemoteViews, normalId: Int, warnId: Int, m: Model.Data) {
        val warn = m.stale && !m.refreshing
        val on = if (warn) warnId else normalId
        val off = if (warn) normalId else warnId
        rv.setViewVisibility(on, View.VISIBLE)
        rv.setViewVisibility(off, View.GONE)
        rv.setTextViewText(on, timeLabel(ctx, m))
    }
}
