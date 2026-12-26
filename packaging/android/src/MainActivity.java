package fr.vigifuite.app;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** L'écran de VigiFuite : il affiche l'interface fournie par le moteur. */
public final class MainActivity extends Activity implements Engine.Screen {
    /** Page à ouvrir, par exemple « #/alertes/… » quand on touche une notification. */
    static final String PAGE = "page";
    private static final String WANTED = "wanted";

    // L'interface demande un navigateur intégré de 2021 ou plus récent.
    private static final String OLDEST_WEBVIEW = "92";

    private static final int OPEN_FILE = 1;
    private static final int SAVE_FILE = 2;
    private static final int LARGEST_FILE = 20 << 20; // comme dans transfer.js

    private FrameLayout root;
    private WebView web;          // null si le téléphone ne peut pas afficher l'interface
    private boolean visible;
    private String url = "";      // adresse de l'interface, une fois le moteur prêt
    private String session = "";
    private String page = "";
    private boolean fresh;        // la page vient d'une nouvelle adresse
    private Object back;          // OnBackInvokedCallback, à partir d'Android 13

    // Android peut fermer l'application pendant que l'utilisateur choisit un fichier.
    private ValueCallback<Uri[]> chosen; // la page qui attend le fichier à importer
    private volatile Uri picked;  // ce fichier, si elle a été fermée entre-temps
    private String wanted = "";   // fichier à enregistrer, demandé au moteur
    private Uri target;           // où l'enregistrer, dès que le moteur est prêt

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        root = new FrameLayout(this);
        root.setOnApplyWindowInsetsListener((v, insets) -> margins(insets));
        setContentView(root);
        page = saved == null ? page(getIntent()) : saved.getString(PAGE, "");
        wanted = saved == null ? "" : saved.getString(WANTED, "");
        Notifier.manager(this);
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        connect();
    }

    private void connect() {
        if (web == null) display();
        if (web == null) return;
        web.onResume();
        web.resumeTimers();
        Engine.get(this).open(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        redraw();
    }

    @Override
    protected void onStop() {
        visible = false;
        if (web != null) {
            web.onPause();
            web.pauseTimers();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (!isChangingConfigurations()) Engine.get(this).close(this);
        if (web != null) {
            root.removeAllViews();
            web.destroy();
        }
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(PAGE, page);
        out.putString(WANTED, wanted);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        page = page(intent);
        if (web != null && !url.isEmpty()) web.loadUrl(url + page);
    }

    private static String page(Intent intent) {
        String page = intent.getStringExtra(PAGE);
        return page != null && page.startsWith("#/") ? page : "";
    }

    // --- Moteur ---

    @Override
    public boolean visible() {
        return visible;
    }

    @Override
    public void show(String url, String session) {
        if (web == null) return;
        boolean shown = url.equals(this.url);
        this.url = url;
        this.session = session;
        copy();
        if (shown) return;
        fresh = true;
        CookieManager.getInstance().setCookie(url, "vigifuite=" + session + "; Path=/; HttpOnly; SameSite=Strict",
                done -> web.loadUrl(url + page));
    }

    @Override
    public void fail(String reason) {
        url = "";
        explain("VigiFuite n'a pas pu démarrer.\n\n" + reason, "Réessayer", this::connect);
    }

    // --- Affichage ---

    private void display() {
        root.removeAllViews();
        PackageInfo component = WebView.getCurrentWebViewPackage();
        if (component == null || version() < Integer.parseInt(Engine.trial(this).getProperty("WEBVIEW", OLDEST_WEBVIEW))) {
            String name = component == null ? "com.google.android.webview" : component.packageName;
            explain("Pour afficher VigiFuite, il faut une version plus récente du composant « Android System WebView ».",
                    "Le mettre à jour", () -> go(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + name))));
            return;
        }
        web = new WebView(this);
        web.setBackgroundColor(getColor(R.color.fond));
        web.setVisibility(View.INVISIBLE); // l'icône reste affichée jusqu'à la première page
        web.setWebViewClient(new Pages());
        web.setWebChromeClient(new Files());
        web.setDownloadListener((address, agent, disposition, type, length) -> save(address, disposition, type));
        web.addJavascriptInterface(new Phone(), "VigiFuiteAndroid");
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setGeolocationEnabled(false);
        WebView.setWebContentsDebuggingEnabled(Engine.debuggable(this));
        root.addView(web);
    }

    /** Version du navigateur intégré. Celle du composant ne la donne pas chez Huawei. */
    private int version() {
        Matcher number = Pattern.compile("Chrome/(\\d+)").matcher(WebSettings.getDefaultUserAgent(this));
        return number.find() ? Integer.parseInt(number.group(1)) : 0;
    }

    /** Remplace la page par un message et un bouton. */
    private void explain(String text, String label, Runnable action) {
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        int gap = Math.round(24 * getResources().getDisplayMetrics().density);
        TextView words = new TextView(this);
        words.setText(text);
        words.setTextSize(18);
        words.setTextColor(getColor(R.color.encre));
        words.setGravity(Gravity.CENTER);
        words.setPadding(0, 0, 0, gap);
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(v -> action.run());
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(gap, gap, gap, gap);
        box.addView(words);
        box.addView(button, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.removeAllViews();
        root.setBackgroundColor(getColor(R.color.fond));
        root.addView(box);
    }

    /** Garde la page hors des barres du système, de l'encoche et du clavier. */
    private WindowInsets margins(WindowInsets insets) {
        if (Build.VERSION.SDK_INT < 30) return insets; // Android s'en charge
        Insets edges = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
        root.setPadding(edges.left, edges.top, edges.right, edges.bottom);
        return WindowInsets.CONSUMED;
    }

    /** Fait relire à la page ce qu'Android permet, qui a pu changer. */
    private void redraw() {
        if (web != null && !url.isEmpty()) web.evaluateJavascript("document.dispatchEvent(new Event('visibilitychange'))", null);
    }

    private final class Pages extends WebViewClient {
        /** Seule l'interface s'affiche ici : le reste va dans le navigateur. */
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (request.getUrl().toString().startsWith(url)) return false;
            go(new Intent(Intent.ACTION_VIEW, request.getUrl()));
            return true;
        }

        @Override
        public void onPageCommitVisible(WebView view, String address) {
            view.setVisibility(View.VISIBLE);
            root.setBackgroundColor(getColor(R.color.fond));
        }

        @Override
        public void onPageFinished(WebView view, String address) {
            if (!fresh) return;
            fresh = false;
            view.clearHistory(); // les pages d'un moteur arrêté n'existent plus
            follow();
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String address, boolean reload) {
            String fragment = Uri.parse(address).getEncodedFragment();
            if (address.startsWith(url)) page = fragment == null ? "" : "#" + fragment;
            follow();
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            recreate(); // Android a repris la mémoire de la page
            return true;
        }
    }

    // --- Bouton retour ---

    /** À partir d'Android 13, l'application déclare si le retour la concerne. */
    private void follow() {
        if (Build.VERSION.SDK_INT < 33 || web == null) return;
        OnBackInvokedDispatcher dispatcher = getOnBackInvokedDispatcher();
        if (web.canGoBack() && back == null) {
            OnBackInvokedCallback callback = () -> web.goBack();
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            back = callback;
        } else if (!web.canGoBack() && back != null) {
            dispatcher.unregisterOnBackInvokedCallback((OnBackInvokedCallback) back);
            back = null;
        }
    }

    @Override
    @SuppressWarnings("deprecation") // utilisé jusqu'à Android 12
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    // --- Fichiers ---

    private final class Files extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (chosen != null) chosen.onReceiveValue(null);
            chosen = callback;
            // Android connaît mal le type des fichiers CSV et JSON : tous sont proposés.
            if (!go(new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), OPEN_FILE)) {
                chosen = null;
                return false;
            }
            return true;
        }
    }

    /** Demande où enregistrer un fichier fourni par le moteur. */
    private void save(String address, String disposition, String type) {
        if (!address.startsWith(url)) return;
        wanted = address.substring(url.length());
        Matcher name = Pattern.compile("filename=\"([^\"]+)\"").matcher(String.valueOf(disposition));
        go(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(type == null || type.isEmpty() ? "text/plain" : type.split(";")[0])
                .putExtra(Intent.EXTRA_TITLE, name.find() ? name.group(1) : "vigifuite.txt"), SAVE_FILE);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        Uri file = result == RESULT_OK && data != null ? data.getData() : null;
        if (request == OPEN_FILE && chosen != null) {
            chosen.onReceiveValue(file == null ? null : new Uri[]{file});
            chosen = null;
        } else if (request == OPEN_FILE) {
            picked = file; // la page le demandera en s'ouvrant
        } else if (request == SAVE_FILE && file != null) {
            target = file;
            Engine.get(this).open(this); // il redémarre peut-être
        }
    }

    /** Enregistre le fichier demandé, si l'utilisateur a choisi où. */
    private void copy() {
        if (target == null) return;
        String source = url + wanted;
        String cookie = "vigifuite=" + session;
        Uri file = target;
        target = null;
        new Thread(() -> copy(source, cookie, file), "fichier").start();
    }

    private void copy(String source, String cookie, Uri file) {
        String outcome = "Fichier enregistré";
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(source).openConnection();
            connection.setRequestProperty("Cookie", cookie);
            try (InputStream in = connection.getInputStream(); OutputStream out = getContentResolver().openOutputStream(file, "wt")) {
                byte[] block = new byte[1 << 16];
                for (int n; (n = in.read(block)) > 0; ) out.write(block, 0, n);
            }
        } catch (IOException | RuntimeException e) { // le fichier peut venir d'une autre application
            Log.w(Engine.TAG, "fichier non enregistré", e);
            outcome = "Le fichier n'a pas pu être enregistré";
        }
        String message = outcome;
        runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
    }

    private String name(Uri file) {
        try (Cursor found = getContentResolver().query(file, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            return found != null && found.moveToFirst() ? found.getString(0) : "ce fichier";
        }
    }

    // --- Réglages d'Android ---

    /** Ce que la page peut demander au téléphone. */
    private final class Phone {
        /** Le fichier à importer, si Android a fermé la page pendant que l'utilisateur le choisissait. */
        @JavascriptInterface
        public String picked() throws JSONException {
            JSONObject answer = new JSONObject();
            Uri file = picked;
            picked = null;
            if (file == null) return answer.toString();
            try (InputStream in = getContentResolver().openInputStream(file)) {
                ByteArrayOutputStream content = new ByteArrayOutputStream();
                byte[] block = new byte[1 << 16];
                for (int n; content.size() <= LARGEST_FILE && (n = in.read(block)) > 0; ) content.write(block, 0, n);
                answer.put("name", name(file)).put("data", Base64.encodeToString(content.toByteArray(), Base64.NO_WRAP));
            } catch (IOException | RuntimeException e) { // le fichier peut venir d'une autre application
                Log.w(Engine.TAG, "fichier illisible", e);
            }
            return answer.toString();
        }

        /** Ce qu'Android permet à VigiFuite. */
        @JavascriptInterface
        public String allowed() throws JSONException {
            return new JSONObject()
                    .put("notifications", Notifier.allowed(MainActivity.this))
                    .put("unused", Build.VERSION.SDK_INT < 31 || getPackageManager().isAutoRevokeWhitelisted())
                    .put("battery", getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName()))
                    .put("last", memory().getLong(CheckService.LAST, 0))
                    .toString();
        }

        /** Propose à l'utilisateur de le permettre. */
        @JavascriptInterface
        public void ask(String what) {
            runOnUiThread(() -> permit(what));
        }
    }

    private void permit(String what) {
        Uri self = Uri.fromParts("package", getPackageName(), null);
        switch (what) {
            case "notifications":
                // Android ne pose la question qu'une ou deux fois. Ensuite, la réponse ne
                // se change que dans ses paramètres.
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        && (!memory().getBoolean(what, false) || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
                    memory().edit().putBoolean(what, true).apply();
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
                } else {
                    go(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
                }
                break;
            case "unused":
                go(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self));
                break;
            case "battery":
                go(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, self));
                break;
            default:
                Log.w(Engine.TAG, "demande inconnue : " + what);
        }
    }

    private SharedPreferences memory() {
        return getSharedPreferences(CheckService.MEMORY, MODE_PRIVATE);
    }

    private void go(Intent intent) {
        go(intent, 0);
    }

    /** Ouvre une autre application. request vaut 0 si aucune réponse n'est attendue. */
    private boolean go(Intent intent, int request) {
        try {
            if (request == 0) startActivity(intent);
            else startActivityForResult(intent, request);
            return true;
        } catch (ActivityNotFoundException e) {
            Log.w(Engine.TAG, "aucune application pour cette action", e);
            Toast.makeText(this, "Aucune application de ce téléphone ne peut faire cela", Toast.LENGTH_LONG).show();
            return false;
        }
    }
}
