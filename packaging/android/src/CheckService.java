package fr.vigifuite.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

import java.util.concurrent.TimeUnit;

/**
 * Vérifie les fuites quand l'application est fermée. Android choisit le moment : il
 * attend une connexion et regroupe les tâches des applications pour ménager la batterie.
 */
public final class CheckService extends JobService {
    /** Ce que l'application retient hors du moteur : des dates et des réponses, rien de personnel. */
    static final String MEMORY = "telephone";
    static final String LAST = "last";

    private static final int ID = 1;

    /** Planifie une vérification toutes les tant de minutes ; 0 pour ne plus vérifier. */
    static void schedule(Context context, int minutes) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        JobInfo planned = jobs.getPendingJob(ID);
        long period = TimeUnit.MINUTES.toMillis(minutes);
        if (minutes == 0) {
            jobs.cancel(ID);
        } else if (planned == null || planned.getIntervalMillis() != period) { // sinon, garder l'échéance
            jobs.schedule(new JobInfo.Builder(ID, new ComponentName(context, CheckService.class))
                    .setPeriodic(period)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true) // reprend après un redémarrage du téléphone
                    .build());
        }
    }

    @Override
    public boolean onStartJob(JobParameters job) {
        getSharedPreferences(MEMORY, MODE_PRIVATE).edit().putLong(LAST, System.currentTimeMillis()).apply();
        Engine.get(this).check(() -> jobFinished(job, false));
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters job) {
        Engine.get(this).cancel();
        return true; // réessayer plus tôt que la prochaine échéance
    }
}
