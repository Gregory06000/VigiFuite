package fr.vigifuite.app;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.concurrent.Callable;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Le moteur de VigiFuite : un programme écrit en Go, livré avec l'application. Il
 * surveille les fuites, garde les données et fournit l'interface. Les deux échangent
 * des messages JSON, un par ligne, sur son entrée et sa sortie standard : voir
 * internal/shell.
 *
 * <p>Il tourne tant qu'un écran ou une vérification s'en sert. Cette classe n'est
 * utilisée que depuis le fil principal, sauf {@link Run}.
 */
final class Engine {
    static final String TAG = "VigiFuite";

    /** L'écran qui affiche l'interface. */
    interface Screen {
        boolean visible();

        void show(String url, String session);

        void fail(String reason);
    }

    private static Engine only;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Screen screen;
    private Runnable job; // à appeler à la fin de la vérification demandée par Android
    private Run run;      // exécution en cours
    private Run last;     // exécution précédente, peut-être en train de s'arrêter

    private Engine(Context app) {
        this.app = app;
    }

    static synchronized Engine get(Context context) {
        if (only == null) only = new Engine(context.getApplicationContext());
        return only;
    }

    /** Montre l'interface sur cet écran, dès qu'elle est prête. */
    void open(Screen screen) {
        this.screen = screen;
        if (run == null) start();
        else if (run.url != null) screen.show(run.url, run.session);
    }

    /** L'écran est fermé. */
    void close(Screen screen) {
        if (this.screen != screen) return;
        this.screen = null;
        rest();
    }

    /** Vérifie les fuites si c'est l'heure, prévient l'utilisateur, puis appelle done. */
    void check(Runnable done) {
        job = done;
        if (run == null) start();
        else run.check();
    }

    /** Android demande d'arrêter la vérification. */
    void cancel() {
        job = null;
        rest();
    }

    private void start() {
        run = new Run(last);
        run.start();
    }

    /** Arrête le moteur s'il ne sert plus à rien. */
    private void rest() {
        if (screen != null || job != null || run == null) return;
        run.close();
        last = run;
        run = null;
    }

    private void checked() {
        Runnable done = job;
        job = null;
        if (done != null) done.run();
        rest();
    }

    private void ended(Run ended) {
        if (run != ended) return; // arrêt demandé
        last = run;
        run = null;
        checked();
        if (screen == null || !screen.visible()) return; // il repartira avec l'écran
        // Android peut arrêter le moteur pour libérer de la mémoire. Un moteur qui
        // s'arrête dès son lancement, lui, n'est pas relancé en boucle.
        if (ended.reason == null && SystemClock.elapsedRealtime() - ended.since > 10_000) start();
        else screen.fail(ended.reason == null ? "Le moteur s'est arrêté. " + ended.trace : ended.reason);
    }

    /** Une exécution du programme. */
    private final class Run extends Thread {
        volatile String url, session; // connus quand l'interface est prête
        volatile String reason;       // ce qui empêche le moteur de fonctionner
        volatile String trace = "";   // dernière ligne du journal

        private final long since = SystemClock.elapsedRealtime();
        private final Run previous;
        private Process process;
        private boolean closed;

        Run(Run previous) {
            super("moteur");
            this.previous = previous;
        }

        @Override
        public void run() {
            try {
                if (previous != null) previous.finish(); // un seul moteur à la fois
                if (launch()) {
                    main.post(() -> {
                        if (run == this && job != null) check();
                    });
                    BufferedReader lines = read(process.getInputStream());
                    for (String line; (line = lines.readLine()) != null; ) handle(new JSONObject(line));
                    process.waitFor();
                }
            } catch (IOException | InterruptedException | JSONException e) {
                Log.w(TAG, "moteur arrêté", e);
                trace = e.toString();
            }
            close();
            main.post(() -> ended(this));
        }

