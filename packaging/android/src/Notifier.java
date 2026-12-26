package fr.vigifuite.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/** Affiche les notifications préparées par le moteur. */
final class Notifier {
    private static final String CHANNEL = "fuites";

    private Notifier() {}

    /** Déclare les notifications de l'application, réglables dans les paramètres d'Android. */
    static NotificationManager manager(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Nouvelles fuites", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Quand une fuite de données touche un service que vous surveillez.");
        manager.createNotificationChannel(channel); // sans effet s'il existe déjà
        return manager;
    }

    static boolean allowed(Context context) {
        NotificationManager manager = manager(context);
        return manager.areNotificationsEnabled()
                && manager.getNotificationChannel(CHANNEL).getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static void show(Context context, String title, String text, String page) {
        if (!allowed(context)) throw new IllegalStateException("Android bloque les notifications de VigiFuite");
        Intent open = new Intent(context, MainActivity.class).putExtra(MainActivity.PAGE, page);
        Notification notification = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.silhouette)
                .setColor(context.getColor(R.color.marque))
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(PendingIntent.getActivity(context, page.hashCode(), open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build();
        manager(context).notify(page, 0, notification); // une par alerte
    }
}
