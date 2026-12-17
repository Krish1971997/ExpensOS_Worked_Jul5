package com.expenseos.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

import com.expenseos.R;
import com.expenseos.ui.QuickAddActivity;

/**
 * 1x1 home-screen icon: tap -> quick-add popup. Income/Expense is switched inside the popup.
 */
public class QuickAddWidgetProvider extends AppWidgetProvider {

    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] appWidgetIds) {
        com.expenseos.cache.SuggestionCache.get(ctx).preload();
        com.expenseos.cache.MasterCache.get(ctx).preload();
        RemoteViews rv = new RemoteViews(ctx.getPackageName(), R.layout.widget_quick_add);
        Intent i = new Intent(ctx, QuickAddActivity.class)
                .putExtra(QuickAddActivity.EXTRA_TYPE, QuickAddActivity.TYPE_EXPENSE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        rv.setOnClickPendingIntent(R.id.widgetRoot, PendingIntent.getActivity(ctx, 1, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        for (int id : appWidgetIds) mgr.updateAppWidget(id, rv);
    }
}