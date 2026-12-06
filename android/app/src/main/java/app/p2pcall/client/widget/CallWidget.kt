package app.p2pcall.client.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import app.p2pcall.client.App
import app.p2pcall.client.R
import app.p2pcall.client.ui.MainActivity

/** ホーム画面ウィジェット: 1 回タップで登録済みの相手に発信する */
class CallWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        ids.forEach { mgr.updateAppWidget(it, views(ctx)) }
    }

    companion object {
        fun views(ctx: Context): RemoteViews {
            val name = (ctx.applicationContext as? App)?.store?.pairing?.value?.peerName
            val v = RemoteViews(ctx.packageName, R.layout.widget_call)
            v.setTextViewText(R.id.widget_label, if (name.isNullOrBlank()) "設定してください" else "${name}さんに\n電話")
            val intent = Intent(ctx, MainActivity::class.java)
                .setAction(if (name.isNullOrBlank()) null else MainActivity.ACTION_CALL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            v.setOnClickPendingIntent(
                R.id.widget_root,
                PendingIntent.getActivity(ctx, 100, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
            return v
        }

        fun updateAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, CallWidget::class.java))
            ids.forEach { mgr.updateAppWidget(it, views(ctx)) }
        }
    }
}