        private synchronized boolean launch() throws IOException {
            if (closed) return false;
            // Android n'exécute que les programmes livrés parmi les bibliothèques.
            ProcessBuilder builder = new ProcessBuilder(app.getApplicationInfo().nativeLibraryDir + "/libvigifuite.so", "embedded");
            Map<String, String> env = builder.environment();
            env.put("VIGIFUITE_DATA", app.getNoBackupFilesDir().getPath());
            env.put("TZ", TimeZone.getDefault().getID());
            Properties trial = trial(app);
            for (String name : trial.stringPropertyNames()) env.put(name, trial.getProperty(name));
            process = builder.start();
            InputStream errors = process.getErrorStream();
            new Thread(() -> {
                try (BufferedReader lines = read(errors)) {
                    for (String line; (line = lines.readLine()) != null; ) {
                        Log.i(TAG, line); // comme journal.txt : aucune donnée personnelle
                        trace = line;
                    }
                } catch (IOException e) {
                    Log.d(TAG, "journal interrompu", e);
                }
            }, "journal").start();
            return true;
        }

        private void handle(JSONObject m) throws JSONException {
            switch (m.getString("do")) {
                case "ready":
                    session = m.getString("session");
                    url = m.getString("url");
                    main.post(() -> {
                        if (run == this && screen != null) screen.show(url, session);
                    });
                    break;
                case "schedule":
                    CheckService.schedule(app, m.optInt("minutes"));
                    break;
                case "checked":
                    main.post(() -> {
                        if (run == this) checked();
                    });
                    break;
                case "failed":
                    reason = m.getString("error");
                    break;
                case "notify":
                    answer(m, () -> {
                        Notifier.show(app, m.getString("title"), m.getString("text"), m.optString("page"));
                        return null;
                    });
                    break;
                case "protect":
                    answer(m, () -> Keys.protect(Base64.decode(m.getString("data"), Base64.DEFAULT)));
                    break;
                case "unprotect":
                    answer(m, () -> Keys.unprotect(Base64.decode(m.getString("data"), Base64.DEFAULT)));
                    break;
                default:
                    Log.w(TAG, "message inconnu : " + m.getString("do"));
            }
        }

        private void answer(JSONObject m, Callable<byte[]> task) throws JSONException {
            JSONObject reply = new JSONObject().put("id", m.getInt("id"));
            try {
                byte[] data = task.call();
                if (data != null) reply.put("data", Base64.encodeToString(data, Base64.NO_WRAP));
            } catch (Exception e) {
                Log.w(TAG, m.getString("do"), e);
                reply.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
            }
            send(reply.toString());
        }

        void check() {
            send("{\"do\":\"check\"}");
        }

        private synchronized void send(String line) {
            if (process == null || closed) return; // la demande partira au démarrage
            try {
                OutputStream in = process.getOutputStream();
                in.write((line + "\n").getBytes(UTF_8));
                in.flush();
            } catch (IOException e) {
                Log.w(TAG, "le moteur n'écoute plus", e);
            }
        }

        /** Attend la fin de cette exécution, et l'impose si elle tarde trop. */
        private void finish() throws InterruptedException {
            join(10_000);
            if (isAlive() && process != null) process.destroyForcibly();
        }

        /** Ferme l'entrée du moteur : il termine ce qu'il fait, puis s'arrête. */
        synchronized void close() {
            closed = true;
            if (process == null) return;
            try {
                process.getOutputStream().close();
            } catch (IOException e) {
                Log.d(TAG, "entrée déjà fermée", e);
            }
        }
    }

    private static BufferedReader read(InputStream in) {
        return new BufferedReader(new InputStreamReader(in, UTF_8));
    }

    /**
     * Réglages posés par essayer.mjs, comme l'adresse de fausses sources. Seule la version
     * d'essai les lit.
     */
    static Properties trial(Context context) {
        Properties values = new Properties();
        if (!debuggable(context)) return values;
        try (InputStream in = new FileInputStream(new File(context.getFilesDir(), "essai.properties"))) {
            values.load(in);
        } catch (IOException e) {
            Log.i(TAG, "aucun réglage d'essai");
        }
        return values;
    }

    static boolean debuggable(Context context) {
        return (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }
}
